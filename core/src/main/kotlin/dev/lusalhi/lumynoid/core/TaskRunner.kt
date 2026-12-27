package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_SEARCH_BACKUPS = 5 // Three remaining anonymous providers, SearXNG, and Brave.

/** The answer currently streaming. Deltas are hot state, never persisted (AD-4). */
data class LiveAnswer(val taskId: String, val conversationId: String, val text: String)

/** The task the runner is executing right now, from the moment its job starts until it has ended. */
data class ActiveTask(val taskId: String, val conversationId: String)

/** A durable request still awaiting a decision in this process. */
data class PendingApproval(
    val conversationId: String,
    val event: TaskEvent.ApprovalRequested,
    /** Monotonic deadline in the same clock domain as the runner's elapsedMillis. */
    val elapsedDeadline: Long,
    val origin: Origin = Origin.User,
)

/** A rule the user chose on a card could not be stored (AD-32); [projectId] is null for a project scope without an ID. */
data class RuleNotStored(val projectId: String?, val ruleKey: String, val effect: ProjectRuleEffect)

/** Summary delivered to [TaskRunner]'s completion hook after terminal events are written, before `busy` clears. */
data class CompletedTask(
    val taskId: String,
    val conversationId: String,
    val origin: Origin,
    val answerText: String?,
    val failureReason: FailureReason? = null,
    val cancelled: Boolean = false,
    val approvalDeclined: Boolean = false,
    /** A scheduled run that found nothing new, so its result needs no notification (AD-34). Decided by [ScheduleRuns.isSilent]. */
    val silent: Boolean = false,
)

/**
 * The single execution path (AD-2): every LLM turn enters through [submit], runs one at a time in
 * FIFO order with priority for approved continuations (AD-3), and leaves its trace in the event log (AD-4).
 */
