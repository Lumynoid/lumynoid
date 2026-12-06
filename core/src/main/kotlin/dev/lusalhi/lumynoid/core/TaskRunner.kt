package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.util.TreeMap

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

/** Summary delivered to [TaskRunner]'s completion hook after terminal events are written, before `busy` clears. */
data class CompletedTask(
    val taskId: String,
    val conversationId: String,
    val origin: Origin,
    val answerText: String?,
    val failureReason: FailureReason? = null,
    val cancelled: Boolean = false,
    val approvalDeclined: Boolean = false,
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
    /** Read once per fresh request; repair and approval continuations keep the captured instructions. */
    private val instructionsForWorkspace: suspend (String) -> String? = { null },
    /** Invoked after terminal events are persisted and before `busy` clears. */
    private val onTaskCompleted: suspend (CompletedTask) -> Unit = {},
    /** Checked inside [admissionLock] for [Origin.Scheduled] requests so deleted/disabled schedules never admit tasks (AD-16). */
    private val isScheduledRunActive: suspend (String) -> Boolean = { true },
    private val skillCatalog: SkillCatalog? = null,
    private val cliSkillRuntime: CliSkillRuntime? = null,
    private val skillSearch: (() -> FallbackTool)? = null,
) : ApprovalPort {
    private sealed interface SkillAction {
        class Search(val query: String) : SkillAction
        sealed interface Proposal : SkillAction
        class Install(val artifact: SkillArtifact) : Proposal
        class Pair(val pairing: SkillAccountPairing) : Proposal
    }

    private class Task(
        val taskId: String,
        val request: TaskRequest,
        val maxLlmCalls: Int,
        val workspace: ConversationWorkspace,
        val skill: SkillAction?,
        val skillInput: SkillInput?,
    ) {
        val context = ToolContext(
            taskId = taskId,
            conversationId = request.conversationId,
            workspaceId = (workspace as? ConversationWorkspace.Project)?.workspaceId,
            projectId = (workspace as? ConversationWorkspace.Project)?.projectId,
        )
        var llmCalls = 0
        var repaired = false
        var cancelled = false
        @Volatile
        var approvalDeclined = false
        var job: Job? = null
        var waiting: WaitingApproval? = null
    }

    private class Work(val task: Task, val resumed: WaitingApproval? = null)

    private class WaitingApproval(
        val task: Task,
        val approval: ToolApproval,
        val continuation: Continuation?,
        val elapsedDeadline: Long,
        val resolutionId: String,
        val requestEventId: String,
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

    private val _pendingApprovals = MutableStateFlow<Map<String, PendingApproval>>(emptyMap())
    /** Completed once crash recovery has closed the tasks of the previous run; submit waits for it. */
    private val recovered = CompletableDeferred<Unit>()

    val live: StateFlow<LiveAnswer?> = _live.asStateFlow()

    /** The task being executed, set before its first token and cleared after it ended. */
    val active: StateFlow<ActiveTask?> = _active.asStateFlow()

    /** True while a task is submitting, runnable or running. Waiting for approval does not keep it true. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Conversations with unfinished tasks, including those waiting for approval; null during recovery. */
    val pendingConversations: StateFlow<Set<String>?> = _pendingConversations.asStateFlow()

    /** Live approvals keyed by request event ID; historical requests are never restored as live. */
    val pendingApprovals: StateFlow<Map<String, PendingApproval>> = _pendingApprovals.asStateFlow()

    init {
        scope.launch {
            try {
                recoverInterrupted()
            } finally {
                _pendingConversations.value = emptySet()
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

    /** AD-22: tasks left without a terminal event by a crash or kill are closed before new work starts. */
    private suspend fun recoverInterrupted() {
        val tasks = try {
            events.unfinishedTasks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed recovery must not keep the queue from running.
            return
        }
        for (task in tasks) {
            try {
                events.append(
                    task.conversationId,
                    TaskEvent.TaskFailed(ids.next(), task.taskId, clock.nowMillis(), FailureReason.INTERRUPTED),
                )
                notifyCompleted(
                    CompletedTask(
                        taskId = task.taskId,
                        conversationId = task.conversationId,
                        origin = task.origin,
                        answerText = null,
                        failureReason = FailureReason.INTERRUPTED,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep closing the other tasks.
            }
        }
    }

    private fun updatePending() {
        _pendingConversations.value = tasks.values.mapTo(mutableSetOf()) { it.request.conversationId }
        _busy.value = runnable > 0
    }

    /** Records the task and its user message, queues it, and returns the task id. */
    suspend fun submit(request: TaskRequest, skillInput: SkillInput? = null): String =
        checkNotNull(submitInternal(request, skillInput)) { "Duplicate task runKey: ${request.runKey}" }

    /**
     * Records the task with a durable deduplication [runKey] (AD-16), queues it, and returns the task id,
     * or null when a task with the same [runKey] was already recorded or its schedule is no longer active.
     */
    suspend fun submit(request: TaskRequest, runKey: String): String? {
        require(runKey.isNotBlank()) { "The task runKey must not be blank" }
        return submitInternal(request.copy(runKey = runKey), skillInput = null)
    }

    private suspend fun submitInternal(request: TaskRequest, skillInput: SkillInput?): String? {
        val limit = maxLlmCalls()
        require(limit > 0) { "The LLM call limit must be positive" }
        require(skillInput == null || request.origin == Origin.User) { "Only chat users can select skill input" }
        return enqueue(request, limit, skillInput = skillInput)
    }

    /** Discovery is a chat action, not a model turn or an install authorization. */
    suspend fun submitSkillSearch(conversationId: String, query: String): String {
        require(query.isNotBlank() && query.length <= 128 && query.none { it.isISOControl() })
        return enqueueSkillAction(conversationId, SkillAction.Search(query))
    }

    /** Queues an app-selected immutable artifact outside the model conversation and tool registry. */
    suspend fun submitSkillInstall(
        conversationId: String,
        artifact: SkillArtifact,
        source: String = if (artifact.cli == null) SkillArtifact.BUNDLED_SOURCE else SkillArtifact.LOCAL_SOURCE,
        localDocumentName: String? = null,
    ): String {
        checkNotNull(skillCatalog) { "Skill catalog unavailable" }
        require(artifact.cli == null || cliSkillRuntime?.available == true) { "CLI skill runtime unavailable" }
        val commands = if (cliSkillRuntime?.financialSkills?.containsKey(artifact.id) == true) emptyList()
            else artifact.cli?.proposedOfflineCommands.orEmpty()
        val snapshot = artifact.withInstallApproval(source, commands, localDocumentName)
        return enqueueSkillAction(conversationId, SkillAction.Install(snapshot))
    }

    /** Only app-issued pairing proposals for installed, registered archive revisions can reach the card. */
    suspend fun submitSkillPair(conversationId: String, pairing: SkillAccountPairing): String {
        require(activePairingRevision(pairing.policy) != null) { "Skill revision is not registered for account access" }
        return enqueueSkillAction(conversationId, SkillAction.Pair(pairing))
    }

    private suspend fun activePairingRevision(policy: SkillAccountPolicy): SkillArtifact? {
        val runtime = cliSkillRuntime ?: return null
        if (!runtime.available || policy.skillId in runtime.financialSkills ||
            runtime.accounts?.registrations?.get(policy.skillId) !== policy || policy.destinations.isEmpty()
        ) return null
        return skillCatalog?.active()?.firstOrNull { it.id == policy.skillId && it.cli?.sha256 == policy.archiveSha256 }
    }

    private suspend fun enqueueSkillAction(conversationId: String, action: SkillAction): String =
        checkNotNull(enqueue(TaskRequest(Origin.User, conversationId, ""), limit = 0, skill = action))

    private suspend fun enqueue(
        request: TaskRequest,
        limit: Int,
        skill: SkillAction? = null,
        skillInput: SkillInput? = null,
    ): String? {
        recovered.await()
        val now = clock.nowMillis()
        val task = admissionLock.withLock {
            if (request.origin is Origin.Scheduled && !isScheduledRunActive(request.origin.scheduleId)) {
                return@withLock null
            }
            val workspace = resolveWorkspace(request.conversationId)
                ?: if (request.origin is Origin.Scheduled) {
                    return@withLock null
                } else {
                    error("Conversation workspace unavailable")
                }
            val task = Task(ids.next(), request, limit, workspace, skill, skillInput)
            synchronized(stateLock) {
                tasks[task.taskId] = task
                runnable++
                updatePending()
            }
            task
        } ?: return null
        try {
            val created = events.createTask(task.taskId, request, now, task.context.workspaceId)
            if (!created) {
                synchronized(stateLock) {
                    tasks.remove(task.taskId)
                    runnable--
                    updatePending()
                }
                return null
            }
            append(task, TaskEvent.TaskQueued(ids.next(), task.taskId, now))
            if (skill == null) {
                append(task, TaskEvent.UserMessage(ids.next(), task.taskId, now, request.origin, request.input))
            }
            synchronized(stateLock) { queue.addLast(Work(task)) }
            wake.trySend(Unit)
        } catch (e: Throwable) {
            synchronized(stateLock) {
                tasks.remove(task.taskId)
                runnable--
                updatePending()
            }
            throw e
        }
        return task.taskId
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
        val (job, waiting) = synchronized(stateLock) {
            val task = tasks[taskId] ?: return
            if (task.cancelled) return
            task.cancelled = true
            task.job to task.waiting
        }
        job?.cancel()
        if (waiting != null) scope.launch { resolveWhenDue(waiting) }
    }

    override suspend fun resolve(approvalId: String, decision: ApprovalDecision): Boolean = approvalLock.withLock {
        val waiting = approvals[approvalId] ?: return@withLock false
        val requested = when (decision) {
            ApprovalDecision.APPROVE -> ApprovalResolution.APPROVED
            ApprovalDecision.DENY -> ApprovalResolution.DENIED
        }
        try {
            resolveWaiting(waiting, requested) == requested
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
                    runCatching {
                        if (cancelled) {
                            recordCancellation(task)
                            notifyCompleted(
                                CompletedTask(
                                    task.taskId, task.request.conversationId, task.request.origin,
                                    answerText = null, cancelled = true, approvalDeclined = task.approvalDeclined,
                                ),
                            )
                        } else {
                            val reason = if (task.skill is SkillAction.Install) {
                                FailureReason.SKILL_INSTALL_FAILED
                            } else {
                                FailureReason.SERVER
                            }
                            fail(task, reason)
                            notifyCompleted(
                                CompletedTask(
                                    task.taskId, task.request.conversationId, task.request.origin,
                                    answerText = null, failureReason = reason,
                                    approvalDeclined = task.approvalDeclined,
                                ),
                            )
                        }
                    }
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

    private fun isCancelled(task: Task): Boolean = synchronized(stateLock) { task.cancelled }

    private suspend fun ensureRunnable(task: Task) {
        currentCoroutineContext().ensureActive()
        if (isCancelled(task)) throw CancellationException()
    }

    private suspend fun publishApproval(task: Task, paused: SliceResult.Paused) = approvalLock.withLock {
        ensureRunnable(task)
        withContext(NonCancellable) {
            val now = clock.nowMillis()
            val lifetime = if (task.skill is SkillAction.Pair) PAIRING_APPROVAL_LIFETIME_MS else APPROVAL_LIFETIME_MS
            val approval = ToolApproval(ids.next(), paused.call, paused.risk, now + lifetime)
            val event = TaskEvent.ApprovalRequested(ids.next(), task.taskId, now, approval)
            val elapsedDeadline = elapsedMillis() + lifetime
            val waiting = WaitingApproval(task, approval, paused.continuation, elapsedDeadline, ids.next(), event.id)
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
            TaskEvent.ApprovalResolved(waiting.resolutionId, task.taskId, now, approval.id, approval.call.call.id, decision).also {
                // Keep the same decision and event ID if the database cannot confirm the write.
                waiting.resolution = it
            }
        }
        appendOrConfirm(task, resolution) { waiting.resolution = null }
        approvals.remove(approval.id)
        _pendingApprovals.value -= waiting.requestEventId
        waiting.expiryJob?.cancel()
        val decision = resolution.decision
        when (decision) {
            ApprovalResolution.APPROVED -> enqueueContinuation(waiting, approved)
            ApprovalResolution.DENIED -> {
                task.approvalDeclined = true
                if (task.skill == null && task.llmCalls < task.maxLlmCalls) {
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
        try {
            onTaskCompleted(completed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A broken notification listener must never break the queue or keep the service busy.
        }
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
    )

    private suspend fun readReply(task: Task, request: ContextRequest, instruction: LlmMessage? = null): Reply {
        val remaining = task.maxLlmCalls - task.llmCalls
        if (remaining <= 0) return Reply("", null, LlmChunk.Failed(LlmError.BudgetExhausted), null)
        var routed = false
        var providerSwitch: ProviderSwitch? = null
        var textOnlyFallback = false
        val text = StringBuilder()
        var fragments: TreeMap<Int, ToolFragments>? = null
        val terminal = llm.stream(request.copy(instruction = instruction, maxAttempts = remaining)).firstOrNull { chunk ->
            when (chunk) {
                is LlmChunk.TextDelta -> {
                    text.append(chunk.text)
                    if (!request.requireCompleteText) {
                        _live.value = LiveAnswer(task.taskId, task.request.conversationId, text.toString())
                    }
                }
                is LlmChunk.ToolCallDelta -> {
                    if (request.requireCompleteText || textOnlyFallback) return@firstOrNull true
                    val calls = fragments ?: TreeMap<Int, ToolFragments>().also { fragments = it }
                    val call = calls.getOrPut(chunk.index, ::ToolFragments)
                    chunk.nameFragment?.let(call.name::append)
                    chunk.argumentsFragment?.let(call.arguments::append)
                }
                is LlmChunk.Failed, LlmChunk.Done -> return@firstOrNull true
                is LlmChunk.Routed -> {
                    routed = true
                    task.llmCalls++
                    providerSwitch = chunk.providerSwitch
                    textOnlyFallback = chunk.textOnlyFallback
                }
                is LlmChunk.Usage -> Unit
            }
            false
        }
        val error = (terminal as? LlmChunk.Failed)?.error
        // Direct ports can omit routing metadata; the typed terminal signals can also mean no attempt ran.
        val preflightFailure = error == LlmError.RouteExhausted || error == LlmError.BudgetExhausted ||
            error == LlmError.ContextLimitExceeded
        if (!routed && !preflightFailure) task.llmCalls++
        return Reply(
            text.toString(), fragments, terminal, providerSwitch.takeIf { terminal == LlmChunk.Done }, textOnlyFallback,
        )
    }

    private data class PreparedCall(
        val tool: Tool,
        val args: JsonObject,
        val call: ToolCall,
    ) {
        fun describe(): TaskEvent.RequestedToolCall {
            val description = tool.describe(args)
            return TaskEvent.RequestedToolCall(call, description.copy(args = description.args.toMap()))
        }
    }

    private fun prepareCalls(
        fragments: Map<Int, ToolFragments>,
        registry: Map<String, ToolRegistry.Entry>,
    ): List<PreparedCall>? = buildList(fragments.size) {
        for ((index, fragmentsAtIndex) in fragments) {
            if (index < 0) return null
            val name = fragmentsAtIndex.name.toString()
            val tool = registry[name]?.tool ?: return null
            val argsJson = fragmentsAtIndex.arguments.toString()
            val args = parseToolArguments(argsJson) ?: return null
            add(PreparedCall(tool, args, ToolCall(ids.next(), name, argsJson)))
        }
    }

    private class ToolRound(val calls: List<PreparedCall>) {
        var nextCall = 0
        var fallback: PreparedCall? = null
        private var nextBackup = 0

        fun nextBackup(search: FallbackTool, original: PreparedCall, ids: IdGenerator): PreparedCall? {
            while (nextBackup < MAX_SEARCH_BACKUPS) {
                val tool = search.fallbackAttempt(nextBackup++) ?: continue
                if (tool.assess(original.args) == RiskAssessment.EGRESS) {
                    return PreparedCall(tool, original.args, original.call.copy(id = ids.next()))
                }
            }
            return null
        }

        fun completeCall() {
            nextCall++
            fallback = null
            nextBackup = 0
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
        when (val action = task.skill) {
            is SkillAction.Search -> return runSkillSearch(task, action, waiting)
            is SkillAction.Proposal -> return runSkillAction(task, action, waiting)
            null -> Unit
        }
        if (waiting != null) {
            val declined = waiting.resolution?.decision == ApprovalResolution.DENIED
            if (resolveWorkspace(task.request.conversationId) != task.workspace) {
                return SliceResult.Failed(if (declined) FailureReason.APPROVAL_DENIED else FailureReason.TOOL_DENIED)
            }
            if (declined) return replyAfterDecline(task, checkNotNull(waiting.continuation))
        }
        val resumed = waiting?.continuation
        val model = resumed?.model ?: run {
            val skills = try {
                skillCatalog?.active().orEmpty()
            } catch (_: IOException) {
                return SliceResult.Failed(FailureReason.SKILL_CATALOG_UNREADABLE)
            }
            val registry = registryFor(task, skills)
            val prompt = ContextAssembler.capture(
                events.history(task.request.conversationId),
                task.taskId,
                task.context.workspaceId?.let { instructionsForWorkspace(it) },
                skills,
            ).copy(tools = registry.values.map { it.definition })
            ModelTurn(prompt, registry)
        }
        val prompt = model.prompt
        val registry = model.registry
        var round = resumed?.round
        var resumedApproval = work.resumed
        var toolTurn = round != null
        var repairNext = false
        while (true) {
            if (round == null) {
                ensureRunnable(task)
                val reply = readReply(task, prompt, if (repairNext) REPAIR_INSTRUCTION else null)
                repairNext = false
                val failure = (reply.terminal as? LlmChunk.Failed)?.error
                if (failure != null && failure != LlmError.MalformedToolCall) return SliceResult.Failed(failure.toReason())
                if (reply.textOnlyFallback) {
                    if (reply.terminal != LlmChunk.Done || reply.fragments != null || reply.text.isBlank()) {
                        return SliceResult.Failed(FailureReason.SERVER)
                    }
                    return SliceResult.Finished(reply.text, reply.providerSwitch, textOnlyFallback = true)
                }
                val fragments = reply.fragments
                val calls = if (fragments != null && reply.terminal == LlmChunk.Done) prepareCalls(fragments, registry) else null
                if (failure == LlmError.MalformedToolCall || (fragments != null && calls == null)) {
                    _live.value = null
                    appendOrConfirm(task, TaskEvent.ToolCallRejected(ids.next(), task.taskId, clock.nowMillis(), task.llmCalls))
                    if (task.repaired) return SliceResult.Failed(FailureReason.MALFORMED_TOOL_CALL)
                    if (task.llmCalls >= task.maxLlmCalls) return SliceResult.Failed(FailureReason.BUDGET_EXHAUSTED)
                    appendOrConfirm(task, TaskEvent.LlmRetry(ids.next(), task.taskId, clock.nowMillis(), task.llmCalls + 1))
                    task.repaired = true
                    repairNext = true
                    continue
                }
                if (calls == null) {
                    return if (reply.text.isEmpty() || (toolTurn && reply.terminal != LlmChunk.Done)) {
                        SliceResult.Failed(FailureReason.SERVER)
                    } else {
                        SliceResult.Finished(reply.text, reply.providerSwitch)
                    }
                }
                val denied = calls.firstOrNull { it.tool.assess(it.args) == RiskAssessment.DENIED }
                _live.value = null
                val describedCalls = calls.map { it.describe() }
                ensureRunnable(task)
                val event = withContext(NonCancellable) {
                    if (denied == null) recordProviderSwitch(task, reply.providerSwitch)
                    TaskEvent.ToolCallRequested(
                        ids.next(), task.taskId, clock.nowMillis(),
                        if (denied == null) reply.text else "",
                        describedCalls,
                        deniedCallIds = if (denied == null) emptyList() else listOf(denied.call.id),
                    ).also { append(task, it) }
                }
                if (denied != null) return SliceResult.Failed(FailureReason.TOOL_DENIED)
                prompt.append(event)
                round = ToolRound(calls)
            }

            runToolRound(task, round, model, resumedApproval)?.let { return it }
            resumedApproval = null
            round = null
            toolTurn = true
            _live.value = null
        }
    }

    /** Shares approval and fallback handling between model calls and audit-only chat actions. */
    private suspend fun runToolRound(
        task: Task,
        round: ToolRound,
        model: ModelTurn?,
        resumed: WaitingApproval?,
    ): SliceResult? {
        var resumedApproval = resumed
        // Recheck later calls as well before resuming any approved call in a model batch.
        val deniedLaterCall = if (resumed == null) null else {
            round.calls.subList(round.nextCall + 1, round.calls.size).firstOrNull { call ->
                call.tool.assess(call.args) == RiskAssessment.DENIED
            }
        }
        while (round.nextCall < round.calls.size) {
            ensureRunnable(task)
            val original = round.calls[round.nextCall]
            val call = round.fallback ?: original
            val risk = call.tool.assess(call.args)
            val skillRun = call.tool as? SkillRunTool
            val approvalDeadline = resumedApproval?.elapsedDeadline
            if (resumedApproval != null) {
                val approval = resumedApproval.approval
                if (risk == RiskAssessment.DENIED) recordToolDenial(task, call.call.id)
                if (risk != approval.risk || call.describe() != approval.call) {
                    return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
                }
                if (elapsedMillis() >= resumedApproval.elapsedDeadline) {
                    return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
                }
                if (deniedLaterCall != null) {
                    recordToolDenial(task, deniedLaterCall.call.id)
                    return SliceResult.Failed(FailureReason.TOOL_DENIED)
                }
                resumedApproval = null
            } else {
                check(round.fallback == null) { "Backup execution must resume from its own approval" }
                if (model == null && risk != RiskAssessment.EGRESS ||
                    risk == RiskAssessment.FINANCIAL && skillRun != null && !skillRun.hasActiveRevision(call.args)
                ) {
                    recordToolDenial(task, call.call.id)
                    return SliceResult.Failed(FailureReason.TOOL_DENIED)
                }
                when (risk) {
                    RiskAssessment.READ_ONLY, RiskAssessment.LOCAL_WRITE -> Unit
                    RiskAssessment.DENIED -> {
                        recordToolDenial(task, call.call.id)
                        return SliceResult.Failed(FailureReason.TOOL_DENIED)
                    }
                    RiskAssessment.DESTRUCTIVE, RiskAssessment.FINANCIAL, RiskAssessment.EGRESS, RiskAssessment.PERSISTENT ->
                        return SliceResult.Paused(call.describe(), risk, Continuation(model, round))
                }
            }
            ensureRunnable(task)
            val outcome = try {
                when {
                    model == null -> {
                        val deadline = checkNotNull(approvalDeadline)
                        (call.tool as SearchAttemptTool).executeApproved(call.args) {
                            if (elapsedMillis() >= deadline) throw SearchApprovalExpiredException()
                        }
                    }
                    skillRun != null -> skillRun.executeWithApproval(call.args, task.context, approvalDeadline)
                    else -> call.tool.execute(call.args, task.context)
                }
            } catch (_: SkillApprovalExpiredException) {
                return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
            } catch (e: Exception) {
                if (e is SearchApprovalExpiredException) return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
                if (e !is FallbackDestinationChangedException && e !is SkillApprovalChangedException) throw e
                recordToolDenial(task, call.call.id)
                return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
            }
            val failedSearch = if (outcome.succeeded == false) original.tool as? FallbackTool else null
            val result = TaskEvent.ToolResult(
                ids.next(), task.taskId, clock.nowMillis(), call.call.id, outcome,
                modelCallId = if (failedSearch == null && model != null) original.call.id else null,
            )
            val recorded = withContext(NonCancellable) {
                if (model != null && (skillRun == null || risk != RiskAssessment.FINANCIAL)) {
                    append(task, result)
                } else if (!tryAppendAudit(task, result)) {
                    // Retry the audit, not an action already dispatched.
                    parkActiveTask(task)
                    retryTerminalAudit(task, failedEvent(task, FailureReason.SERVER), result)
                    return@withContext false
                }
                true
            }
            if (!recorded) return SliceResult.Recorded
            if (failedSearch != null) {
                ensureRunnable(task)
                val backup = round.nextBackup(failedSearch, original, ids)
                    ?: return SliceResult.Failed(FailureReason.WEB_SEARCH_EXHAUSTED)
                return pauseForBackup(task, model, round, backup)
            }
            model?.prompt?.append(result)
            round.completeCall()
        }
        return null
    }

    private fun registryFor(task: Task, skills: List<SkillArtifact>): Map<String, ToolRegistry.Entry> {
        val snapshot = tools.snapshot(task.context, task.request)
        val base = if (SKILL_INSTALL !in snapshot && SKILL_RUN !in snapshot && SKILL_PAIR !in snapshot) snapshot
            else snapshot.filterKeys { it != SKILL_INSTALL && it != SKILL_RUN && it != SKILL_PAIR }
        val runtime = cliSkillRuntime ?: return base
        val catalog = skillCatalog ?: return base
        if (!runtime.available || task.request.origin != Origin.User) return base
        val cli = skills.filter { it.cli != null }
        if (cli.isEmpty()) return base
        val tool = SkillRunTool(cli, catalog, runtime, task.context, task.skillInput, elapsedMillis)
        return base + (tool.name to ToolRegistry.Entry(ToolDefinition(tool.name, tool.description, tool.inputSchema), tool))
    }

    private suspend fun runSkillSearch(task: Task, action: SkillAction.Search, waiting: WaitingApproval?): SliceResult {
        if (waiting != null && resolveWorkspace(task.request.conversationId) != task.workspace) {
            return SliceResult.Failed(FailureReason.TOOL_DENIED)
        }
        val round = waiting?.let { checkNotNull(it.continuation).round } ?: run {
            val tool = skillSearch?.invoke() ?: return SliceResult.Failed(FailureReason.WEB_SEARCH_EXHAUSTED)
            val args = JsonObject(mapOf("query" to JsonPrimitive(action.query)))
            val call = PreparedCall(tool, args, ToolCall(ids.next(), tool.name, args.toString()))
            ensureRunnable(task)
            appendOrConfirm(task, TaskEvent.ToolCallRequested(
                ids.next(), task.taskId, clock.nowMillis(), "", listOf(call.describe()), auditOnly = true,
            ))
            ToolRound(listOf(call))
        }
        return runToolRound(task, round, null, waiting) ?: SliceResult.Finished()
    }

    private suspend fun runSkillAction(
        task: Task,
        action: SkillAction.Proposal,
        waiting: WaitingApproval?,
    ): SliceResult {
        val description = when (action) {
            is SkillAction.Install -> installDescription(action.artifact)
            is SkillAction.Pair -> {
                val policy = action.pairing.policy
                val artifact = activePairingRevision(policy) ?: return SliceResult.Failed(FailureReason.TOOL_DENIED)
                skillApprovalDescription(
                    SKILL_PAIR, artifact, "skillAccountReads",
                    policy.destinations.entries.joinToString("\n") { (read, url) -> "${read.command}: GET $url" },
                )
            }
        }
        if (waiting == null) {
            val call = TaskEvent.RequestedToolCall(
                ToolCall(ids.next(), description.key, JsonObject(description.args).toString()),
                description,
            )
            appendOrConfirm(task, TaskEvent.ToolCallRequested(
                ids.next(), task.taskId, clock.nowMillis(), "", listOf(call), auditOnly = true,
            ))
            return SliceResult.Paused(call, RiskAssessment.PERSISTENT)
        }

        check(waiting.resolution?.decision == ApprovalResolution.APPROVED)
        if (resolveWorkspace(task.request.conversationId) != task.workspace) {
            return SliceResult.Failed(FailureReason.TOOL_DENIED)
        }
        if (description != waiting.approval.call.description) return SliceResult.Failed(FailureReason.APPROVAL_CHANGED)
        ensureRunnable(task)
        if (elapsedMillis() >= waiting.elapsedDeadline) return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
        val cli = (action as? SkillAction.Install)?.artifact?.cli
        val verified = if (cli == null) true else try {
            checkNotNull(cliSkillRuntime).verifyInstall(cli)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        ensureRunnable(task)
        if (elapsedMillis() >= waiting.elapsedDeadline) return SliceResult.Failed(FailureReason.APPROVAL_EXPIRED)
        // Once a change begins, finish its audit even if cancellation arrives during the commit.
        withContext(NonCancellable) {
            val outcome = when (action) {
                is SkillAction.Install -> try {
                    check(verified) { "Offline npm install failed" }
                    checkNotNull(skillCatalog).install(action.artifact)
                    cliSkillRuntime?.accounts?.revoke(action.artifact.id)
                    ToolOutcome("Skill installed.", succeeded = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ToolOutcome("Skill installation failed.", succeeded = false)
                }
                is SkillAction.Pair -> if (action.pairing.activate()) {
                    ToolOutcome("Skill account connected for read-only access.", succeeded = true)
                } else ToolOutcome("Skill account was not connected.", succeeded = false)
            }
            val result = TaskEvent.ToolResult(
                ids.next(), task.taskId, clock.nowMillis(), waiting.approval.call.call.id, outcome, modelCallId = null,
            )
            val terminal = when {
                outcome.succeeded == true -> TaskEvent.TaskFinished(ids.next(), task.taskId, clock.nowMillis())
                action is SkillAction.Install -> failedEvent(task, FailureReason.SKILL_INSTALL_FAILED)
                else -> failedEvent(task, FailureReason.APPROVAL_CHANGED)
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

    private fun skillApprovalDescription(
        key: String,
        artifact: SkillArtifact,
        scopeField: String,
        scopeText: String,
    ): UiText = UiText(key, buildMap {
        put("skill", JsonPrimitive(artifact.id))
        put("skillVersion", JsonPrimitive(artifact.version))
        put("skillSha256", JsonPrimitive(artifact.sha256))
        artifact.installSource?.let { put("source", JsonPrimitive(it)) }
        artifact.localDocumentName?.let { put("skillSourceDocument", JsonPrimitive(it)) }
        artifact.cli?.let {
            put("package", JsonPrimitive(it.packageName))
            put("skillArchiveSha256", JsonPrimitive(it.sha256))
            put("skillEntrypoint", JsonPrimitive(it.entrypoint))
        }
        put(scopeField, JsonPrimitive(scopeText))
    })

    private fun installDescription(artifact: SkillArtifact): UiText {
        val commands = JsonArray(artifact.approvedOfflineCommands.map { command ->
            JsonArray(command.map(::JsonPrimitive))
        })
        return skillApprovalDescription(SKILL_INSTALL, artifact, "skillOfflineCommands", commands.toString())
    }

    private suspend fun pauseForBackup(
        task: Task,
        model: ModelTurn?,
        round: ToolRound,
        call: PreparedCall,
    ): SliceResult {
        val described = call.describe()
        append(task, TaskEvent.ToolCallRequested(
            ids.next(), task.taskId, clock.nowMillis(), "", listOf(described),
            auditOnly = true,
        ))
        round.fallback = call
        return SliceResult.Paused(described, RiskAssessment.EGRESS, Continuation(model, round))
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
        val reply = try {
            readReply(
                task,
                prompt.copy(additionalResults = declinedResults, tools = emptyList(), requireCompleteText = true),
                DECLINE_INSTRUCTION,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return SliceResult.Failed(FailureReason.APPROVAL_DENIED)
        }
        if (reply.terminal == LlmChunk.Done && reply.text.isNotBlank()) {
            return SliceResult.Finished(reply.text, reply.providerSwitch)
        }
        val reason = when ((reply.terminal as? LlmChunk.Failed)?.error) {
            LlmError.RouteExhausted -> FailureReason.ROUTE_EXHAUSTED
            LlmError.BudgetExhausted -> FailureReason.BUDGET_EXHAUSTED
            LlmError.ContextLimitExceeded -> FailureReason.CONTEXT_LIMIT_EXCEEDED
            else -> FailureReason.APPROVAL_DENIED
        }
        return SliceResult.Failed(reason)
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
        is LlmError.ToolsUnsupported, is LlmError.Server -> FailureReason.SERVER
        is LlmError.MalformedToolCall -> FailureReason.MALFORMED_TOOL_CALL
        LlmError.RouteExhausted -> FailureReason.ROUTE_EXHAUSTED
        LlmError.BudgetExhausted -> FailureReason.BUDGET_EXHAUSTED
        LlmError.ContextLimitExceeded -> FailureReason.CONTEXT_LIMIT_EXCEEDED
    }

    private companion object {
        const val SKILL_INSTALL = "skill_install"
        const val SKILL_RUN = "skill_run"
        const val SKILL_PAIR = "skill_account_pair"
        const val APPROVAL_LIFETIME_MS = 12 * 60 * 60 * 1_000L
        const val PAIRING_APPROVAL_LIFETIME_MS = 15 * 60 * 1_000L
        const val APPROVAL_WRITE_RETRY_MS = 1_000L
        val REPAIR_INSTRUCTION = LlmMessage(
            Role.SYSTEM,
            "Your previous tool call reply was malformed. Reply with complete calls to the available tools " +
                "using valid JSON objects for every call's arguments, or answer in plain text.",
        )
        val DECLINE_INSTRUCTION = LlmMessage(
            Role.SYSTEM,
            "The user declined an action. Acknowledge that it was not executed and suggest a safe alternative " +
                "in plain text. Do not call tools or claim the declined or skipped actions were performed.",
        )
    }
}