class TaskRunner(
    private val llm: LlmPort,
    private val events: EventRepository,
    private val scope: CoroutineScope,
    private val clock: Clock = SystemClock,
    private val ids: IdGenerator = UuidV7,
    private val tools: ToolRegistry = ToolRegistry(),
    private val toolSessions: ToolSessionRelease = ToolSessionRelease {},
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxLlmCalls: suspend () -> Int = { DEFAULT_MAX_LLM_CALLS },
    private val resolveWorkspace: suspend (String) -> ConversationWorkspace?,
    /**
     * Read once per fresh request; repair and approval continuations keep the captured instructions, but a card restored after a
     * restart reads them again when it is answered.
     */
    private val instructionsForWorkspace: suspend (String) -> String? = { null },
    /** Invoked after terminal events are persisted and before `busy` clears. */
    private val onTaskCompleted: suspend (CompletedTask) -> Unit = {},
    /** Checked inside [admissionLock] for [Origin.Scheduled] requests so deleted/disabled schedules never admit tasks (AD-16). */
    private val isScheduledRunActive: suspend (String) -> Boolean = { true },
    /**
     * The schedule as it is stored now, enabled or not, or null when it is gone (AD-34). The only source of a schedule's shell
     * permission; without it every command of a scheduled run asks.
     */
    private val storedSchedule: suspend (String) -> ScheduledTask? = { null },
    private val skillCatalog: SkillCatalog? = null,
    /** Runs once before crash recovery and before any task is admitted, e.g. the scratch sweep (AD-27). Errors are ignored. */
    private val beforeAdmission: suspend () -> Unit = {},
    /** Install plans (AD-21). With [skillCatalog], every task gets the runner-owned `skill_install` over its own plan. */
    private val skillPlans: SkillPlanPort? = null,
    /** The device's time zone ID, stored with each user message so its sent time reads the same in every later request. */
    private val zoneId: () -> String? = { null },
    /** The projects' tool rules (AD-32). Without it no rule exists and a card offers no rule choice. */
    private val projectRules: ProjectRulePort? = null,
    /** Moves the files a user message carries into the task's workspace (AD-33). Without it a request with files is refused. */
    private val attachmentPort: AttachmentPort? = null,
    /** Keeps the copies of attached pictures that models get (AD-33). Without it a picture is told to the model by its path only. */
    private val attachmentBlobs: AttachmentBlobPort? = null,
    /** Keeps large outputs in files the model can read (AD-31). Without it the model gets the excerpt and no path. */
    private val spills: SpillPort? = null,
    /** The notes of projects (AD-35). Without it a project task has no notes and no `memory_update`. */
    private val projectMemory: ProjectMemoryPort? = null,
    /** The model picked for a chat, or null when it follows the app-wide default. Throws when it cannot be read. */
    private val conversationModel: suspend (String) -> ModelRef? = { null },
    /** The goals of chats (AD-35). Without it there are no goals and no goal tools. */
    private val projectGoals: ProjectGoalPort? = null,
    /** Whether this app can show canvases and forms (AD-36, AD-37). Without it there is no `canvas_show` and no `form_show`. */
    private val showsCanvases: Boolean = false,
    /**
     * Where [endGoalsForDeletion] waits for the cancelled rounds. A real dispatcher by default: the wait is for work on other
     * threads (stores, tools), which a skipped virtual clock would cut short.
     */
    private val goalWaitDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Called once for each goal the runner moved out of [GoalStatus.ACTIVE] on its own, with the goal as it is now: done, blocked,
     * at its limit, or paused by a problem (AD-35). Never for what the user did: End goal, Pause, or Stop on a round, which pauses the
     * goal without a word.
     */
    private val onGoalEnded: suspend (ProjectGoal) -> Unit = {},
) : ApprovalPort {
    /** A Skills-screen install of the plan its conversation staged. */
    private class SkillInstall(val planDigest: String)

    private class Task(
        val taskId: String,
        val request: TaskRequest,
        val maxLlmCalls: Int,
        val workspace: ConversationWorkspace,
        val skill: SkillInstall?,
        /** The model picked for this chat when the message was admitted; a pick made later applies from the next message. */
        val model: ModelRef? = null,
    ) {
        // A plain chat works in its own scratch workspace; workspaceId and projectId stay project-only (AD-27).
        val context = ToolContext(taskId, request.conversationId, workspace.scope(request.conversationId))
        var llmCalls = 0
        var repaired = false

        /** `BudgetReached` is written once per task, before its last request (AD-26). */
        var budgetReached = false

        /** What a provider's refusal showed too big for a model; lasts until the task ends, approval pauses included (AD-30). */
        val modelLimits = HashMap<ModelRef, Int>()

        /** What a provider's refusal showed about the pictures of a model; lasts until the task ends and is never saved (AD-33). */
        val modelImages = HashMap<ModelRef, ImageMode>()

        /**
         * The version of each note the task last saw (AD-35): the hash of what it read as it started, then of its own last write or
         * of the file a refused update showed. Absent means the file must not exist. Read again when the task is rebuilt.
         */
        val memoryVersions = MemoryVersions()

        /** How often the model made each exact call in this task, so a reminder can follow the 3rd, 5th and 8th (AD-26). */
        val repeats = HashMap<String, Int>()
        var cancelled = false
        @Volatile
        var approvalDeclined = false
        var job: Job? = null
        var waiting: WaitingApproval? = null

        /** The goal this task created with `goal_propose` once the user approved it: the goal's round 1 starts when the task ends (AD-35). */
        @Volatile
        var proposedGoalId: String? = null

        /** Set once the goal step of this task has run to its end, under [stateLock]: a cancel after that must pause the goal itself. */
        var goalStepDone = false
    }

    private class Work(val task: Task, val resumed: WaitingApproval? = null)

    /**
     * The round of a card that a restart rebuilt, as far as the log tells it: the reply's request, how many of its calls have a
     * result for the model, those results, and the backup search the card is for, if it is for one. The calls themselves and the
     * prompt are built when the card is answered (AD-22).
     */
    private class RestoredRound(
        val request: TaskEvent.ToolCallRequested,
        val nextCall: Int,
        val results: List<TaskEvent.ToolResult>,
        val backup: TaskEvent.RequestedToolCall?,
    )

    /** What start does with a task that has no terminal event (AD-22). */
    private sealed interface Recovery {
        class Restore(val task: Task, val waiting: WaitingApproval, val request: TaskEvent.ApprovalRequested) : Recovery

        /** The card's 12 hours ended while the app was dead. */
        class Expire(val request: TaskEvent.ApprovalRequested) : Recovery

        data object Interrupt : Recovery
    }

    private class WaitingApproval(
        val task: Task,
        val approval: ToolApproval,
        val continuation: Continuation?,
        val elapsedDeadline: Long,
        val resolutionId: String,
        val requestEventId: String,
        /** Every choice the card offers; the runner refuses any other (AD-7). */
        val offered: List<ApprovalDecision> = listOf(ApprovalDecision.APPROVE, ApprovalDecision.DENY),
        /** What the log says of the round this card belongs to, for a card rebuilt at start; null for a live card (AD-22). */
        val restored: RestoredRound? = null,
    ) {
        var expiryJob: Job? = null
        var resolution: TaskEvent.ApprovalResolved? = null
    }

    // Deletion and submission reserve the same boundary before touching conversation storage.
    private val admissionLock = Mutex()
    private val stateLock = Any()
    private val tasks = mutableMapOf<String, Task>()
    private val queue = ArrayDeque<Work>()
    private val approved = ArrayDeque<Work>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var runnable = 0

    // Hold through the durable write so an observer can resolve a request as soon as it sees the event.
    private val approvalLock = Mutex()
    private val approvals = mutableMapOf<String, WaitingApproval>()

    private val _live = MutableStateFlow<LiveAnswer?>(null)
    private val _active = MutableStateFlow<ActiveTask?>(null)
    private val _busy = MutableStateFlow(false)
    private val _pendingConversations = MutableStateFlow<Set<String>?>(null)
    private val _goalOnlyConversations = MutableStateFlow<Set<String>>(emptySet())
    private val _pendingTaskIds = MutableStateFlow<Set<String>>(emptySet())

    private val _pendingApprovals = MutableStateFlow<Map<String, PendingApproval>>(emptyMap())

    // A channel, not a shared flow: an event waits for the next collector instead of being dropped.
    private val _ruleNotStored = Channel<RuleNotStored>(Channel.UNLIMITED)

    // Where the context of a chat stood when its last summary failed, so the next try waits until it grew by 10 % of `W`. In memory
    // only: a new process tries again (AD-31).
    private val failedSummaryAt = ConcurrentHashMap<String, Int>()

    // Conversations in which the user allowed all shell commands. In memory only: a new process starts without any (AD-7, AD-29).
    private val _conversationGrants = MutableStateFlow<Set<String>>(emptySet())
    /** Completed once crash recovery has closed or restored the tasks of the previous run; submit waits for it. */
    private val recovered = CompletableDeferred<Unit>()

    val live: StateFlow<LiveAnswer?> = _live.asStateFlow()

    /** The task being executed, set before its first token and cleared after it ended. */
    val active: StateFlow<ActiveTask?> = _active.asStateFlow()

    /** True while a task is submitting, runnable or running. Waiting for approval does not keep it true. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Conversations with unfinished tasks, including those waiting for approval; null during recovery. */
    val pendingConversations: StateFlow<Set<String>?> = _pendingConversations.asStateFlow()

    /**
     * The pending conversations whose unfinished tasks are all rounds of a goal (AD-35). Such a chat can be deleted: the deletion
     * stops the goal first. A chat with any other unfinished task is not in this set.
     */
    val goalOnlyConversations: StateFlow<Set<String>> = _goalOnlyConversations.asStateFlow()

    /**
     * Approvals waiting for an answer, keyed by request event ID: the live ones, and the ones rebuilt from the log at start for a
     * task whose last event was an unanswered request that had not expired (AD-22). Any other historical request is never live.
     */
    val pendingApprovals: StateFlow<Map<String, PendingApproval>> = _pendingApprovals.asStateFlow()

    /** Conversations in which `shell_exec` and `shell_process_start` run without a card (AD-29). */
    val conversationGrants: StateFlow<Set<String>> = _conversationGrants.asStateFlow()

    /**
     * Emits, once and to the next collector, when a rule the user chose on a card could not be stored. The call was still decided;
     * a rule stored earlier stays (AD-32).
     */
    val ruleNotStored: Flow<RuleNotStored> = _ruleNotStored.receiveAsFlow()

    init {
        scope.launch {
            try {
                try {
                    beforeAdmission()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Startup housekeeping must never keep the queue from running.
                }
                recoverInterrupted()
                // After the restored cards are in `tasks`, and before anything is admitted (AD-35).
                sweepGoals()
            } finally {
                // Restored tasks are in `tasks` by now, so they are pending conversations from the first moment they are visible.
                synchronized(stateLock) { updatePending() }
                recovered.complete(Unit)
            }
            for (signal in wake) {
                while (true) {
                    val work = synchronized(stateLock) {
                        (approved.removeFirstOrNull() ?: queue.removeFirstOrNull())?.also {
                            _active.value = ActiveTask(it.task.taskId, it.task.request.conversationId)
                        }
                    } ?: break
                    launch { execute(work) }.join()
                }
            }
        }
    }

    /**
     * AD-22: tasks left without a terminal event by a crash or kill are closed before new work starts, except a task whose last
     * event is an unanswered approval request that has not expired: its card is rebuilt and the task waits again. Everything is
     * decided from the log and the task row alone; tools and the prompt are built when the user answers.
     */
    private suspend fun recoverInterrupted() {
        val unfinished = try {
            events.unfinishedTasks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed recovery must not keep the queue from running.
            return
        }
        val logs = HashMap<String, List<TaskEvent>?>()
        val restored = ArrayList<Recovery.Restore>()
        for (record in unfinished) {
            try {
                if (record.conversationId !in logs) {
                    logs[record.conversationId] = try {
                        events.history(record.conversationId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val recovery = try {
                    sortOut(record, logs[record.conversationId])
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Recovery.Interrupt
                }
                when (recovery) {
                    is Recovery.Restore -> restored += recovery
                    is Recovery.Expire -> expire(record, recovery.request)
                    Recovery.Interrupt -> failUnfinished(record, FailureReason.INTERRUPTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep closing the other tasks.
            }
        }
        publishRestored(restored)
    }

    private suspend fun expire(task: UnfinishedTask, request: TaskEvent.ApprovalRequested) {
        events.append(
            task.conversationId,
            TaskEvent.ApprovalResolved(
                ids.next(), task.taskId, clock.nowMillis(), request.approval.id, request.approval.call.call.id,
                ApprovalResolution.EXPIRED,
            ),
        )
        failUnfinished(task, FailureReason.APPROVAL_EXPIRED)
    }

    private suspend fun failUnfinished(task: UnfinishedTask, reason: FailureReason) {
        events.append(task.conversationId, TaskEvent.TaskFailed(ids.next(), task.taskId, clock.nowMillis(), reason))
        notifyCompleted(
            CompletedTask(
                taskId = task.taskId,
                conversationId = task.conversationId,
                origin = task.origin,
                answerText = null,
                failureReason = reason,
            ),
        )
    }

    /**
     * Decides, from [log] (the whole conversation, or null when it could not be read) and the task row, what happens to an
     * unfinished task. Only a task whose last event is an approval request nobody answered is ever restored: any other task may
     * have run its call already, so it ends as interrupted (AD-22). Anything missing, unreadable or contradictory is [Recovery.Interrupt].
     */
    private suspend fun sortOut(record: UnfinishedTask, log: List<TaskEvent>?): Recovery {
        val own = log?.filter { it.taskId == record.taskId } ?: return Recovery.Interrupt
        if (own.any { it is TaskEvent.Unknown }) return Recovery.Interrupt
        val request = own.lastOrNull() as? TaskEvent.ApprovalRequested ?: return Recovery.Interrupt
        val now = clock.nowMillis()
        val remaining = minOf(request.approval.expiresAt - now, APPROVAL_LIFETIME_MS)
        if (remaining <= 0) return Recovery.Expire(request)
        val limit = record.maxLlmCalls ?: return Recovery.Interrupt
        val kind = record.kind ?: return Recovery.Interrupt
        val workspace = try {
            resolveWorkspace(record.conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return Recovery.Interrupt
        val stored = record.workspaceId
        val sameWorkspace = when (workspace) {
            ConversationWorkspace.Plain -> stored == null
            is ConversationWorkspace.Project -> stored == workspace.workspaceId
        }
        if (!sameWorkspace) return Recovery.Interrupt
        val call = request.approval.call
        val userMessages = own.filterIsInstance<TaskEvent.UserMessage>()
        val task: Task
        var round: RestoredRound? = null
        when (kind) {
            TaskKind.SKILL_INSTALL -> {
                if (skillCatalog == null || skillPlans == null || userMessages.isNotEmpty() || call.call.name != SKILL_INSTALL) {
                    return Recovery.Interrupt
                }
                val digest = (parseToolArguments(call.call.argsJson)?.get("plan") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content?.takeIf(SkillManifest::isDigest) ?: return Recovery.Interrupt
                val announced = own.any { it is TaskEvent.ToolCallRequested && it.auditOnly && it.calls.any { c -> c.call.id == call.call.id } }
                if (!announced) return Recovery.Interrupt
                task = Task(record.taskId, TaskRequest(record.origin, record.conversationId, ""), 0, workspace, SkillInstall(digest))
            }
            TaskKind.CONVERSATION -> {
                if (limit <= 0) return Recovery.Interrupt
                val message = userMessages.singleOrNull() ?: return Recovery.Interrupt
                // A row whose origin could not be read comes back as a user task: it must not get a user's tools and rules.
                if (message.origin != record.origin) return Recovery.Interrupt
                round = openRound(own, call) ?: return Recovery.Interrupt
                task = Task(
                    record.taskId, TaskRequest(record.origin, record.conversationId, message.text), limit, workspace, null,
                    record.model,
                )
                restoreCounters(task, own)
            }
        }
        val elapsedDeadline = elapsedMillis() + remaining
        val waiting = WaitingApproval(
            task, request.approval, null, elapsedDeadline, ids.next(), request.id, offered = request.offered, restored = round,
        )
        return Recovery.Restore(task, waiting, request)
    }

    /**
     * The round the unanswered card [asked] belongs to, read from the task's own events: the last request a model reply made, the
     * calls that already have a result for the model, and the call that is next. The card must be for that call, or for a backup
     * search of it; anything else is contradictory and null.
     */
    private fun openRound(own: List<TaskEvent>, asked: TaskEvent.RequestedToolCall): RestoredRound? {
        val at = own.indexOfLast { it is TaskEvent.ToolCallRequested && !it.auditOnly }
        if (at < 0) return null
        val request = own[at] as TaskEvent.ToolCallRequested
        val after = own.subList(at + 1, own.size)
        val results = after.filterIsInstance<TaskEvent.ToolResult>()
        val found = request.calls.map { requested -> results.firstOrNull { it.modelCallId == requested.call.id } }
        val nextCall = found.indexOfFirst { it == null }
        if (nextCall < 0 || found.drop(nextCall).any { it != null }) return null
        val open = request.calls[nextCall].call
        if (asked.call.name != open.name || asked.call.argsJson != open.argsJson) return null
        if (asked.call.id == open.id) {
            // The call's own card: nothing of it has run, so no result of it exists.
            if (results.any { it.callId == open.id }) return null
            return RestoredRound(request, nextCall, found.filterNotNull(), backup = null)
        }
        // A backup search: the first one failed, and the backup was announced before its card.
        val failedFirst = results.any { it.callId == open.id && it.modelCallId == null }
        val announced = after.any {
            it is TaskEvent.ToolCallRequested && it.auditOnly && it.calls.size == 1 && it.calls[0].call.id == asked.call.id
        }
        if (!failedFirst || !announced) return null
        return RestoredRound(request, nextCall, found.filterNotNull(), backup = asked)
    }

    /** What the task had used before the restart: AI calls, the repair, learned model limits, repeated calls, the budget note. */
    private fun restoreCounters(task: Task, own: List<TaskEvent>) {
        val answered = own.filterIsInstance<TaskEvent.ToolResult>().mapNotNullTo(HashSet()) { it.modelCallId }
        for (event in own) {
            when (event) {
                is TaskEvent.LlmUsage -> task.llmCalls = maxOf(task.llmCalls, event.callNumber)
                is TaskEvent.LlmRetry -> task.repaired = true
                is TaskEvent.BudgetReached -> task.budgetReached = true
                is TaskEvent.ToolResult -> (event.outcome.effect as? GoalCreated)?.let { task.proposedGoalId = it.goalId }
                is TaskEvent.ContextLimitAdjusted ->
                    task.modelLimits.merge(ModelRef(event.providerId, event.modelId), event.tokens, ::minOf)
                is TaskEvent.ToolCallRequested -> if (!event.auditOnly) {
                    for (requested in event.calls) {
                        if (requested.call.id in answered) task.repeats.merge(repeatKey(requested.call), 1, Int::plus)
                    }
                }
                else -> Unit
            }
        }
    }

    /** Makes the restored cards visible together, after every task has been sorted, so nobody sees a half-restored start. */
    private suspend fun publishRestored(restored: List<Recovery.Restore>) {
        if (restored.isEmpty()) return
        approvalLock.withLock {
            for (entry in restored) {
                val waiting = entry.waiting
                val task = entry.task
                synchronized(stateLock) {
                    task.waiting = waiting
                    tasks[task.taskId] = task
                }
                approvals[waiting.approval.id] = waiting
                _pendingApprovals.value += entry.request.id to PendingApproval(
                    conversationId = task.request.conversationId,
                    event = entry.request,
                    elapsedDeadline = waiting.elapsedDeadline,
                    origin = task.request.origin,
                )
                waiting.expiryJob = scope.launch { resolveWhenDue(waiting) }
            }
        }
    }

    private fun updatePending() {
        _pendingConversations.value = tasks.values.mapTo(mutableSetOf()) { it.request.conversationId }
        _goalOnlyConversations.value = tasks.values.groupBy { it.request.conversationId }
            .filterValues { chatTasks -> chatTasks.all { it.request.origin is Origin.Goal } }.keys
        _pendingTaskIds.value = tasks.keys.toSet()
        _busy.value = runnable > 0
    }

    /** Suspends until crash recovery is done: the tasks of the previous run are closed or restored and their cards are visible (AD-22). */
    suspend fun awaitRecovery() = recovered.await()

    /** Records the task and its user message, queues it, and returns the task id. */
    suspend fun submit(request: TaskRequest): String =
        checkNotNull(submitInternal(request.notAGoalRound())) { "Duplicate task runKey: ${request.runKey}" }

    /**
     * Records the task with a durable deduplication [runKey] (AD-16), queues it, and returns the task id,
     * or null when a task with the same [runKey] was already recorded or its schedule is no longer active.
     */
    suspend fun submit(request: TaskRequest, runKey: String): String? {
        require(runKey.isNotBlank()) { "The task runKey must not be blank" }
        return submitInternal(request.notAGoalRound().copy(runKey = runKey))
    }

    /** Only the runner starts the rounds of a goal (AD-35); no caller can submit one. */
    private fun TaskRequest.notAGoalRound(): TaskRequest {
        require(origin !is Origin.Goal) { "Only the runner starts the rounds of a goal" }
        return this
    }

    private suspend fun submitInternal(request: TaskRequest): String? {
        val limit = maxLlmCalls()
        require(limit > 0) { "The LLM call limit must be positive" }
        return enqueue(request, limit)
    }

    /**
     * Queues the install of the plan the Skills screen staged in [conversationId] (AD-21), outside the model conversation: the
     * same `skill_install` card and commit as the model's call, read from the stored plan.
     */
    suspend fun submitSkillInstall(conversationId: String, planDigest: String): String {
        checkNotNull(skillCatalog) { "Skill catalog unavailable" }
        checkNotNull(skillPlans) { "Skill plans unavailable" }
        require(SkillManifest.isDigest(planDigest)) { "Invalid plan digest" }
        return checkNotNull(enqueue(TaskRequest(Origin.User, conversationId, ""), limit = 0, skill = SkillInstall(planDigest)))
    }

    private suspend fun enqueue(
        submitted: TaskRequest,
        limit: Int,
        skill: SkillInstall? = null,
    ): String? {
        recovered.await()
        val now = clock.nowMillis()
        val task = admissionLock.withLock {
            val request = withScheduleGrant(submitted)
            if (request.origin is Origin.Scheduled && !isScheduledRunActive(request.origin.scheduleId)) {
                return@withLock null
            }
            // A round is admitted only while its goal is active at exactly this round, checked here with the same gate End goal
            // takes, so a round is either admitted before a stop and cancelled by it, or refused after it (AD-35).
            if (request.origin is Origin.Goal && !isGoalRoundActive(request.origin)) return@withLock null
            val workspace = resolveWorkspace(request.conversationId)
                ?: if (request.origin is Origin.Scheduled || request.origin is Origin.Goal) {
                    return@withLock null
                } else {
                    error("Conversation workspace unavailable")
                }
            // A failed read refuses the message: the default may be another provider than the one the user picked.
            val model = if (skill == null) conversationModel(request.conversationId) else null
            val task = Task(ids.next(), request, limit, workspace, skill, model)
            synchronized(stateLock) {
                tasks[task.taskId] = task
                runnable++
                updatePending()
            }
            task
        } ?: return null
        // As admitted: the task row and the user message must store the same origin, or a restored card is refused (AD-22).
        val request = task.request
        // The files enter the workspace once the task counts as pending, which keeps the chat from being deleted under them (AD-27, AD-33).
        var placed = emptyList<PlacedAttachment>()
        // The pictures' copies are stored before the files move, and go with them when the message does not (AD-33).
        val pictures = LinkedHashMap<StagedAttachment, AttachmentImage>()
        var messageWritten = false
        try {
            if (request.attachments.isNotEmpty()) {
                val port = checkNotNull(attachmentPort) { "Attachments unavailable" }
                withContext(NonCancellable) { storePictures(task, request.attachments, pictures) }
                // Assigned inside, so a cancelled caller still knows what was moved: leaving the port's dispatcher would drop the result.
                withContext(NonCancellable) {
                    when (val result = port.place(checkNotNull(task.context.scope), request.attachments)) {
                        is AttachmentPlacement.Placed -> { placed = result.files }
                        is AttachmentPlacement.Refused -> throw AttachmentException(result.failure, "The files could not be attached.")
                    }
                }
                currentCoroutineContext().ensureActive()
            }
            val kind = if (skill == null) TaskKind.CONVERSATION else TaskKind.SKILL_INSTALL
            val created = events.createTask(task.taskId, request, now, task.context.workspaceId, limit, kind, task.model)
            if (!created) {
                giveBack(task, placed)
                discardPictures(task, pictures.values)
                synchronized(stateLock) {
                    tasks.remove(task.taskId)
                    runnable--
                    updatePending()
                }
                return null
            }
            append(task, TaskEvent.TaskQueued(ids.next(), task.taskId, now))
            if (skill == null) {
                messageWritten = true
                append(
                    task,
                    TaskEvent.UserMessage(
                        ids.next(), task.taskId, now, request.origin, request.input, zoneId(),
                        placed.map { it.attachment.copy(image = pictures[it.staged]) },
                    ),
                )
            }
            synchronized(stateLock) { queue.addLast(Work(task)) }
            wake.trySend(Unit)
        } catch (e: Throwable) {
            // A write that was cut off may still have committed: the files stay with a message that names them.
            if ((placed.isNotEmpty() || pictures.isNotEmpty()) && !(messageWritten && messageIsStored(task))) {
                giveBack(task, placed)
                discardPictures(task, pictures.values)
            }
            synchronized(stateLock) {
                tasks.remove(task.taskId)
                runnable--
                updatePending()
            }
            throw e
        }
        return task.taskId
    }

    /** Puts placed files back in the staging folder, also when the caller was cancelled. A file that cannot go back is not an error here. */
    private suspend fun giveBack(task: Task, placed: List<PlacedAttachment>) {
        if (placed.isEmpty()) return
        val port = attachmentPort ?: return
        withContext(NonCancellable) {
            try {
                port.giveBack(checkNotNull(task.context.scope), placed)
            } catch (_: Exception) {
                // The original failure is the one to report.
            }
        }
    }

    /**
     * Stores the copy of each picture into [stored], one by one, so what was stored is known even when a later one fails or the caller
     * is cancelled. A copy that cannot be stored fails the submit like any other step, so the user is told and can send again: the
     * copies stored so far are discarded and nothing is placed (AD-33). Without a blob port, a picture is an ordinary file.
     */
    private suspend fun storePictures(task: Task, files: List<StagedAttachment>, stored: MutableMap<StagedAttachment, AttachmentImage>) {
        val port = attachmentBlobs ?: return
        for (file in files) {
            val image = file.image ?: continue
            stored[file] = port.put(task.request.conversationId, image)
        }
    }

    /** Removes the copies of a message that was not stored, also when the caller was cancelled. A copy that cannot go is not an error here. */
    private suspend fun discardPictures(task: Task, pictures: Collection<AttachmentImage>) {
        val port = attachmentBlobs ?: return
        if (pictures.isEmpty()) return
        withContext(NonCancellable) {
            for (image in pictures) {
                try {
                    port.discard(task.request.conversationId, image)
                } catch (_: Exception) {
                    // The original failure is the one to report.
                }
            }
        }
    }

    private suspend fun messageIsStored(task: Task): Boolean = withContext(NonCancellable) {
        try {
            events.history(task.request.conversationId).any { it is TaskEvent.UserMessage && it.taskId == task.taskId }
        } catch (_: Exception) {
            false
        }
    }

    /** Serializes membership changes and project deletion intent against task admission. */
    suspend fun <T> withConversationLifecycle(action: suspend (Set<String>) -> T): T {
        recovered.await()
        return admissionLock.withLock { action(checkNotNull(_pendingConversations.value)) }
    }

    /** Keeps new submissions out through cleanup; existing work must have released its resources. */
    suspend fun deleteWhenIdle(conversationId: String, delete: suspend () -> Unit): Boolean =
        withConversationLifecycle { pending ->
            if (conversationId in pending) return@withConversationLifecycle false
            withContext(NonCancellable) { delete() }
            true
        }

    /** The only cancellation path (AD-22). */
    fun cancel(taskId: String) {
        val (job, waiting, lateGoalId) = synchronized(stateLock) {
            val task = tasks[taskId] ?: return
            if (task.cancelled) return
            task.cancelled = true
            Triple(task.job, task.waiting, if (task.goalStepDone) goalOf(task.request.origin, taskId)?.first else null)
        }
        job?.cancel()
        if (waiting != null) scope.launch { resolveWhenDue(waiting) }
        // The round is closing and its goal step is past looking at this flag: the goal is paused here, and a round it queued goes.
        if (lateGoalId != null) scope.launch { withContext(NonCancellable) { pauseGoalAfterCancel(lateGoalId) } }
    }

    override suspend fun resolve(approvalId: String, decision: ApprovalDecision): Boolean = approvalLock.withLock {
        val waiting = approvals[approvalId] ?: return@withLock false
        // A card cannot be answered with a choice it did not offer, and nothing is recorded.
        if (decision !in waiting.offered) return@withLock false
        val grant = decision == ApprovalDecision.APPROVE_FOR_CONVERSATION
        val rule = when (decision) {
            ApprovalDecision.APPROVE_FOR_PROJECT -> ProjectRuleEffect.ALLOW
            ApprovalDecision.BLOCK_FOR_PROJECT -> ProjectRuleEffect.BLOCK
            else -> null
        }
        val requested = when (decision) {
            ApprovalDecision.APPROVE, ApprovalDecision.APPROVE_FOR_CONVERSATION, ApprovalDecision.APPROVE_FOR_PROJECT ->
                ApprovalResolution.APPROVED
            ApprovalDecision.DENY, ApprovalDecision.BLOCK_FOR_PROJECT -> ApprovalResolution.DENIED
        }
        try {
            // A stored resolution from a failed write is kept as it was; it only counts when it says the same about both choices.
            resolveWaiting(waiting, requested, grant, rule) == requested &&
                waiting.resolution?.conversationGrant == grant && waiting.resolution?.projectRule == rule
        } catch (e: Exception) {
            waiting.expiryJob?.cancel()
            waiting.expiryJob = scope.launch {
                delay(APPROVAL_WRITE_RETRY_MS)
                resolveWhenDue(waiting)
            }
            throw e
        }
    }

    private suspend fun execute(work: Work) {
        val task = work.task
        val job = currentCoroutineContext().job
        synchronized(stateLock) { task.job = job }
        try {
            val result = try {
                ensureRunnable(task)
                runSlice(work)
            } finally {
                if (task.skill == null) withContext(NonCancellable) { toolSessions.release(task.context) }
            }
            if (result != SliceResult.Recorded) ensureRunnable(task)
            when (result) {
                SliceResult.Recorded -> Unit
                is SliceResult.Finished -> withContext(NonCancellable) {
                    recordProviderSwitch(task, result.providerSwitch)
                    result.text?.let { text ->
                        append(task, TaskEvent.AssistantMessage(
                            ids.next(), task.taskId, clock.nowMillis(), text, textOnlyFallback = result.textOnlyFallback,
                            imagesLeftOut = result.imagesLeftOut,
                        ))
                    }
                    append(task, TaskEvent.TaskFinished(ids.next(), task.taskId, clock.nowMillis()))
                    notifyCompleted(
                        CompletedTask(
                            task.taskId, task.request.conversationId, task.request.origin,
                            answerText = result.text, approvalDeclined = task.approvalDeclined,
                        ),
                    )
                }
                is SliceResult.Failed -> withContext(NonCancellable) {
                    fail(task, result.reason)
                    notifyCompleted(
                        CompletedTask(
                            task.taskId, task.request.conversationId, task.request.origin,
                            answerText = null, failureReason = result.reason, approvalDeclined = task.approvalDeclined,
                        ),
                    )
                }
                is SliceResult.Paused -> {
                    _live.value = null
                    publishApproval(task, result)
                }
            }
        } catch (e: Exception) {
            // A broken adapter or a failed write must end this task, not the queue or the process.
            if (synchronized(stateLock) { task.job != null }) {
                val cancelled = e is CancellationException || !currentCoroutineContext().isActive || isCancelled(task)
                withContext(NonCancellable) {
                    var stored = false
                    runCatching {
                        if (cancelled) {
                            recordCancellation(task)
                            stored = true
                            notifyCompleted(
                                CompletedTask(
                                    task.taskId, task.request.conversationId, task.request.origin,
                                    answerText = null, cancelled = true, approvalDeclined = task.approvalDeclined,
                                ),
                            )
                        } else {
                            val reason = if (task.skill != null) {
                                FailureReason.SKILL_INSTALL_FAILED
                            } else {
                                FailureReason.SERVER
                            }
                            fail(task, reason)
                            stored = true
                            notifyCompleted(
                                CompletedTask(
                                    task.taskId, task.request.conversationId, task.request.origin,
                                    answerText = null, failureReason = reason,
                                    approvalDeclined = task.approvalDeclined,
                                ),
                            )
                        }
                    }
                    // The end of the task could not be stored, so the goal step never ran: the goal must not stay active without a task.
                    if (!stored) pauseGoalOfTask(task)
                }
            }
        } finally {
            _live.value = null
            synchronized(stateLock) {
                if (task.job != null) {
                    task.job = null
                    _active.value = null
                    tasks.remove(task.taskId)
                    runnable--
                    updatePending()
                }
            }
        }
    }

    override fun revokeConversationGrant(conversationId: String) {
        _conversationGrants.update { it - conversationId }
    }

    /**
     * What a card of [call] offers (AD-7): the one place that decides it, for the card and for the check that follows. Approve and
     * Decline always. A plain chat's `shell_exec` and `shell_process_start` also the chat permission (AD-29); a chat of a project
     * the project's rules (AD-32). Scheduled tasks never get the chat permission or Always allow, only Block. A Skills-screen
     * install gets nothing more, and neither does a project scope without an ID.
     */
    private suspend fun offeredDecisions(task: Task, call: ToolCall): List<ApprovalDecision> = buildList {
        add(ApprovalDecision.APPROVE)
        add(ApprovalDecision.DENY)
        if (task.skill != null) return@buildList
        val scheduled = task.request.origin is Origin.Scheduled
        if (task.workspace is ConversationWorkspace.Plain) {
            if (call.name in GRANTABLE_TOOLS && !scheduled) add(ApprovalDecision.APPROVE_FOR_CONVERSATION)
        } else if (projectRules != null && task.context.projectId != null) {
            if (!scheduled && !alwaysAsksCard(call)) add(ApprovalDecision.APPROVE_FOR_PROJECT)
            add(ApprovalDecision.BLOCK_FOR_PROJECT)
        }
    }

    /**
     * A call whose card must always show, whatever a rule says (AD-32, AD-34): a goal, a schedule that may run shell commands, and
     * an update that takes that permission away, because only the user changes it. A connector call too: one project rule would cover
     * every service at once, so what runs without a card is set per connector instead (AD-38).
     */
    private suspend fun alwaysAsksCard(call: ToolCall): Boolean {
        if (call.name == GOAL_PROPOSE || call.name == CONNECTOR_CALL) return true
        if (call.name != SCHEDULE_CREATE && call.name != SCHEDULE_UPDATE) return false
        val args = parseToolArguments(call.argsJson) ?: return true
        val allowShell = args["allow_shell"] as? JsonPrimitive
        if (allowShell == null || allowShell.isString || allowShell.content != "false") return true
        if (call.name == SCHEDULE_CREATE) return false
        val scheduleId = (args["schedule_id"] as? JsonPrimitive)?.content?.trim() ?: return true
        return try {
            storedSchedule(scheduleId)?.allowShell == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }
    }

    /** [request] with the shell permission its schedule has now; what the caller put there never counts (AD-34). */
    private suspend fun withScheduleGrant(request: TaskRequest): TaskRequest {
        val origin = request.origin as? Origin.Scheduled ?: return request
        return request.copy(origin = origin.copy(allowShell = scheduleAllowsShell(origin.scheduleId, request)))
    }

    /**
     * True while the schedule lets the run of [request] use `shell_exec` without a card (AD-34): the permission is on and the
     * schedule still has the text and the conversation of that run, so a run never uses what was allowed for another text. Whether
     * the schedule is enabled does not matter, since one that runs once is switched off as it fires. A schedule that is gone or cannot
     * be read allows nothing.
     */
    private suspend fun scheduleAllowsShell(scheduleId: String, request: TaskRequest): Boolean {
        val schedule = try {
            storedSchedule(scheduleId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return false
        return schedule.allowShell && schedule.prompt == request.input && schedule.conversationId == request.conversationId
    }

    /** What the one check decided about a call (AD-7). */
    private sealed interface Gate {
        /** The call is not run; [text] is its error result. */
        data class Refuse(val text: String) : Gate

        /** The call runs; [source] says what let it skip a card, null when it has none to skip. */
        data class Run(val source: PermissionSource? = null) : Gate

        /** The call needs a card. */
        data object Ask : Gate
    }

    /**
     * The one check of every call, fresh or resumed (AD-7): `DENIED`, then the project's `BLOCK`, then this call's own card,
     * then the schedule's shell permission, the connector's own setting, the project's `ALLOW` or the chat permission, then the
     * risk class. The rule is read now, never remembered, and only for a call that would need a card, so `READ_ONLY` calls run
     * under a block. A rule that cannot be read lets nothing run: a fresh call asks, a call with its own card gets an error result.
     */
    private suspend fun checkCall(
        task: Task,
        call: ToolCall,
        risk: RiskAssessment,
        resumed: WaitingApproval?,
        fresh: Boolean,
        /** What the tool itself tells the model about a call it denies; the general text when it has none. */
        deniedText: String? = null,
        /** The user's own setting for this tool lets the call run without a card (AD-38). */
        allowedBySetting: Boolean = false,
    ): Gate {
        if (risk == RiskAssessment.DENIED) return Gate.Refuse(deniedText ?: DENIED_TEXT)
        // The card's own block counts even when its rule could not be stored, and whatever the call has become since.
        if (resumed?.resolution?.isBlock == true) return Gate.Refuse(BLOCKED_TEXT)
        when (risk) {
            RiskAssessment.READ_ONLY, RiskAssessment.LOCAL_WRITE -> return Gate.Run()
            RiskAssessment.DENIED, RiskAssessment.DESTRUCTIVE, RiskAssessment.FINANCIAL, RiskAssessment.EGRESS,
            RiskAssessment.PERSISTENT -> Unit
        }
        val projectId = task.context.projectId
        var rule: ProjectRuleEffect? = null
        if (projectId != null && projectRules != null) {
            try {
                rule = projectRules.rule(projectId, ruleKeyOf(call.name))?.effect
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return if (resumed != null) Gate.Refuse(RULE_UNREADABLE_TEXT) else Gate.Ask
            }
        }
        if (rule == ProjectRuleEffect.BLOCK) return Gate.Refuse(BLOCKED_TEXT)
        if (resumed != null) return Gate.Run()
        // Fresh calls of a model round only: audit-only rounds keep their cards.
        if (!fresh) return Gate.Ask
        val origin = task.request.origin
        // Both must be on: the permission as the run was admitted, and the schedule's permission now (AD-34).
        if (origin is Origin.Scheduled && origin.allowShell && call.name == SHELL_EXEC &&
            scheduleAllowsShell(origin.scheduleId, task.request)
        ) {
            return Gate.Run(PermissionSource.SCHEDULE)
        }
        if (allowedBySetting) return Gate.Run(PermissionSource.CONNECTOR)
        val offered = offeredDecisions(task, call)
        if (rule == ProjectRuleEffect.ALLOW && ApprovalDecision.APPROVE_FOR_PROJECT in offered) {
            return Gate.Run(PermissionSource.PROJECT_RULE)
        }
        if (task.request.conversationId in _conversationGrants.value && ApprovalDecision.APPROVE_FOR_CONVERSATION in offered) {
            return Gate.Run(PermissionSource.CONVERSATION)
        }
        return Gate.Ask
    }

    /** Stores the rule the user chose on a card, after its event is stored. A failure never undoes the decision (AD-32). */
    private suspend fun storeRule(task: Task, call: ToolCall, effect: ProjectRuleEffect) {
        val projectId = task.context.projectId
        val stored = try {
            projectId != null && projectRules != null && projectRules.setRule(projectId, ruleKeyOf(call.name), effect)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!stored) _ruleNotStored.trySend(RuleNotStored(projectId, ruleKeyOf(call.name), effect))
    }

    private fun isCancelled(task: Task): Boolean = synchronized(stateLock) { task.cancelled }

    private suspend fun ensureRunnable(task: Task) {
        currentCoroutineContext().ensureActive()
        if (isCancelled(task)) throw CancellationException()
    }

    private suspend fun publishApproval(task: Task, paused: SliceResult.Paused) = approvalLock.withLock {
        ensureRunnable(task)
        withContext(NonCancellable) {
            val now = clock.nowMillis()
            val approval = ToolApproval(ids.next(), paused.call, paused.risk, now + APPROVAL_LIFETIME_MS)
            val offered = offeredDecisions(task, paused.call.call)
            val event = TaskEvent.ApprovalRequested(
                ids.next(), task.taskId, now, approval,
                conversationGrantOffered = ApprovalDecision.APPROVE_FOR_CONVERSATION in offered, offeredDecisions = offered,
            )
            val elapsedDeadline = elapsedMillis() + APPROVAL_LIFETIME_MS
            val waiting = WaitingApproval(
                task, approval, paused.continuation, elapsedDeadline, ids.next(), event.id, offered = offered,
            )
            appendOrConfirm(task, event)
            approvals[approval.id] = waiting
            _pendingApprovals.value += event.id to PendingApproval(
                conversationId = task.request.conversationId,
                event = event,
                elapsedDeadline = elapsedDeadline,
                origin = task.request.origin,
            )
            parkActiveTask(task, waiting)
            waiting.expiryJob = scope.launch { resolveWhenDue(waiting) }
        }
    }

    private fun parkActiveTask(task: Task, waiting: WaitingApproval? = null) {
        synchronized(stateLock) {
            task.waiting = waiting
            task.job = null
            _active.value = null
            runnable--
            updatePending()
        }
    }

    private suspend fun resolveWhenDue(waiting: WaitingApproval) {
        while (true) {
            val nextCheck = try {
                approvalLock.withLock {
                    if (approvals[waiting.approval.id] !== waiting) return
                    val remaining = waiting.elapsedDeadline - elapsedMillis()
                    if (waiting.resolution != null || remaining <= 0 || isCancelled(waiting.task)) {
                        resolveWaiting(waiting)
                        return
                    }
                    remaining
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The request remains waiting if writing its resolution failed. Retry without dispatching.
                APPROVAL_WRITE_RETRY_MS
            }
            delay(nextCheck)
        }
    }

    /** Called with [approvalLock] held. The event must commit before the task changes state. */
    private suspend fun resolveWaiting(
        waiting: WaitingApproval,
        requested: ApprovalResolution? = null,
        grant: Boolean = false,
        rule: ProjectRuleEffect? = null,
    ): ApprovalResolution? = withContext(NonCancellable) {
        val task = waiting.task
        val approval = waiting.approval
        val resolution = waiting.resolution ?: run {
            val now = clock.nowMillis()
            val decision = when {
                isCancelled(task) -> ApprovalResolution.CANCELLED
                elapsedMillis() >= waiting.elapsedDeadline -> ApprovalResolution.EXPIRED
                else -> requested ?: return@withContext null
            }
            TaskEvent.ApprovalResolved(
                waiting.resolutionId, task.taskId, now, approval.id, approval.call.call.id, decision,
                conversationGrant = grant && decision == ApprovalResolution.APPROVED,
                projectRule = rule.takeIf { requested != null && decision == requested },
            ).also {
                // Keep the same decision and event ID if the database cannot confirm the write.
                waiting.resolution = it
            }
        }
        appendOrConfirm(task, resolution) { waiting.resolution = null }
        // Only after the event is stored, so memory and the log agree even across a crash or a retried write.
        if (resolution.conversationGrant && resolution.decision == ApprovalResolution.APPROVED) {
            _conversationGrants.update { it + task.request.conversationId }
        }
        resolution.projectRule?.let { storeRule(task, approval.call.call, it) }
        approvals.remove(approval.id)
        _pendingApprovals.value -= waiting.requestEventId
        waiting.expiryJob?.cancel()
        val decision = resolution.decision
        when (decision) {
            ApprovalResolution.APPROVED -> enqueueContinuation(waiting, approved)
            // A block refuses this call alone: the task goes on and the model hears about it (AD-32).
            ApprovalResolution.DENIED -> if (resolution.isBlock) {
                enqueueContinuation(waiting, approved)
            } else {
                task.approvalDeclined = true
                // At the limit the decline still gets its reply (AD-26), so only a Skills-screen install has nothing to say.
                if (task.skill == null) {
                    enqueueContinuation(waiting, queue)
                } else {
                    closeWaiting(task, failedEvent(task, FailureReason.APPROVAL_DENIED))
                }
            }
            ApprovalResolution.EXPIRED -> closeWaiting(task, failedEvent(task, FailureReason.APPROVAL_EXPIRED))
            ApprovalResolution.CANCELLED -> closeWaiting(task, cancelledEvent(task))
        }
        decision
    }

    private fun enqueueContinuation(waiting: WaitingApproval, destination: ArrayDeque<Work>) {
        val task = waiting.task
        synchronized(stateLock) {
            task.waiting = null
            destination.addLast(Work(task, waiting))
            runnable++
            updatePending()
        }
        wake.trySend(Unit)
    }

    private suspend fun closeWaiting(task: Task, event: TaskEvent) {
        synchronized(stateLock) { task.waiting = null }
        if (appendWaitingTerminal(task, event)) forgetParkedTask(task) else retryTerminalAudit(task, event)
    }

    private fun retryTerminalAudit(task: Task, terminal: TaskEvent, result: TaskEvent.ToolResult? = null) {
        scope.launch {
            var remainingResult = result
            do {
                delay(APPROVAL_WRITE_RETRY_MS)
            } while (!withContext(NonCancellable) {
                val pendingResult = remainingResult
                if (pendingResult != null) {
                    if (!tryAppendAudit(task, pendingResult)) return@withContext false
                    remainingResult = null
                }
                if (!appendWaitingTerminal(task, terminal)) return@withContext false
                forgetParkedTask(task)
                true
            })
        }
    }

    private suspend fun appendWaitingTerminal(task: Task, event: TaskEvent): Boolean {
        if (!tryAppendAudit(task, event)) return false
        val completed = when (event) {
            is TaskEvent.TaskFailed -> CompletedTask(
                task.taskId, task.request.conversationId, task.request.origin,
                answerText = null, failureReason = event.reason, approvalDeclined = task.approvalDeclined,
            )
            is TaskEvent.TaskCancelled -> CompletedTask(
                task.taskId, task.request.conversationId, task.request.origin,
                answerText = null, cancelled = true, approvalDeclined = task.approvalDeclined,
            )
            else -> null
        }
        if (completed != null) notifyCompleted(completed)
        return true
    }

    private suspend fun tryAppendAudit(task: Task, event: TaskEvent): Boolean = try {
        appendOrConfirm(task, event)
        true
    } catch (_: Exception) {
        false
    }

    private fun forgetParkedTask(task: Task) {
        synchronized(stateLock) {
            tasks.remove(task.taskId)
            updatePending()
        }
    }

    private suspend fun notifyCompleted(completed: CompletedTask) {
        // First, so the next round is queued before `busy` can clear; every ended task passes here (AD-35).
        goalStep(completed)
        try {
            onTaskCompleted(completed.copy(silent = isSilentRun(completed)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A broken notification listener must never break the queue or keep the service busy.
        }
    }

    /** Whether the result of a scheduled run needs no notification (AD-34). A log that cannot be read notifies. */
    private suspend fun isSilentRun(completed: CompletedTask): Boolean {
        if (completed.origin !is Origin.Scheduled || completed.cancelled || completed.failureReason != null) return false
        return try {
            ScheduleRuns.isSilent(events.history(completed.conversationId), completed.taskId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    // ---- Goals (AD-35) ----

    /** The goal [origin] belongs to is active at exactly this round. Called inside [admissionLock]. */
    private suspend fun isGoalRoundActive(origin: Origin.Goal): Boolean {
        val goal = projectGoals?.goal(origin.goalId) ?: return false
        return goal.status == GoalStatus.ACTIVE && goal.round == origin.round
    }

    /** The goal and round an ended task stands for: a round of a goal, or the task that proposed one (round 0). Null for any other task. */
    private fun goalOf(origin: Origin, taskId: String): Pair<String, Int>? {
        if (origin is Origin.Goal) return origin.goalId to origin.round
        val proposed = synchronized(stateLock) { tasks[taskId]?.proposedGoalId } ?: return null
        return proposed to 0
    }

    /**
     * What the end of a task means for its goal (AD-35): the one pure decision runs on the log, and the goal either moves on to the
     * next round, which is queued here before the task counts as ended, or leaves active. Recovery only closes tasks, and a submit
     * would wait for it: the start sweep pauses what a restart left. Never throws except to pass on a cancellation; a goal that
     * cannot be handled is paused, so it does not stay active without a task.
     */
    private suspend fun goalStep(completed: CompletedTask) {
        val goals = projectGoals ?: return
        if (!recovered.isCompleted) return
        val (goalId, round) = goalOf(completed.origin, completed.taskId) ?: return
        try {
            repeat(GOAL_CAS_ATTEMPTS) {
                val goal = goals.goal(goalId)
                // A stopped or moved-on goal is not touched: the round that ended was cancelled by it, or is not its current one.
                if (goal == null || goal.status != GoalStatus.ACTIVE || goal.round != round) return
                if (takeGoalStep(goals, goal, completed)) return
            }
            pauseGoal(goalId, round, GoalCause.TASK_FAILED)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            pauseGoal(goalId, round, GoalCause.TASK_FAILED)
        }
    }

    /** Decides on [goal] as it was just read and does it. Returns false when the goal changed meanwhile, so it must be read again. */
    private suspend fun takeGoalStep(goals: ProjectGoalPort, goal: ProjectGoal, completed: CompletedTask): Boolean {
        val log = events.history(completed.conversationId)
        var step = GoalDecision.after(log, goal, completed.taskId)
        if (step is GoalStep.Next && (completed.cancelled || completed.failureReason != null)) {
            step = GoalStep.End(GoalStatus.PAUSED, GoalCause.TASK_FAILED)
        }
        // A Stop accepted while the round closes: only what the round itself reported stays (AD-35).
        val ownTask = synchronized(stateLock) { tasks[completed.taskId] }
        val stopped = ownTask != null && isCancelled(ownTask)
        if (stopped && (step is GoalStep.Next || (step is GoalStep.End && step.cause in IDLE_OR_LIMIT))) {
            step = GoalStep.End(GoalStatus.PAUSED, GoalCause.CANCELLED)
        }
        when (step) {
            GoalStep.Next -> {
                startNextRound(goal)
                // A Stop that came after the check above and before this point; later ones see goalStepDone and act themselves.
                val late = synchronized(stateLock) { ownTask?.let { it.goalStepDone = true; it.cancelled } == true }
                if (late) pauseGoalAfterCancel(goal.id)
            }
            is GoalStep.End -> {
                val move = GoalMove(step.status, goal.round, step.cause, step.reason)
                if (!goals.transitionGoal(goal.id, GoalStatus.ACTIVE, goal.round, move, expectedText = goal.text)) return false
                announce(goal.id, step.cause)
            }
        }
        return true
    }

    /**
     * Moves an active goal to its next round and queues that round. A round that cannot be queued pauses the goal; with
     * [attachments] the failure is thrown instead, so the caller knows that its files were not taken.
     */
    private suspend fun startNextRound(goal: ProjectGoal, attachments: List<StagedAttachment> = emptyList()) {
        val goals = projectGoals ?: return
        val moved = try {
            goals.transitionGoal(goal.id, GoalStatus.ACTIVE, goal.round, GoalMove(GoalStatus.ACTIVE, goal.round + 1))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attachments.isNotEmpty()) throw e
            pauseGoal(goal.id, goal.round, GoalCause.NOT_STARTED)
            return
        }
        check(moved || attachments.isEmpty()) { "The goal was stopped before its first round" }
        // Stopped between the end of the round and now: nothing more runs.
        if (moved) submitRound(goal.copy(round = goal.round + 1), attachments)
    }

    /**
     * Queues round [goal]`.round`, which the goal is already active at. The run key and the admission predicate make it run once and
     * only while the goal is active at this round. A round that is not admitted pauses the goal, unless the goal was stopped. The
     * text is the goal's as stored now: the user may have changed it since [goal] was read. With [attachments] a failure is thrown.
     */
    private suspend fun submitRound(goal: ProjectGoal, attachments: List<StagedAttachment> = emptyList()) {
        val text = readGoalOrNull(goal.id)?.text ?: goal.text
        val hasNotes = projectMemory != null && goal.projectId != null
        val request = TaskRequest(
            Origin.Goal(goal.id, goal.round), goal.conversationId, GoalRound.text(text, goal.round, hasNotes),
            runKey = GoalRound.runKey(goal.id, goal.round), attachments = attachments,
        )
        val admitted = try {
            submitInternal(request) != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (attachments.isNotEmpty()) throw e
            false
        }
        check(admitted || attachments.isEmpty()) { "The first round was not admitted" }
        if (!admitted) pauseGoal(goal.id, goal.round, GoalCause.NOT_STARTED)
    }

    /** Pauses the goal if it is still active at [round]. Returns whether it did; never throws except to pass on a cancellation. */
    private suspend fun pauseGoal(goalId: String, round: Int, cause: GoalCause): Boolean {
        val goals = projectGoals ?: return false
        return try {
            val moved = goals.transitionGoal(goalId, GoalStatus.ACTIVE, round, GoalMove(GoalStatus.PAUSED, round, cause))
            if (moved) announce(goalId, cause)
            moved
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** The user's Stop reached a round whose goal step had gone on: the goal is paused without a word, and a round it queued is cancelled. */
    private suspend fun pauseGoalAfterCancel(goalId: String) {
        val goals = projectGoals ?: return
        try {
            repeat(GOAL_CAS_ATTEMPTS) {
                val goal = goals.goal(goalId) ?: return
                if (goal.status != GoalStatus.ACTIVE) return
                if (pauseGoal(goalId, goal.round, GoalCause.CANCELLED)) {
                    cancelGoalTasks(goalId)
                    return
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The goal stays as the store has it; End goal still ends it.
        }
    }

    /** The task ended and its end could not be stored, so no goal step ran: its goal is paused (AD-35). */
    private suspend fun pauseGoalOfTask(task: Task) {
        val (goalId, round) = goalOf(task.request.origin, task.taskId) ?: return
        pauseGoal(goalId, round, GoalCause.TASK_FAILED)
    }

    /** Tells the app that the goal ended on its own, once, unless the user did it. */
    private suspend fun announce(goalId: String, cause: GoalCause) {
        if (cause == GoalCause.CANCELLED || cause == GoalCause.USER_STOPPED) return
        try {
            projectGoals?.goal(goalId)?.let { onGoalEnded(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A broken listener must never break the queue.
        }
    }

    /** At start, after the cards a restart rebuilt are known: an active goal whose task did not come back is paused (AD-35). */
    private suspend fun sweepGoals() {
        val goals = projectGoals ?: return
        try {
            for (goal in goals.activeGoals()) {
                val alive = synchronized(stateLock) {
                    tasks.values.any { task ->
                        val origin = task.request.origin
                        (origin is Origin.Goal && origin.goalId == goal.id && origin.round == goal.round) || task.proposedGoalId == goal.id
                    }
                }
                if (!alive) pauseGoal(goal.id, goal.round, GoalCause.APP_RESTARTED)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The goals stay as they are, and an active goal without a task stays active until the next start's sweep; End goal still ends it.
        }
    }

    /**
     * Starts a goal in the chat [conversationId] and queues its first round at once (AD-35), with [attachments] as the files of that
     * round's message. If the round cannot be queued the goal is paused, and Resume goes on. With files the goal ends instead and
     * the failure is thrown: the caller still has the files, and a later round would start without them.
     */
    suspend fun startGoal(conversationId: String, text: String, attachments: List<StagedAttachment> = emptyList()): GoalStart {
        val goals = checkNotNull(projectGoals) { "Goals unavailable" }
        val clean = text.trim()
        if (clean.isEmpty() || ProjectGoals.isOverLimit(clean)) return GoalStart.Unavailable
        recovered.await()
        // The goal is stored and its round queued, or the caller is not cancelled halfway between the two.
        return withContext(NonCancellable) {
            when (val created = goals.createGoal(conversationId, clean)) {
                GoalCreation.AlreadyActive -> GoalStart.AlreadyActive
                GoalCreation.Unavailable -> GoalStart.Unavailable
                is GoalCreation.Created -> {
                    try {
                        startNextRound(created.goal, attachments)
                    } catch (e: Exception) {
                        admissionLock.withLock { stopWithinGate(goals, created.goal.id) }
                        throw e
                    }
                    GoalStart.Started(readGoalOrNull(created.goal.id) ?: created.goal)
                }
            }
        }
    }

    /** The goal as stored now, or null when it is gone or cannot be read: a caller that already acted must not fail on a re-read. */
    private suspend fun readGoalOrNull(goalId: String): ProjectGoal? =
        try {
            projectGoals?.goal(goalId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Resumes a paused or blocked goal with the next round number, and counts rounds without a tool call afresh from it (AD-35).
     * Returns whether the goal is active now. A goal that has used all its rounds becomes [GoalStatus.LIMIT_REACHED] instead.
     */
    suspend fun resumeGoal(goalId: String): Boolean {
        val goals = checkNotNull(projectGoals) { "Goals unavailable" }
        recovered.await()
        return withContext(NonCancellable) {
            repeat(GOAL_CAS_ATTEMPTS) {
                val goal = goals.goal(goalId) ?: return@withContext false
                if (!goal.status.isResumable) return@withContext false
                if (goal.round >= ProjectGoals.MAX_ROUNDS) {
                    goals.transitionGoal(goal.id, goal.status, goal.round, GoalMove(GoalStatus.LIMIT_REACHED, goal.round, GoalCause.ROUND_LIMIT))
                    return@withContext false
                }
                val next = goal.round + 1
                val move = GoalMove(GoalStatus.ACTIVE, next, countFromRound = next)
                if (goals.transitionGoal(goal.id, goal.status, goal.round, move)) {
                    submitRound(goal.copy(status = GoalStatus.ACTIVE, round = next, countFromRound = next, cause = null, reason = null))
                    return@withContext readGoalOrNull(goal.id)?.status == GoalStatus.ACTIVE
                }
            }
            false
        }
    }

    /** Changes what the goal says, for the rounds that start from now on (AD-35). Returns false when the goal has ended or the text does not fit. */
    suspend fun editGoal(goalId: String, text: String): Boolean {
        val goals = checkNotNull(projectGoals) { "Goals unavailable" }
        val clean = text.trim()
        if (clean.isEmpty() || ProjectGoals.isOverLimit(clean)) return false
        return goals.setGoalText(goalId, clean)
    }

    /**
     * The user's Pause (AD-35): the active goal is paused without a notification and its tasks are cancelled, behind the same gate as
     * [stopGoal], so no later round runs. It is the one stop button of a chat with a working goal, so the answer to a message that
     * runs or waits for the user there is cancelled too; a message still in the queue goes on. Returns whether the goal is paused now.
     */
    suspend fun pauseGoal(goalId: String): Boolean {
        val goals = checkNotNull(projectGoals) { "Goals unavailable" }
        recovered.await()
        return withContext(NonCancellable) {
            admissionLock.withLock {
                repeat(GOAL_CAS_ATTEMPTS) {
                    val goal = goals.goal(goalId) ?: return@withLock false
                    if (goal.status != GoalStatus.ACTIVE) return@withLock goal.status == GoalStatus.PAUSED
                    if (pauseGoal(goalId, goal.round, GoalCause.CANCELLED)) {
                        cancelStartedTasks(goal.conversationId)
                        cancelGoalTasks(goalId)
                        return@withLock true
                    }
                }
                false
            }
        }
    }

    /**
     * Ends the goal for good and cancels its tasks (AD-35). The change and the cancel happen inside [admissionLock], the gate
     * every round passes to be admitted: a round is either admitted before it and cancelled by it, or refused after it. Returns
     * whether the goal is [GoalStatus.STOPPED] now; a finished goal stays as it is.
     */
    suspend fun stopGoal(goalId: String): Boolean {
        val goals = checkNotNull(projectGoals) { "Goals unavailable" }
        recovered.await()
        return withContext(NonCancellable) { admissionLock.withLock { stopWithinGate(goals, goalId) } }
    }

    /** Called with [admissionLock] held. The goal may move on between the read and the change, so it is read again until the change holds. */
    private suspend fun stopWithinGate(goals: ProjectGoalPort, goalId: String): Boolean {
        repeat(GOAL_CAS_ATTEMPTS) {
            val goal = goals.goal(goalId) ?: return false
            if (goal.status == GoalStatus.STOPPED) return true
            if (goal.status == GoalStatus.DONE || goal.status == GoalStatus.LIMIT_REACHED) return false
            val move = GoalMove(GoalStatus.STOPPED, goal.round, GoalCause.USER_STOPPED)
            if (goals.transitionGoal(goal.id, goal.status, goal.round, move)) {
                cancelGoalTasks(goal.id)
                return true
            }
        }
        return false
    }

    /**
     * Cancels what runs, waits for the user or was just answered in [conversationId]; a task that has not started stays in the
     * queue. A task counts as running from the moment it leaves the queue, which is before it has a job.
     */
    private fun cancelStartedTasks(conversationId: String) {
        val ids = synchronized(stateLock) {
            val started = approved.map { it.task.taskId } + listOfNotNull(_active.value?.taskId)
            tasks.values.filter { it.request.conversationId == conversationId && (it.taskId in started || it.waiting != null) }.map { it.taskId }
        }
        ids.forEach(::cancel)
    }

    private fun cancelGoalTasks(goalId: String) {
        val ids = synchronized(stateLock) {
            tasks.values.filter { (it.request.origin as? Origin.Goal)?.goalId == goalId || it.proposedGoalId == goalId }.map { it.taskId }
        }
        ids.forEach(::cancel)
    }

    /**
     * Before a chat or a project is deleted (AD-35): ends the goals of [conversationIds] and cancels their rounds, then waits,
     * outside [admissionLock], until those tasks are gone. Returns false and changes nothing when any other kind of task is pending
     * in these chats: the deletion refuses then. The deletion itself still checks again under its own gate.
     */
    suspend fun endGoalsForDeletion(conversationIds: Set<String>): Boolean {
        val goals = projectGoals ?: return true
        if (conversationIds.isEmpty()) return true
        recovered.await()
        val ending = withContext(NonCancellable) {
            admissionLock.withLock {
                val pending = synchronized(stateLock) { tasks.values.filter { it.request.conversationId in conversationIds } }
                if (pending.any { it.request.origin !is Origin.Goal }) return@withLock null
                for (goal in goals.goalsOfConversations(conversationIds)) {
                    if (goal.status == GoalStatus.ACTIVE) stopWithinGate(goals, goal.id)
                }
                // A round of a goal that is not active any more is on its way out; it is cancelled too, so nothing waits long.
                pending.forEach { cancel(it.taskId) }
                pending.mapTo(HashSet()) { it.taskId }
            }
        } ?: return false
        if (ending.isNotEmpty()) {
            withContext(goalWaitDispatcher) {
                withTimeoutOrNull(GOAL_END_WAIT_MS) { _pendingTaskIds.first { pending -> ending.none { it in pending } } }
            }
        }
        return true
    }

    private class ToolFragments {
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private data class Reply(
        val text: String,
        val fragments: TreeMap<Int, ToolFragments>?,
        val terminal: LlmChunk?,
        val providerSwitch: ProviderSwitch?,
        val textOnlyFallback: Boolean = false,
        /** The final attempt's reasoning; the caller keeps it only with a tool reply. */
        val reasoning: Reasoning? = null,
        /** The final attempt left out an image of the message this answers (AD-33). */
        val imagesLeftOut: Boolean = false,
    )

    /** One provider request, from its `Routed` chunk until the next one or the end of the stream. */
    private class Attempt(val callNumber: Int, val providerId: String?, val modelId: String?) {
        var usage: LlmChunk.Usage? = null
    }

    /** [attempts] is the number of provider requests the reply may use; by default what is left of the task's limit. */
    private suspend fun readReply(
        task: Task,
        request: ContextRequest,
        instruction: LlmMessage? = null,
        attempts: Int = task.maxLlmCalls - task.llmCalls,
        /** False for a summary request, whose text goes to no one but the runner (AD-31). */
        streams: Boolean = true,
    ): Reply {
        if (attempts <= 0) return Reply("", null, LlmChunk.Failed(LlmError.BudgetExhausted), null)
        var routed = false
        var providerSwitch: ProviderSwitch? = null
        var textOnlyFallback = false
        var imagesLeftOut = false
        val text = StringBuilder()
        var fragments: TreeMap<Int, ToolFragments>? = null
        var attempt: Attempt? = null
        var unroutedUsage: LlmChunk.Usage? = null
        var reasoning: Reasoning? = null
        // Exactly one record per request that was sent, whether it worked or not (AD-11); never one for a request not made.
        suspend fun flushAttempt() {
            val sent = attempt ?: return
            attempt = null
            val usage = sent.usage
            appendOrConfirm(task, TaskEvent.LlmUsage(
                ids.next(), task.taskId, clock.nowMillis(), sent.callNumber, sent.providerId, sent.modelId,
                usage?.promptTokens, usage?.completionTokens, usage?.cacheReadTokens, usage?.cacheWriteTokens,
            ))
        }
        val terminal = try {
            llm.stream(
                request.copy(
                    instruction = instruction, maxAttempts = attempts, taskLimits = task.modelLimits.toMap(),
                    taskImages = task.modelImages.toMap(), target = task.model,
                ),
            ).firstOrNull { chunk ->
                when (chunk) {
                    is LlmChunk.TextDelta -> {
                        text.append(chunk.text)
                        if (streams && !request.requireCompleteText) {
                            _live.value = LiveAnswer(task.taskId, task.request.conversationId, text.toString())
                        }
                    }
                    is LlmChunk.ToolCallDelta -> {
                        // The last reply may not call tools (AD-26): a provider that ignores `tool_choice` still gets its call dropped.
                        if (request.toolChoice == ToolChoice.NONE) return@firstOrNull false
                        if (request.requireCompleteText || textOnlyFallback) return@firstOrNull true
                        val calls = fragments ?: TreeMap<Int, ToolFragments>().also { fragments = it }
                        val call = calls.getOrPut(chunk.index, ::ToolFragments)
                        chunk.nameFragment?.let(call.name::append)
                        chunk.argumentsFragment?.let(call.arguments::append)
                    }
                    is LlmChunk.Failed, is LlmChunk.Done -> return@firstOrNull true
                    is LlmChunk.Routed -> {
                        flushAttempt()
                        routed = true
                        task.llmCalls++
                        attempt = Attempt(task.llmCalls, chunk.providerId, chunk.modelId)
                        reasoning = null
                        providerSwitch = chunk.providerSwitch
                        textOnlyFallback = chunk.textOnlyFallback
                        imagesLeftOut = chunk.imagesLeftOut
                    }
                    is LlmChunk.ImagesLimited -> {
                        // The most limited of what was shown stays for the rest of the task, for that model only.
                        task.modelImages.merge(ModelRef(chunk.providerId, chunk.modelId), chunk.mode, ImageMode::limitedBy)
                    }
                    is LlmChunk.Usage -> attempt?.let { it.usage = chunk } ?: run { unroutedUsage = chunk }
                    is LlmChunk.ReasoningRecord -> reasoning = chunk.reasoning
                    is LlmChunk.LimitLearned -> {
                        // The refused request is complete: record it before the note, then keep the size for the next ones.
                        flushAttempt()
                        task.modelLimits.merge(ModelRef(chunk.providerId, chunk.modelId), chunk.tokens, ::minOf)
                        appendOrConfirm(task, TaskEvent.ContextLimitAdjusted(
                            ids.next(), task.taskId, clock.nowMillis(),
                            chunk.providerId, chunk.modelId, chunk.tokens, chunk.saved, chunk.userLimit,
                        ))
                    }
                }
                false
            }
        } catch (e: Throwable) {
            // Cancelling still records the request that was in flight, as far as its numbers are known.
            withContext(NonCancellable) { runCatching { flushAttempt() } }
            throw e
        }
        val error = (terminal as? LlmChunk.Failed)?.error
        // Direct ports can omit routing metadata; the typed terminal signals can also mean no attempt ran.
        val preflightFailure = error is LlmError.RouteExhausted || error == LlmError.BudgetExhausted ||
            error == LlmError.ContextLimitExceeded
        if (!routed && !preflightFailure) {
            task.llmCalls++
            attempt = Attempt(task.llmCalls, null, null).also { it.usage = unroutedUsage }
        }
        flushAttempt()
        return Reply(
            text.toString(), fragments, terminal, providerSwitch.takeIf { terminal is LlmChunk.Done }, textOnlyFallback,
            reasoning, imagesLeftOut,
        )
    }

    /**
     * One call of a reply. A call the model got wrong has no [tool] and carries [error], the text the model gets back instead
     * of a result (AD-26); the log keeps its original name and arguments.
     */
    private data class PreparedCall(
        val call: ToolCall,
        val tool: Tool? = null,
        val args: JsonObject = JsonObject(emptyMap()),
        val error: String? = null,
    ) {
        fun describe(): TaskEvent.RequestedToolCall {
            if (tool == null) {
                return TaskEvent.RequestedToolCall(call, UiText(UNKNOWN_TOOL_CARD, mapOf("name" to JsonPrimitive(call.name))))
            }
            val description = tool.describe(args)
            return TaskEvent.RequestedToolCall(call, description.copy(args = description.args.toMap()))
        }
    }

    /**
     * Null only when the reply maps to no call at all (a negative index, a missing name): that is the one repair. A name this task
     * does not have or arguments that are not a JSON object become a call with an [PreparedCall.error]. [truncated] says the
     * output limit ended the reply, which is the likely reason for arguments that stop short.
     */
    private fun prepareCalls(
        fragments: Map<Int, ToolFragments>,
        registry: Map<String, ToolRegistry.Entry>,
        truncated: Boolean,
    ): List<PreparedCall>? = buildList(fragments.size) {
        for ((index, fragmentsAtIndex) in fragments) {
            if (index < 0) return null
            val name = fragmentsAtIndex.name.toString()
            if (name.isBlank()) return null
            add(prepareCall(ToolCall(ids.next(), name, fragmentsAtIndex.arguments.toString()), registry, truncated))
        }
    }

    /** One named call against the tools the task has, or a stored one against the tools of today; [truncated] as in [prepareCalls]. */
    private fun prepareCall(call: ToolCall, registry: Map<String, ToolRegistry.Entry>, truncated: Boolean = false): PreparedCall {
        val tool = registry[call.name]?.tool
        val args = parseToolArguments(call.argsJson)
        return when {
            tool == null -> PreparedCall(call, error = unknownToolText(call.name, registry.keys))
            args == null -> PreparedCall(call, error = if (truncated) CUT_OFF_TEXT else badArgumentsText(call.name))
            else -> PreparedCall(call, tool, args)
        }
    }

    private class ToolRound(val calls: List<PreparedCall>) {
        var nextCall = 0
        var fallback: PreparedCall? = null
        private var nextBackup = 0

        /**
         * True for the call a restart rebuilt: the order of its backup searches is lost, so a failed search is the model's result
         * and no backup is tried. The next call of the round has backups as usual (AD-22).
         */
        var backupsLost = false

        fun nextBackup(search: FallbackTool, original: PreparedCall, ids: IdGenerator): PreparedCall? {
            while (nextBackup < MAX_SEARCH_BACKUPS) {
                val tool = search.fallbackAttempt(nextBackup++) ?: continue
                if (tool.assess(original.args) == RiskAssessment.EGRESS) {
                    return PreparedCall(original.call.copy(id = ids.next()), tool, original.args)
                }
            }
            return null
        }

        fun completeCall() {
            nextCall++
            fallback = null
            nextBackup = 0
            backupsLost = false
        }
    }

    private class ModelTurn(val prompt: ContextRequest, val registry: Map<String, ToolRegistry.Entry>)

    private class Continuation(
        val model: ModelTurn?,
        val round: ToolRound,
    )

    private sealed interface SliceResult {
        data object Recorded : SliceResult
        data class Finished(
            val text: String? = null,
            val providerSwitch: ProviderSwitch? = null,
            val textOnlyFallback: Boolean = false,
            val imagesLeftOut: Boolean = false,
        ) : SliceResult
        data class Failed(val reason: FailureReason) : SliceResult
        data class Paused(
            val call: TaskEvent.RequestedToolCall,
            val risk: RiskAssessment,
            val continuation: Continuation? = null,
        ) : SliceResult
    }

    private suspend fun runSlice(work: Work): SliceResult {
        val task = work.task
        val waiting = work.resumed
        task.skill?.let { return runSkillInstall(task, it, waiting) }
        var resumed = waiting?.continuation
        if (waiting != null) {
            val resolution = waiting.resolution
            val declined = resolution?.isDecline == true
            if (resolveWorkspace(task.request.conversationId) != task.workspace) {
                return SliceResult.Failed(if (declined) FailureReason.APPROVAL_DENIED else FailureReason.TOOL_DENIED)
            }
            // A card a restart rebuilt has no prompt or round yet: they are built now, from the log and the tools of today.
            waiting.restored?.let { restored ->
                resumed = rebuildRound(task, restored) ?: return SliceResult.Failed(FailureReason.SKILL_CATALOG_UNREADABLE)
            }
            if (declined) return replyAfterDecline(task, checkNotNull(resumed))
        }
        val model = resumed?.model
            ?: modelTurnFor(task)
            ?: return SliceResult.Failed(FailureReason.SKILL_CATALOG_UNREADABLE)
        val prompt = model.prompt
        val registry = model.registry
        var round = resumed?.round
        var resumedApproval = work.resumed
        var toolTurn = round != null
        // A reply that was refused as too long gets one compaction and one more request (AD-30).
        var compactedAfterRefusal = false
        while (true) {
            if (round == null) {
                ensureRunnable(task)
                if (task.llmCalls >= task.maxLlmCalls) return finalReply(task, prompt)
                compact(task, prompt, forced = false)
                val reply = readReply(task, prompt)
                val failure = (reply.terminal as? LlmChunk.Failed)?.error
                // The router ran out of calls during this reply: the task gets its last answer, not a failure (AD-26).
                if (failure == LlmError.BudgetExhausted) return finalReply(task, prompt)
                if (failure.isTooLong && !compactedAfterRefusal && reply.text.isEmpty() && reply.fragments == null) {
                    compactedAfterRefusal = true
                    // Nothing was streamed. Whatever the router already tried, one summary may make the request fit (AD-30, AD-31).
                    if (compact(task, prompt, forced = true)) continue
                }
                if (failure != null && failure != LlmError.MalformedToolCall) return SliceResult.Failed(failure.toReason())
                if (reply.textOnlyFallback) {
                    if (reply.terminal !is LlmChunk.Done || reply.fragments != null || reply.text.isBlank()) {
                        return SliceResult.Failed(FailureReason.SERVER)
                    }
                    return SliceResult.Finished(reply.text, reply.providerSwitch, textOnlyFallback = true, imagesLeftOut = reply.imagesLeftOut)
                }
                val fragments = reply.fragments
                val done = reply.terminal as? LlmChunk.Done
                val calls = if (fragments != null && done != null) prepareCalls(fragments, registry, done.truncated) else null
                if (failure == LlmError.MalformedToolCall || (fragments != null && calls == null)) {
                    _live.value = null
                    appendOrConfirm(task, TaskEvent.ToolCallRejected(ids.next(), task.taskId, clock.nowMillis(), task.llmCalls))
                    if (task.repaired) return SliceResult.Failed(FailureReason.MALFORMED_TOOL_CALL)
                    if (task.llmCalls >= task.maxLlmCalls) return finalReply(task, prompt)
                    appendOrConfirm(task, TaskEvent.LlmRetry(ids.next(), task.taskId, clock.nowMillis(), task.llmCalls + 1))
                    task.repaired = true
                    // The instruction stays in place for the rest of the task, so later requests only extend this prefix.
                    prompt.appendInstruction(REPAIR_INSTRUCTION)
                    continue
                }
                if (calls == null) {
                    return if (reply.text.isEmpty() || (toolTurn && done == null)) {
                        SliceResult.Failed(FailureReason.SERVER)
                    } else {
                        SliceResult.Finished(reply.text, reply.providerSwitch, imagesLeftOut = reply.imagesLeftOut)
                    }
                }
                _live.value = null
                val describedCalls = calls.map { it.describe() }
                ensureRunnable(task)
                val event = withContext(NonCancellable) {
                    recordProviderSwitch(task, reply.providerSwitch)
                    TaskEvent.ToolCallRequested(ids.next(), task.taskId, clock.nowMillis(), reply.text, describedCalls)
                        .also { append(task, it) }
                }
                prompt.append(event, reply.reasoning)
                round = ToolRound(calls)
                compactedAfterRefusal = false
            }

            runToolRound(task, round, model, resumedApproval)?.let { return it }
            // The round has ended: what its refused updates showed the model is the version the next request's writes are checked against.
            task.memoryVersions.adoptWaiting()
            resumedApproval = null
            round = null
            toolTurn = true
            _live.value = null
        }
    }

    /** What came of one summary request (AD-31). */
    private enum class Summarized {
        APPLIED,

        /** The model refused the request as too long and its window is lower now, so a second request sends fewer units. */
        REFUSED_AS_TOO_LONG,
        FAILED,
        NOTHING_TO_COVER,
    }

    /** The window `W` compaction works with: the task's model or the default, lowered by what a refusal of this task showed (AD-30). */
    private suspend fun windowOf(task: Task): Int {
        val limits = llm.limits(task.model)
        val lowered = limits.model?.let { task.modelLimits[it] }
        return if (lowered == null) limits.window else minOf(limits.window, lowered)
    }

    /**
     * Summarizes the older part of the chat when the context has grown past the threshold (AD-31), before the next request; with
     * [forced], after a provider refused a request as too long, whatever the size and the waits say. At most two summary requests
     * run for one crossing, whether the second is for what the first left or after a refusal of the first. Never at the call limit:
     * a summary needs a call, and the reply after it needs one more. A summary that fails never fails the task. Returns whether the
     * prompt now carries a new summary.
     */
    private suspend fun compact(task: Task, prompt: ContextRequest, forced: Boolean): Boolean {
        val conversationId = task.request.conversationId
        var applied = false
        var summaries = 0
        var attempted: Int? = null
        try {
            while (summaries < MAX_SUMMARIES_PER_CROSSING) {
                if (task.maxLlmCalls - task.llmCalls < MIN_CALLS_TO_COMPACT) break
                ensureRunnable(task)
                val window = windowOf(task)
                val estimate = prompt.estimate(window)
                if (!(forced && !applied)) {
                    if (estimate <= ContextBudget.threshold(window)) break
                    if (summaries == 0) {
                        // Neither a summary just made nor one that just failed is made again before the context grew by 10 % of `W`.
                        // A context that does not fit, as after a switch to a smaller model, waits only for a failed one: turns would
                        // be dropped meanwhile.
                        val growth = ContextBudget.growthBeforeNext(window)
                        val lastSize = prompt.estimateAfterLastCompaction.takeIf { estimate <= ContextBudget.requestTokens(window) }
                        val waitsFrom = listOfNotNull(lastSize, failedSummaryAt[conversationId])
                        if (waitsFrom.any { estimate < it.toLong() + growth }) break
                    }
                }
                summaries++
                attempted = estimate
                when (summarize(task, prompt, window, estimate)) {
                    Summarized.APPLIED -> {
                        applied = true
                        failedSummaryAt.remove(conversationId)
                    }
                    // Tried once more with the smaller window; when that fails too, the wait starts from here.
                    Summarized.REFUSED_AS_TOO_LONG -> failedSummaryAt[conversationId] = estimate
                    Summarized.FAILED -> {
                        failedSummaryAt[conversationId] = estimate
                        break
                    }
                    Summarized.NOTHING_TO_COVER -> break
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A broken port or store must not turn a long chat into a failed task; the oldest turns are dropped, as before. The
            // failure starts the same wait as any other failed summary, so the next round does not ask again.
            attempted?.let { failedSummaryAt[conversationId] = it }
        }
        return applied
    }

    /**
     * One summary request and what follows it: the reply is accepted, cut to its limit, or refused; an accepted one is appended to
     * the log first and then applied to the prompt in place, so a card that waits keeps this very request (AD-31). Its text goes
     * to no one: not to the chat, not to a log line, and its tool calls and its provider switch are ignored.
     */
    private suspend fun summarize(task: Task, prompt: ContextRequest, window: Int, estimateBefore: Int): Summarized {
        val limitTokens = ContextBudget.summaryTokens(window)
        val instruction = Compaction.instruction(limitTokens, hasEarlierSummary = prompt.estimateAfterLastCompaction != null)
        val plan = prompt.planCompaction(window, instruction) ?: return Summarized.NOTHING_TO_COVER
        val reply = readReply(task, plan.request, instruction, attempts = task.maxLlmCalls - task.llmCalls - 1, streams = false)
        val failure = (reply.terminal as? LlmChunk.Failed)?.error
        if (failure != null) {
            return if (failure.isTooLong && windowOf(task) < window) Summarized.REFUSED_AS_TOO_LONG else Summarized.FAILED
        }
        val done = reply.terminal as? LlmChunk.Done ?: return Summarized.FAILED
        if (reply.text.isBlank()) return Summarized.FAILED
        val text = Compaction.clip(reply.text.trim(), limitTokens).let {
            if (done.truncated && !it.endsWith(Compaction.CUT_NOTE)) it + Compaction.CUT_NOTE else it
        }
        val recorded = TaskEvent.ContextCompacted(
            ids.next(), task.taskId, clock.nowMillis(), text, plan.coveredTaskIds, plan.partialTaskId, plan.partialLastEventId,
            estimateBefore, estimateAfter = 0,
        )
        val event = recorded.copy(estimateAfter = prompt.estimateAfter(recorded, window))
        // A summary that leaves the context no smaller would only make it grow; nothing is recorded (the user message of a turn cut
        // between two rounds stays, so what the summary replaces is not simply what was sent).
        if (event.estimateAfter >= estimateBefore) return Summarized.FAILED
        ensureRunnable(task)
        appendOrConfirm(task, event)
        prompt.applyCompaction(event)
        return Summarized.APPLIED
    }

    /** The tools and pinned content a fresh request starts from; null when the installed skills cannot be read. */
    private suspend fun modelTurnFor(task: Task): ModelTurn? {
        val skills = try {
            skillCatalog?.active().orEmpty()
        } catch (_: IOException) {
            return null
        }
        // Read once here, so every request of the task and every card it waits on carry the same notes; a task a restart rebuilt reads again.
        val notes = readNotes(task)
        val registry = registryFor(task)
        val history = events.history(task.request.conversationId)
        val prompt = ContextAssembler.capture(
            history,
            task.taskId,
            task.context.workspaceId?.let { instructionsForWorkspace(it) },
            skills,
            task.request.origin,
            task.context.scope,
            canRunShell = SHELL_EXEC in registry,
            canInstallSkills = SKILL_INSTALL_PLAN in registry,
            images = readPictures(task, history),
            notes = notes,
        ).copy(tools = registry.values.map { it.definition })
        return ModelTurn(prompt, registry)
    }

    /**
     * The notes of the task's project (AD-35), also for a scheduled task, and the version of each file that `memory_update` checks its
     * writes against. A project that is gone, a read that fails and a file that is no note give no notes and never fail the task: an
     * update then finds the file changed and shows its content.
     */
    private suspend fun readNotes(task: Task): ProjectNotes? {
        task.memoryVersions.reset()
        val port = projectMemory ?: return null
        val projectId = task.context.projectId ?: return null
        val read = try {
            port.read(projectId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        for (file in MemoryFile.entries) task.memoryVersions.seen(file, MemoryUpdateTool.versionOf(read[file]))
        return ProjectNotes.of(read)
    }

    /**
     * The bytes of the pictures a request of [task] may carry, read here because assembling is not suspending (AD-33). A copy that is
     * missing or damaged is not in the result, so its picture is told by its path. This is also how a task that was rebuilt after a
     * restart gets its pictures back.
     */
    private suspend fun readPictures(task: Task, history: List<TaskEvent>): Map<String, ByteArray> {
        val port = attachmentBlobs ?: return emptyMap()
        val wanted = ContextAssembler.picturesFor(history, task.taskId)
        if (wanted.isEmpty()) return emptyMap()
        val read = LinkedHashMap<String, ByteArray>()
        for (image in wanted) {
            try {
                port.read(task.request.conversationId, image)?.let { read[image.blobId] = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Told by its path.
            }
        }
        return read
    }

    /**
     * Builds what a live card would have kept in memory, for a card a restart rebuilt (AD-22): the tools and pinned content as they
     * are now, the prompt up to the answered card's round (the request, and the results of the calls before the card), and the
     * round with the stored call IDs and arguments. A call whose tool is gone, or whose backup search is not offered any more,
     * becomes a call with an error, so the model hears of it and the task goes on. Null when the skills cannot be read.
     */
    private suspend fun rebuildRound(task: Task, restored: RestoredRound): Continuation? {
        val model = modelTurnFor(task) ?: return null
        model.prompt.append(restored.request)
        for (result in restored.results) model.prompt.append(result)
        val calls = restored.request.calls.map { prepareCall(it.call, model.registry) }
        val round = ToolRound(calls)
        round.nextCall = restored.nextCall
        round.backupsLost = true
        restored.backup?.let { stored ->
            round.fallback = backupOf(calls[restored.nextCall], stored)
        }
        return Continuation(model, round)
    }

    /**
     * The backup search a card was for. Backups are told apart by their description, which names the destination: the one whose
     * description is the stored one. When there is none any more, the call has an error and is not run.
     */
    private fun backupOf(original: PreparedCall, stored: TaskEvent.RequestedToolCall): PreparedCall {
        val search = original.tool as? FallbackTool
        val args = parseToolArguments(stored.call.argsJson)
        if (search != null && args != null) {
            for (slot in 0 until MAX_SEARCH_BACKUPS) {
                val tool = search.fallbackAttempt(slot) ?: continue
                if (tool.assess(args) != RiskAssessment.EGRESS) continue
                val backup = PreparedCall(stored.call, tool, args)
                if (backup.describe() == stored) return backup
            }
        }
        return PreparedCall(stored.call, error = CHANGED_TEXT)
    }

    /** Shares approval and fallback handling between model calls and audit-only chat actions. */
    private suspend fun runToolRound(
        task: Task,
        round: ToolRound,
        model: ModelTurn?,
        resumed: WaitingApproval?,
    ): SliceResult? {
        var resumedApproval = resumed
        while (round.nextCall < round.calls.size) {
            ensureRunnable(task)
            val original = round.calls[round.nextCall]
            val call = round.fallback ?: original
            val tool = call.tool
            val approvalDeadline = resumedApproval?.elapsedDeadline
            // The card answers this call only, whether or not the call still has a tool: it never carries over to the next one.
            val resumedHere = resumedApproval
            resumedApproval = null
            // A card a restart rebuilt: a call that is not what was approved any more gets an error result, not a failed task (AD-22).
            val restoredCard = resumedHere?.restored != null
            var permission: PermissionSource? = null
            // A call that is wrong or not allowed gets this error as its result and never executes (AD-26).
            var refusal: String? = call.error
            if (tool != null) {
                val risk = tool.assess(call.args)
                val gate = if (resumedHere != null) {
                    val approval = resumedHere.approval
                    // A call the user blocked on its card is refused whatever it has become since.
                    val blockedOnCard = resumedHere.resolution?.isBlock == true
                    if (risk == RiskAssessment.DENIED && !blockedOnCard && !restoredCard) {
                        recordToolDenial(task, call.call.id)
                        return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
                    }
                    // The rule is read first: a block set while the card waited refuses the call, changed or not, and the
                    // approval must still be alive after that read.
                    var checked = checkCall(task, call.call, risk, resumedHere, fresh = false, deniedText = tool.deniedText(call.args))
                    if (checked is Gate.Run) {
                        if (risk != approval.risk || call.describe() != approval.call) {
                            if (!restoredCard) return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
                            checked = Gate.Refuse(CHANGED_TEXT)
                        }
                        if (elapsedMillis() >= resumedHere.elapsedDeadline) {
                            return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
                        }
                    }
                    checked
                } else {
                    if (model == null && risk != RiskAssessment.EGRESS) {
                        recordToolDenial(task, call.call.id)
                        return SliceResult.Failed(FailureReason.TOOL_DENIED)
                    }
                    // A backup search that no rule allows asks here, like the search before it; one a rule allows runs.
                    checkCall(
                        task, call.call, risk, null, fresh = model != null, deniedText = tool.deniedText(call.args),
                        allowedBySetting = tool.allowedBySetting(call.args),
                    )
                }
                when (gate) {
                    is Gate.Refuse -> refusal = gate.text
                    is Gate.Run -> permission = gate.source
                    Gate.Ask -> return SliceResult.Paused(call.describe(), risk, Continuation(model, round))
                }
            }
            ensureRunnable(task)
            val outcome = if (refusal != null || tool == null) {
                ToolOutcome(checkNotNull(refusal), succeeded = false)
            } else {
                try {
                    when {
                        model == null -> {
                            val deadline = checkNotNull(approvalDeadline)
                            (tool as SearchAttemptTool).executeApproved(call.args) {
                                if (elapsedMillis() >= deadline) throw SearchApprovalExpiredException()
                            }
                        }
                        else -> tool.execute(call.args, task.context)
                    }
                } catch (e: Exception) {
                    if (e is SearchApprovalExpiredException) return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
                    if (e !is FallbackDestinationChangedException && e !is SkillPlanChangedException) throw e
                    // A call a live card approved fails the task; one a rule, the chat permission or a restored card allowed is
                    // only not run (AD-7, AD-22).
                    if (permission == null && !restoredCard) {
                        recordToolDenial(task, call.call.id)
                        return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
                    }
                    refusal = CHANGED_TEXT
                    permission = null
                    ToolOutcome(CHANGED_TEXT, succeeded = false)
                }
            }
            // The goal exists from here on, whether or not this record is stored: its round 1 follows when the task ends (AD-35).
            if (call.tool is GoalProposeTool) (outcome.effect as? GoalCreated)?.let { task.proposedGoalId = it.goalId }
            // Only a search that really ran and failed moves on to its backups; a refused call is just an error result.
            val failedSearch = if (refusal == null && outcome.succeeded == false && !round.backupsLost) {
                original.tool as? FallbackTool
            } else {
                null
            }
            val modelCallId = if (failedSearch == null && model != null) original.call.id else null
            val reminder = if (modelCallId == null) null else repeatReminder(task, original.call)
            lateinit var result: TaskEvent.ToolResult
            // What the runner's own tools show in the chat; the same effect from any other tool shows nothing.
            val shownEffect = when (call.tool) {
                is CanvasShowTool -> outcome.effect as? CanvasShow
                is FormShowTool -> outcome.effect as? FormShow
                else -> null
            }
            val recorded = withContext(NonCancellable) {
                // The action already ran: a Stop during the file write must not lose its record.
                val spillPath = if (modelCallId == null) null else spill(task, call.call.id, outcome)
                result = TaskEvent.ToolResult(
                    ids.next(), task.taskId, clock.nowMillis(), call.call.id,
                    // The page or the form is stored once, as its own event.
                    if (shownEffect == null) outcome else outcome.copy(effect = null),
                    modelCallId = modelCallId,
                    viaConversationGrant = permission == PermissionSource.CONVERSATION,
                    permissionSource = permission,
                    reminder = reminder,
                    spillPath = spillPath,
                )
                if (!tryAppendAudit(task, result)) {
                    // Retry the audit, not an action already dispatched, on the model path and the audit-only path alike.
                    parkActiveTask(task)
                    retryTerminalAudit(task, failedEvent(task, FailureReason.SERVER), result)
                    return@withContext false
                }
                // Without this record the run counts as not reported and notifies, so a failed write does not fail the task (AD-34).
                if (call.tool is ScheduleReportTool) (outcome.effect as? ScheduleReport)?.let { report ->
                    tryAppendAudit(
                        task,
                        TaskEvent.ScheduleReported(ids.next(), task.taskId, clock.nowMillis(), report.outcome, report.summary),
                    )
                }
                // The result says a canvas or a form is in the chat, so one that could not be stored ends the task (AD-36, AD-37).
                val shown = when (shownEffect) {
                    is CanvasShow -> TaskEvent.CanvasShown(
                        ids.next(), task.taskId, clock.nowMillis(), shownEffect.title, shownEffect.html, shownEffect.expects,
                    )
                    is FormShow -> TaskEvent.FormShown(
                        ids.next(), task.taskId, clock.nowMillis(), shownEffect.title, shownEffect.components, shownEffect.dataModel,
                    )
                    else -> null
                }
                if (shown != null && !tryAppendAudit(task, shown)) {
                    parkActiveTask(task)
                    retryTerminalAudit(task, failedEvent(task, FailureReason.SERVER))
                    return@withContext false
                }
                true
            }
            if (!recorded) return SliceResult.Recorded
            if (failedSearch != null) {
                ensureRunnable(task)
                val backup = round.nextBackup(failedSearch, original, ids)
                    ?: return SliceResult.Failed(FailureReason.WEB_SEARCH_EXHAUSTED)
                // Logged either way; the next turn of the loop checks it, so a rule that allows the search lets it run without a card.
                startBackup(task, round, backup)
                continue
            }
            model?.prompt?.append(result)
            round.completeCall()
        }
        return null
    }

    /** The path of the file that now holds a large output, or null when it is small or could not be saved, which never fails the task (AD-31). */
    private suspend fun spill(task: Task, callId: String, outcome: ToolOutcome): String? {
        if (!outcome.isLargeText) return null
        val port = spills ?: return null
        val scope = task.context.scope ?: return null
        return try {
            port.write(scope, task.request.conversationId, callId, outcome.output)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Counts this exact call (same name, same arguments in any key order) in the task. The 3rd, 5th and 8th time the result
     * carries a reminder after its content; the call itself is never blocked (AD-26). Arguments that do not parse compare as text.
     */
    private fun repeatReminder(task: Task, call: ToolCall): String? {
        val key = repeatKey(call)
        val times = (task.repeats[key] ?: 0) + 1
        task.repeats[key] = times
        if (times != 3 && times != 5 && times != 8) return null
        return APP_MESSAGE_LABEL + "You have now made this exact call $times times in this task. " +
            "Change your approach, or stop and answer with what you have."
    }

    private fun repeatKey(call: ToolCall): String =
        call.name + "\u0000" + (parseToolArguments(call.argsJson)?.canonical() ?: call.argsJson)

    /**
     * No skill runtime exists, and the tools of [RUNNER_TOOLS] are the runner's own (AD-21): a provider can never expose one of
     * their names. The runner's install tool is built for this task's conversation, so it only ever sees that conversation's plan.
     */
    private fun registryFor(task: Task): Map<String, ToolRegistry.Entry> {
        val snapshot = tools.snapshot(task.context, task.request)
        val provided = snapshot.filterKeys { it !in RUNNER_TOOLS }
        val own = listOfNotNull<Tool>(installTool(task), memoryTool(task), scheduleReportTool(task), canvasTool(task), formTool(task)) + goalTools(task)
        if (own.isEmpty()) return provided
        // Sorted again with the runner's own tools in place, so the request and the prompt list one order.
        return (provided + own.associate { it.name to ToolRegistry.Entry(ToolDefinition(it.name, it.description, it.inputSchema), it) })
            .sortedByName()
    }

    /** `memory_update` only in the chats of a project and never in a scheduled run (AD-35); a scheduled run still gets the notes. */
    private fun memoryTool(task: Task): Tool? {
        val port = projectMemory ?: return null
        val projectId = task.context.projectId ?: return null
        if (task.request.origin is Origin.Scheduled || task.skill != null) return null
        return MemoryUpdateTool(port, projectId, task.memoryVersions)
    }

    /**
     * `goal_propose` in the tasks the user starts by writing, and `goal_update` in the rounds of a goal; never in a scheduled run or
     * a skill install (AD-35). A provider can never supply either.
     */
    private fun goalTools(task: Task): List<Tool> {
        val goals = projectGoals ?: return emptyList()
        if (task.skill != null) return emptyList()
        return when (task.request.origin) {
            is Origin.Scheduled -> emptyList()
            is Origin.Goal -> listOf(GoalUpdateTool())
            Origin.User, is Origin.Continue, is Origin.Canvas, is Origin.Form -> listOf(GoalProposeTool(goals, task.request.conversationId))
        }
    }

    /** `schedule_report` in scheduled runs and nowhere else (AD-34). A provider can never supply it. */
    private fun scheduleReportTool(task: Task): Tool? = if (task.request.origin is Origin.Scheduled) ScheduleReportTool() else null

    /** `canvas_show` wherever the user may look at it: never in a scheduled run or a skill install (AD-36). A provider can never supply it. */
    private fun canvasTool(task: Task): Tool? =
        if (showsCanvases && task.request.origin !is Origin.Scheduled && task.skill == null) CanvasShowTool() else null

    /** `form_show` wherever the user may look at it: never in a scheduled run or a skill install (AD-37). A provider can never supply it. */
    private fun formTool(task: Task): Tool? =
        if (showsCanvases && task.request.origin !is Origin.Scheduled && task.skill == null) FormShowTool() else null

    private fun installTool(task: Task): SkillInstallTool? {
        val plans = skillPlans ?: return null
        if (skillCatalog == null) return null
        return SkillInstallTool(plans, task.request.conversationId)
    }

    /** The Skills screen's install: the runner-owned tool's card and commit, audited without a model turn. */
    private suspend fun runSkillInstall(
        task: Task,
        action: SkillInstall,
        waiting: WaitingApproval?,
    ): SliceResult {
        val tool = checkNotNull(installTool(task)) { "Skill plans unavailable" }
        val args = JsonObject(mapOf("plan" to JsonPrimitive(action.planDigest)))
        if (waiting == null) {
            // The plan was replaced or removed before the card: there is nothing to approve.
            if (tool.assess(args) != RiskAssessment.PERSISTENT) return SliceResult.Failed(FailureReason.TOOL_DENIED)
            val call = TaskEvent.RequestedToolCall(ToolCall(ids.next(), SKILL_INSTALL, args.toString()), tool.describe(args))
            appendOrConfirm(task, TaskEvent.ToolCallRequested(
                ids.next(), task.taskId, clock.nowMillis(), "", listOf(call), auditOnly = true,
            ))
            return SliceResult.Paused(call, RiskAssessment.PERSISTENT)
        }

        check(waiting.resolution?.decision == ApprovalResolution.APPROVED)
        if (resolveWorkspace(task.request.conversationId) != task.workspace) {
            return SliceResult.Failed(FailureReason.TOOL_DENIED)
        }
        if (tool.assess(args) != waiting.approval.risk || tool.describe(args) != waiting.approval.call.description) {
            return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
        }
        ensureRunnable(task)
        if (elapsedMillis() >= waiting.elapsedDeadline) return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
        // Once a change begins, finish its audit even if cancellation arrives during the commit.
        withContext(NonCancellable) {
            var reason = FailureReason.SKILL_INSTALL_FAILED
            val outcome = try {
                tool.execute(args, task.context)
            } catch (_: SkillPlanChangedException) {
                reason = FailureReason.APPROVAL_CHANGED
                ToolOutcome("The skill plan changed after approval. Nothing was installed.", succeeded = false)
            }
            val result = TaskEvent.ToolResult(
                ids.next(), task.taskId, clock.nowMillis(), waiting.approval.call.call.id, outcome, modelCallId = null,
            )
            val terminal = when {
                outcome.succeeded == true -> TaskEvent.TaskFinished(ids.next(), task.taskId, clock.nowMillis())
                else -> failedEvent(task, reason)
            }
            val resultStored = tryAppendAudit(task, result)
            if (!resultStored || !tryAppendAudit(task, terminal)) {
                // Keep deletion blocked, but free the runner. Retry the audit, never the approved action.
                parkActiveTask(task)
                retryTerminalAudit(task, terminal, if (resultStored) null else result)
            }
        }
        return SliceResult.Recorded
    }

    private suspend fun startBackup(task: Task, round: ToolRound, call: PreparedCall) {
        append(task, TaskEvent.ToolCallRequested(
            ids.next(), task.taskId, clock.nowMillis(), "", listOf(call.describe()),
            auditOnly = true,
        ))
        round.fallback = call
    }

    private suspend fun replyAfterDecline(task: Task, continuation: Continuation): SliceResult {
        val prompt = checkNotNull(continuation.model).prompt
        val round = continuation.round
        val declinedResults = buildList(round.calls.size - round.nextCall) {
            for (index in round.nextCall until round.calls.size) {
                val outcome = when {
                    index != round.nextCall ->
                        "This action was skipped after the user declined an earlier action in this batch. It was not executed."
                    round.fallback != null ->
                        "The earlier search failed. The user declined the backup search. It was not executed."
                    else -> "The user declined this action. It was not executed."
                }
                add(LlmMessage(Role.TOOL, outcome, toolCallId = round.calls[index].call.id))
            }
        }
        ensureRunnable(task)
        return finalReply(task, prompt, declinedResults)
    }

    /**
     * The one reply every limit path ends in (AD-26): the task has used its AI calls, so the model is asked, with at most
     * [LAST_REPLY_ATTEMPTS] provider requests beyond the limit, for what it has to say now.
     *
     * Without [declined] it is the best answer from the work so far: the tool list stays in the request and only `tool_choice`
     * says none may be called. With [declined] it is the usual reply after a decline, which still gets the task's remaining calls
     * first and uses the extra ones only when none are left or the router runs out of them. A reply that fails or is blank fails
     * the task: with [FailureReason.BUDGET_EXHAUSTED] for the best answer, with the decline's own reason otherwise.
     */
    private suspend fun finalReply(task: Task, prompt: ContextRequest, declined: List<LlmMessage>? = null): SliceResult {
        val request = if (declined == null) {
            prompt.copy(toolChoice = ToolChoice.NONE)
        } else {
            prompt.copy(additionalResults = declined, tools = emptyList(), requireCompleteText = true)
        }
        val instruction = if (declined == null) lastReplyInstruction(task.maxLlmCalls) else DECLINE_INSTRUCTION
        suspend fun read(attempts: Int): Reply? = try {
            readReply(task, request, instruction, attempts)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val remaining = if (declined == null) 0 else task.maxLlmCalls - task.llmCalls
        var reply = if (remaining > 0) read(remaining) else null
        val ranOut = reply != null && (reply.terminal as? LlmChunk.Failed)?.error == LlmError.BudgetExhausted
        if (remaining <= 0 || ranOut) {
            recordBudgetReached(task)
            ensureRunnable(task)
            reply = read(LAST_REPLY_ATTEMPTS)
        }
        if (reply != null && reply.terminal is LlmChunk.Done && reply.text.isNotBlank()) {
            return SliceResult.Finished(reply.text, reply.providerSwitch, reply.textOnlyFallback, reply.imagesLeftOut)
        }
        if (declined == null) return SliceResult.Failed(FailureReason.BUDGET_EXHAUSTED)
        val reason = when (val error = (reply?.terminal as? LlmChunk.Failed)?.error) {
            is LlmError.RouteExhausted -> error.toReason()
            LlmError.ContextLimitExceeded, is LlmError.ContextOverflow -> FailureReason.CONTEXT_LIMIT_EXCEEDED
            else -> FailureReason.APPROVAL_DENIED
        }
        return SliceResult.Failed(reason)
    }

    private suspend fun recordBudgetReached(task: Task) {
        if (task.budgetReached) return
        appendOrConfirm(task, TaskEvent.BudgetReached(ids.next(), task.taskId, clock.nowMillis(), task.maxLlmCalls))
        task.budgetReached = true
    }

    private suspend fun recordProviderSwitch(task: Task, providerSwitch: ProviderSwitch?) {
        if (providerSwitch == null) return
        appendOrConfirm(task, TaskEvent.ProviderSwitched(
            ids.next(), task.taskId, clock.nowMillis(),
            providerSwitch.primaryName, providerSwitch.backupName, providerSwitch.reason,
        ))
    }

    private suspend fun recordToolDenial(task: Task, callId: String) =
        append(task, TaskEvent.ToolExecutionDenied(ids.next(), task.taskId, clock.nowMillis(), callId))

    private fun failedEvent(task: Task, reason: FailureReason) =
        TaskEvent.TaskFailed(ids.next(), task.taskId, clock.nowMillis(), reason)

    private fun cancelledEvent(task: Task) = TaskEvent.TaskCancelled(ids.next(), task.taskId, clock.nowMillis())

    private suspend fun fail(task: Task, reason: FailureReason) = append(task, failedEvent(task, reason))

    private suspend fun recordCancellation(task: Task) = append(task, cancelledEvent(task))

    private suspend fun append(task: Task, event: TaskEvent) = events.append(task.request.conversationId, event)

    private suspend fun appendOrConfirm(task: Task, event: TaskEvent, onConfirmedAbsent: () -> Unit = {}) {
        try {
            append(task, event)
        } catch (e: Exception) {
            // Storage can report an error after commit, so confirm by the event's unique ID.
            val stored = runCatching { events.history(task.request.conversationId).any { it.id == event.id } }.getOrNull()
            if (stored == false) onConfirmedAbsent()
            if (stored != true) throw e
        }
    }

    private fun LlmError.toReason(): FailureReason = when (this) {
        is LlmError.AuthFailed -> FailureReason.AUTH_FAILED
        is LlmError.RateLimited -> FailureReason.RATE_LIMITED
        is LlmError.QuotaExhausted -> FailureReason.QUOTA_EXHAUSTED
        is LlmError.Network -> FailureReason.NETWORK
        is LlmError.ToolsUnsupported, is LlmError.ToolChoiceUnsupported, is LlmError.Server,
        is LlmError.ImagesUnsupported, is LlmError.ImagesRejected -> FailureReason.SERVER
        is LlmError.MalformedToolCall -> FailureReason.MALFORMED_TOOL_CALL
        is LlmError.RouteExhausted -> when (reason) {
            ProviderSwitchReason.RATE_LIMITED -> FailureReason.RATE_LIMITED
            ProviderSwitchReason.QUOTA_EXHAUSTED -> FailureReason.QUOTA_EXHAUSTED
            ProviderSwitchReason.AUTH_FAILED -> FailureReason.AUTH_FAILED
            ProviderSwitchReason.TOOLS_UNSUPPORTED, ProviderSwitchReason.CONTEXT_LIMIT, null -> FailureReason.ROUTE_EXHAUSTED
        }
        LlmError.BudgetExhausted -> FailureReason.BUDGET_EXHAUSTED
        LlmError.ContextLimitExceeded, is LlmError.ContextOverflow -> FailureReason.CONTEXT_LIMIT_EXCEEDED
    }

    private companion object {
        const val SKILL_INSTALL = SkillInstallTool.NAME
        const val SKILL_RUN = "skill_run"
        const val SKILL_INSTALL_PLAN = "skill_install_plan"

        /** The tools only the runner supplies: a provider can never expose one of these names. */
        val RUNNER_TOOLS = setOf(SKILL_INSTALL, SKILL_RUN, MEMORY_UPDATE, GOAL_PROPOSE, GOAL_UPDATE, SCHEDULE_REPORT, CANVAS_SHOW, FORM_SHOW)
        const val GOAL_CAS_ATTEMPTS = 16
        private val IDLE_OR_LIMIT = setOf(GoalCause.NO_TOOL_CALLS, GoalCause.ROUND_LIMIT)

        /** How long a deletion waits for the rounds of a stopped goal to end; the deletion then checks again and refuses if one is left. */
        const val GOAL_END_WAIT_MS = 30_000L
        const val SCHEDULE_CREATE = "schedule_create"
        const val SCHEDULE_UPDATE = "schedule_update"
        val GRANTABLE_TOOLS = setOf(SHELL_EXEC, SHELL_PROCESS_START)
        const val APPROVAL_LIFETIME_MS = 12 * 60 * 60 * 1_000L
        const val APPROVAL_WRITE_RETRY_MS = 1_000L
        const val UNKNOWN_TOOL_CARD = "card.tool.unknown"

        /** At most this many summary requests for one crossing of the threshold (AD-31). */
        const val MAX_SUMMARIES_PER_CROSSING = 2

        /** A summary needs one call and the reply after it needs one more (AD-31). */
        const val MIN_CALLS_TO_COMPACT = 2

        /** Provider requests the last reply may use beyond the limit: backups and a retry without `tool_choice` (AD-26). */
        const val LAST_REPLY_ATTEMPTS = 4
        const val DENIED_TEXT = "This call was not allowed here, or its arguments do not fit this tool, so it was not run. " +
            "Check the tool's arguments, or take another approach."
        const val BLOCKED_TEXT = "The user blocked this tool in this project, so the call was not run. Do not try it again. " +
            "Take another approach, or tell the user what you could not do."
        const val RULE_UNREADABLE_TEXT = "The app could not read this project's tool permissions, so the call was not run. " +
            "Take another approach, or tell the user what you could not do."
        const val CHANGED_TEXT = "The action changed after it was allowed, so the call was not run. " +
            "Look at the current state and, if it is still needed, make the call again."
        const val CUT_OFF_TEXT = "The reply was cut off by the output limit while this call was being written, so the call " +
            "was not run. Send smaller calls, for example write a large file in several steps."

        fun unknownToolText(name: String, available: Collection<String>) =
            "There is no tool named ${JsonPrimitive(name)}, so the call was not run. " +
                "The available tools are: ${available.joinToString(", ").ifEmpty { "none" }}."

        fun badArgumentsText(name: String) =
            "The arguments of this call to $name are not a valid JSON object, so the call was not run. " +
                "Send the call again with valid JSON arguments."

        fun lastReplyInstruction(limit: Int) = LlmMessage(
            Role.USER,
            APP_MESSAGE_LABEL + "This task reached its limit of $limit AI calls and no more tools can run. Give the user your best " +
                "answer now from what you already have: what is done, what is not, and what comes next. Do not call tools.",
        )
        val REPAIR_INSTRUCTION = LlmMessage(
            Role.USER,
            APP_MESSAGE_LABEL + "Your previous tool call reply was malformed. Reply with complete calls to the available tools " +
                "using valid JSON objects for every call's arguments, or answer in plain text.",
        )
        val DECLINE_INSTRUCTION = LlmMessage(
            Role.USER,
            APP_MESSAGE_LABEL + "The user declined an action. Acknowledge that it was not executed and suggest a safe alternative " +
                "in plain text. Do not call tools or claim the declined or skipped actions were performed.",
        )
    }
}

/** The provider refused the request as too long: it said so, or the request did not fit the limit the router knows (AD-30). */
private val LlmError?.isTooLong: Boolean
    get() = this is LlmError.ContextOverflow || this == LlmError.ContextLimitExceeded

/** The arguments with every object's keys in order, so the same call in another key order compares equal. */
private fun JsonElement.canonical(): String = when (this) {
    is JsonObject -> entries.sortedBy { it.key }.joinToString(",", "{", "}") { (key, value) ->
        JsonPrimitive(key).toString() + ":" + value.canonical()
    }
    is JsonArray -> joinToString(",", "[", "]") { it.canonical() }
    else -> toString()
}
