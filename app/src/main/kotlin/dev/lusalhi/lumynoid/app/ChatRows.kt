package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.connector.CONNECTOR_ARGUMENT_PREFIX
import dev.lusalhi.lumynoid.app.connector.CONNECTOR_TITLE_FIELD
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.CONNECTOR_CALL
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.GoalCreated
import dev.lusalhi.lumynoid.core.GoalReport
import dev.lusalhi.lumynoid.core.GoalRound
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PermissionSource
import dev.lusalhi.lumynoid.core.ProjectGoals
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.serialization.json.JsonObject
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider

internal sealed interface ChatRow {
    val key: String

    data class Event(
        val event: TaskEvent,
        /** For the answer of a canvas, the title of that canvas (AD-36). */
        val canvasTitle: String? = null,
        /** For the answer of a form, that form (AD-37): the labels the user saw. */
        val form: TaskEvent.FormShown? = null,
    ) : ChatRow {
        override val key get() = event.id
    }

    /** An interactive page the agent showed (AD-36); [answered] once the user sent its one answer. */
    data class Canvas(val event: TaskEvent.CanvasShown, val answered: Boolean = false) : ChatRow {
        override val key get() = event.id
    }

    /** A question the agent asked in the chat (AD-37); [answer] holds the values once the user sent the form's one answer. */
    data class Form(val event: TaskEvent.FormShown, val answer: JsonObject? = null) : ChatRow {
        override val key get() = event.id
        val answered get() = answer != null
    }

    /** The goal in the user's own words (AD-35), at the round that first worked on it and again where the user changed it. */
    data class Goal(val event: TaskEvent.UserMessage, val text: String) : ChatRow {
        override val key get() = event.id
    }

    /** The goal ended in this round: done, blocked by the agent, or out of rounds (AD-35). */
    data class GoalEnd(
        val goalId: String,
        val taskId: String,
        val status: GoalStatus,
        /** The agent's own words; null when it reported nothing. */
        val reason: String?,
        val workedMillis: Long,
        /** Input and output of all its rounds; null when no provider reported a count. */
        val tokens: Long?,
    ) : ChatRow {
        override val key get() = "goal_end:$taskId"
    }

    data class TextOnlyFallback(val assistantMessageId: String) : ChatRow {
        override val key get() = "$assistantMessageId:text_only_fallback"
    }

    /** The model could not see an image of the message this reply answers (AD-33). */
    data class ImagesLeftOut(val assistantMessageId: String) : ChatRow {
        override val key get() = "$assistantMessageId:images_left_out"
    }

    data class Activity(
        override val key: String,
        /** The task that requested the call; the chat uses it to tell a running call from one that never got a result. */
        val taskId: String,
        val call: TaskEvent.RequestedToolCall,
        val outcome: ToolOutcome? = null,
        val resultEventId: String? = null,
        /** A round of a goal made the call. Rounds update the project's notes again and again, so their diff waits behind a tap (AD-35). */
        val inGoalRound: Boolean = false,
    ) : ChatRow {
        fun artifactIdentities(conversationId: String) =
            publishedArtifacts(conversationId, resultEventId, outcome)
    }

    /** The task stopped at its call limit (AD-26); the chat says so where it happened. */
    data class LimitNotice(val event: TaskEvent.BudgetReached) : ChatRow {
        override val key get() = event.id
    }

    /** The user's own context limit was above what a provider accepts; only such a change shows in the chat (AD-30). */
    data class UserLimitNote(val event: TaskEvent.ContextLimitAdjusted) : ChatRow {
        override val key get() = event.id
    }

    /** The older part of the conversation was summarized here (AD-31); a tap on the marker opens the summary. */
    data class Summary(val event: TaskEvent.ContextCompacted) : ChatRow {
        override val key get() = event.id
    }

    /** What a finished task used, worded as in the action log. Only for a task with a token count, which not every provider reports. */
    data class Usage(val usage: ActionLogRow.Usage) : ChatRow {
        override val key get() = usage.key
    }

    /** The one Continue offer of the chat: after the last answer or failure of a task that stopped at its limit. */
    data class Continue(val taskId: String) : ChatRow {
        override val key get() = "continue:$taskId"
    }

    data class Approval(
        val event: TaskEvent.ApprovalRequested,
        val resolution: ApprovalResolution? = null,
        val closed: Boolean = false,
        /** The user answered with "Allow all commands in this chat" (AD-29). */
        val conversationGrant: Boolean = false,
        /** The user answered with "Always allow" or "Block" in this project (AD-32). */
        val projectRule: ProjectRuleEffect? = null,
    ) : ChatRow {
        override val key get() = event.id

        fun canDecide(elapsedDeadline: Long?, now: Long) =
            !closed && resolution == null && elapsedDeadline != null && now < elapsedDeadline
    }
}

/** Preserve request positions as results arrive. Neither Markdown nor tool output is parsed as UI. */
internal fun chatRows(events: List<TaskEvent>, goalActive: Boolean = false): List<ChatRow> = buildList {
    val callRows = mutableMapOf<Pair<String, String>, Int>()
    val approvalRows = mutableMapOf<String, Int>()
    val canvasRows = mutableMapOf<String, Int>()
    val formRows = mutableMapOf<String, Int>()
    val usage = mutableMapOf<String, UsageTotals>()
    val goals = GoalRows()
    for (event in events) {
        goals.read(event)
        when (event) {
            is TaskEvent.UserMessage -> {
                // The round's message is the app's text with the goal in it: only the goal shows, and only when it is new to the chat (AD-35).
                if (event.origin is Origin.Goal) {
                    goals.newText(event)?.let { add(ChatRow.Goal(event, it)) }
                    continue
                }
                val index = (event.origin as? Origin.Canvas)?.let { canvasRows[it.canvasId] }
                val canvas = index?.let { get(it) as ChatRow.Canvas }
                if (canvas != null) set(index, canvas.copy(answered = true))
                val formIndex = (event.origin as? Origin.Form)?.let { formRows[it.formId] }
                val form = formIndex?.let { get(it) as ChatRow.Form }
                if (form != null) set(formIndex, form.copy(answer = parseToolArguments(event.text) ?: JsonObject(emptyMap())))
                add(ChatRow.Event(event, canvas?.event?.title, form?.event))
            }
            is TaskEvent.ProviderSwitched -> add(ChatRow.Event(event))
            is TaskEvent.CanvasShown -> {
                canvasRows[event.id] = size
                add(ChatRow.Canvas(event))
            }
            is TaskEvent.FormShown -> {
                formRows[event.id] = size
                add(ChatRow.Form(event))
            }
            is TaskEvent.AssistantMessage -> {
                if (event.textOnlyFallback) add(ChatRow.TextOnlyFallback(event.id))
                if (event.imagesLeftOut) add(ChatRow.ImagesLeftOut(event.id))
                add(ChatRow.Event(event))
            }
            is TaskEvent.TaskFinished, is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> {
                approvalRows.remove(event.taskId)?.let { index ->
                    set(index, (get(index) as ChatRow.Approval).copy(closed = true))
                }
                if (event !is TaskEvent.TaskFinished) add(ChatRow.Event(event))
                goals.end(event)?.let(::add)
                usage.remove(event.taskId)?.row(event.taskId)?.takeIf { it.hasTokens }?.let { add(ChatRow.Usage(it)) }
            }
            // The tokens of a goal's rounds are counted together and show once, on the card that ends the goal.
            is TaskEvent.LlmUsage -> if (!goals.isRound(event.taskId)) usage.getOrPut(event.taskId, ::UsageTotals).add(event)
            is TaskEvent.ToolCallRequested -> {
                // Preflight-denied batches are audit-only: chat keeps its blocked error, not result-less cards.
                if (event.deniedCallIds.isNotEmpty() && event.assistantText.isEmpty()) continue
                if (!event.auditOnly && event.assistantText.isNotBlank()) add(ChatRow.Event(event))
                val inGoalRound = goals.isRound(event.taskId)
                for (call in event.calls) {
                    // The report becomes the card that ends the goal, once the round has ended.
                    if (inGoalRound && call.call.name == GOAL_UPDATE_CARD) continue
                    callRows[event.taskId to call.call.id] = size
                    add(ChatRow.Activity("${event.id}:${call.call.id}", event.taskId, call, inGoalRound = inGoalRound))
                }
            }
            is TaskEvent.ToolResult -> {
                val index = callRows.remove(event.taskId to event.callId) ?: continue
                set(index, (get(index) as ChatRow.Activity).copy(outcome = event.outcome, resultEventId = event.id))
            }
            is TaskEvent.BudgetReached -> add(ChatRow.LimitNotice(event))
            is TaskEvent.ContextLimitAdjusted -> if (event.userLimit != null) add(ChatRow.UserLimitNote(event))
            is TaskEvent.ContextCompacted -> add(ChatRow.Summary(event))
            is TaskEvent.ApprovalRequested -> {
                approvalRows[event.taskId] = size
                add(ChatRow.Approval(event))
            }
            is TaskEvent.ApprovalResolved -> {
                val index = approvalRows[event.taskId] ?: continue
                val row = get(index) as ChatRow.Approval
                if (row.event.approval.id != event.approvalId || row.event.approval.call.call.id != event.callId) continue
                approvalRows.remove(event.taskId)
                set(
                    index,
                    row.copy(resolution = event.decision, conversationGrant = event.conversationGrant, projectRule = event.projectRule),
                )
            }
            else -> Unit
        }
    }
    // The goal went on with another text, so what a round reported about the old one is over.
    removeAll { it is ChatRow.GoalEnd && goals.isOutdated(it) }
    // While the goal of the chat works, the next round starts by itself, so there is nothing to continue by hand (AD-35).
    if (!goalActive) continueOffer(events)?.let { add(ChatRow.Continue(it)) }
}

/** What the log says about the goals of one chat (AD-35), read event by event with [chatRows]. */
private class GoalRows {
    private class Tally {
        var text: String? = null
        val clock = GoalClock()
        var tokens: Long? = null

        /** The rounds in order, with the text each worked on. */
        val texts = linkedMapOf<String, String?>()
    }

    private val tallies = mutableMapOf<String, Tally>()
    private val rounds = mutableMapOf<String, Origin.Goal>()
    private val reports = mutableMapOf<String, GoalReport>()
    private val proposals = mutableMapOf<Pair<String, String>, String>()

    /** Tasks where a card was declined or expired: that pauses the goal, whatever the round reported. */
    private val refused = mutableSetOf<String>()

    fun isRound(taskId: String) = taskId in rounds

    /** The round after [end] worked on another text. A blocked goal that the user resumed as it was keeps its card. */
    fun isOutdated(end: ChatRow.GoalEnd): Boolean {
        val texts = tally(end.goalId).texts
        val next = texts.keys.dropWhile { it != end.taskId }.drop(1).firstOrNull() ?: return false
        return texts[next] != texts[end.taskId]
    }

    fun read(event: TaskEvent) {
        if (event is TaskEvent.UserMessage && event.origin is Origin.Goal) {
            val origin = event.origin as Origin.Goal
            rounds[event.taskId] = origin
            tally(origin.goalId).texts[event.taskId] = GoalRound.goalText(event.text)
        }
        val round = rounds[event.taskId]
        if (round == null) return readProposal(event)
        val tally = tally(round.goalId)
        tally.clock.read(event)
        when (event) {
            is TaskEvent.LlmUsage -> {
                val used = listOfNotNull(event.inputTokens, event.outputTokens)
                if (used.isNotEmpty()) tally.tokens = (tally.tokens ?: 0L) + used.sumOf { it.toLong() }
            }
            is TaskEvent.ApprovalResolved ->
                if (event.isDecline || event.decision == ApprovalResolution.EXPIRED) refused += event.taskId
            is TaskEvent.ToolResult -> {
                val report = event.outcome.effect as? GoalReport
                if (report != null && event.outcome.succeeded == true) reports[event.taskId] = report
            }
            else -> Unit
        }
    }

    /** The card of a goal the agent proposed already shows its text, so its first round adds no bubble. */
    private fun readProposal(event: TaskEvent) {
        if (event is TaskEvent.ToolCallRequested) {
            for (call in event.calls) {
                if (call.call.name != GOAL_PROPOSE_CARD) continue
                call.description.args["goal"]?.content?.let { proposals[event.taskId to call.call.id] = it }
            }
        } else if (event is TaskEvent.ToolResult) {
            val created = event.outcome.effect as? GoalCreated ?: return
            tally(created.goalId).text = proposals[event.taskId to event.callId]
        }
    }

    /** The goal's text in the message of a round, or null while the chat already shows it. */
    fun newText(message: TaskEvent.UserMessage): String? {
        val text = GoalRound.goalText(message.text) ?: return null
        val tally = tally(rounds.getValue(message.taskId).goalId)
        if (tally.text == text) return null
        tally.text = text
        return text
    }

    /** The card for a round after which the goal is over or needs the user, or null. */
    fun end(event: TaskEvent): ChatRow.GoalEnd? {
        val round = rounds[event.taskId] ?: return null
        val report = reports.remove(event.taskId)
        if (event !is TaskEvent.TaskFinished || event.taskId in refused) return null
        val status = report?.status ?: GoalStatus.LIMIT_REACHED.takeIf { round.round >= ProjectGoals.MAX_ROUNDS } ?: return null
        val tally = tally(round.goalId)
        return ChatRow.GoalEnd(round.goalId, event.taskId, status, report?.reason, tally.clock.finishedMillis, tally.tokens)
    }

    private fun tally(goalId: String) = tallies.getOrPut(goalId, ::Tally)
}

/** How long the rounds of one goal have worked, from the times in the log. */
internal class GoalClock {
    private class Round(val startedAt: Long, var lastAt: Long)

    private val running = mutableMapOf<String, Round>()
    var finishedMillis = 0L
        private set

    /** Takes in an event of a task of the goal. */
    fun read(event: TaskEvent) {
        val round = running.getOrPut(event.taskId) { Round(event.at, event.at) }
        // A round the app closed at its next start ended when it last wrote something, not when the app came back.
        val interrupted = event is TaskEvent.TaskFailed && event.reason == FailureReason.INTERRUPTED
        if (!interrupted) round.lastAt = event.at
        if (event.isEnd) {
            running.remove(event.taskId)
            finishedMillis += (round.lastAt - round.startedAt).coerceAtLeast(0L)
        }
    }

    /** The whole time at [now], the round that runs now included. */
    fun workedMillis(now: Long): Long =
        finishedMillis + (running.values.minOfOrNull { it.startedAt }?.let { (now - it).coerceAtLeast(0L) } ?: 0L)

    companion object {
        fun of(goalId: String, events: List<TaskEvent>) = GoalClock().apply {
            val tasks = mutableSetOf<String>()
            for (event in events) {
                if (((event as? TaskEvent.UserMessage)?.origin as? Origin.Goal)?.goalId == goalId) tasks += event.taskId
                if (event.taskId in tasks) read(event)
            }
        }
    }
}

/**
 * The task the chat may continue, or null. Only the last task of the chat qualifies: it stopped at its call limit and has
 * ended, and nothing came after it, so a task that is still running or a message sent since never gets an offer (AD-26).
 */
internal fun continueOffer(events: List<TaskEvent>): String? {
    val last = events.lastOrNull { it is TaskEvent.UserMessage }?.taskId ?: return null
    val ofTask = events.filter { it.taskId == last }
    return last.takeIf { ofTask.any { it.isEnd } && ofTask.any { it is TaskEvent.BudgetReached } }
}

/** Why a requested call never produced a result of its own. */
internal enum class CallDenial { PREFLIGHT, EXECUTION, BATCH_BLOCKED }

/** Factual outcome of one requested call, derived only from recorded events. */
internal enum class ActionStatus {
    SUCCEEDED, FAILED, UNCONFIRMED,
    DENIED_PREFLIGHT, DENIED_EXECUTION, NOT_RUN_BATCH,
    APPROVAL_DENIED, APPROVAL_EXPIRED, APPROVAL_CANCELLED, AWAITING_APPROVAL,
    INTERRUPTED, CANCELLED, NO_RESULT, PENDING,
}

internal sealed interface ActionLogRow {
    val key: String

    data class Action(
        override val key: String,
        val call: TaskEvent.RequestedToolCall,
        val outcome: ToolOutcome? = null,
        val resultEventId: String? = null,
        val denial: CallDenial? = null,
        val approvalId: String? = null,
        val approvalResolution: ApprovalResolution? = null,
        /** The rule the user chose on the card, so the log words the decision as the closed card does (AD-32). */
        val approvalProjectRule: ProjectRuleEffect? = null,
        /** Why the call ran without a card of its own: a chat permission (AD-29) or a project rule (AD-32); null for neither. */
        val source: PermissionSource? = null,
        val taskEnd: TaskEvent? = null,
        /** When the call was recorded (epoch milliseconds): its request, else the first record that names it. */
        val at: Long = 0,
    ) : ActionLogRow {
        /** A stored result speaks first; missing evidence never becomes success. */
        fun status(): ActionStatus = when {
            outcome != null -> when {
                outcome.succeeded == true -> ActionStatus.SUCCEEDED
                outcome.succeeded == false -> ActionStatus.FAILED
                // A recorded nonzero exit is a definitive failure even without a typed verdict.
                outcome.exitCode != null && outcome.exitCode != 0 -> ActionStatus.FAILED
                else -> ActionStatus.UNCONFIRMED
            }
            denial == CallDenial.PREFLIGHT -> ActionStatus.DENIED_PREFLIGHT
            denial == CallDenial.EXECUTION -> ActionStatus.DENIED_EXECUTION
            denial == CallDenial.BATCH_BLOCKED -> ActionStatus.NOT_RUN_BATCH
            approvalResolution == ApprovalResolution.DENIED -> ActionStatus.APPROVAL_DENIED
            approvalResolution == ApprovalResolution.EXPIRED -> ActionStatus.APPROVAL_EXPIRED
            approvalResolution == ApprovalResolution.CANCELLED -> ActionStatus.APPROVAL_CANCELLED
            taskEnd is TaskEvent.TaskCancelled -> ActionStatus.CANCELLED
            taskEnd is TaskEvent.TaskFailed ->
                if (taskEnd.reason == FailureReason.INTERRUPTED) ActionStatus.INTERRUPTED else ActionStatus.NO_RESULT
            taskEnd is TaskEvent.TaskFinished -> ActionStatus.NO_RESULT
            approvalId != null && approvalResolution == null -> ActionStatus.AWAITING_APPROVAL
            else -> ActionStatus.PENDING
        }

        /** Stable identities of published files: the stored result record plus conversation-relative paths. */
        fun artifactIdentities(conversationId: String) =
            publishedArtifacts(conversationId, resultEventId, outcome)
    }

    data class Notice(val event: TaskEvent, override val key: String) : ActionLogRow

    /** What one task's provider requests used, counted from its stored [TaskEvent.LlmUsage] records; shown before its end notice. */
    data class Usage(
        override val key: String,
        val calls: Int,
        /** Total input, cached tokens included; null when no request of the task reported it. */
        val inputTokens: Long? = null,
        val cachedTokens: Long? = null,
        val outputTokens: Long? = null,
    ) : ActionLogRow {
        /** The text has a token count; the cached part shows only beside the input. */
        val hasTokens: Boolean get() = inputTokens != null || outputTokens != null
    }
}

/**
 * The token totals of one task. Every request counts as a call; each part is the sum of the requests that reported it, and a part
 * no request reported stays null, so it is left out instead of shown as zero.
 */
private class UsageTotals {
    var calls = 0
    var input: Long? = null
    var cached: Long? = null
    var output: Long? = null

    fun add(event: TaskEvent.LlmUsage) {
        calls++
        event.inputTokens?.let { input = (input ?: 0L) + it }
        event.cacheReadTokens?.let { cached = (cached ?: 0L) + it }
        event.outputTokens?.let { output = (output ?: 0L) + it }
    }

    fun row(taskId: String) = ActionLogRow.Usage("usage-$taskId", calls, input, cached, output)
}

/** A published file in its originating workspace, identified by the persisted result that named it. */
internal data class ArtifactIdentity(val conversationId: String, val resultEventId: String, val path: String, val mediaType: String)

private fun publishedArtifacts(conversationId: String, resultId: String?, outcome: ToolOutcome?): List<ArtifactIdentity> {
    if (resultId == null) return emptyList()
    return outcome?.artifacts?.map { ArtifactIdentity(conversationId, resultId, it.path, it.mediaType) }.orEmpty()
}

internal fun ArtifactIdentity.publishedIndex(conversationId: String?, events: List<TaskEvent>): Int? {
    if (this.conversationId != conversationId) return null
    val result = events.firstOrNull { it is TaskEvent.ToolResult && it.id == resultEventId } as? TaskEvent.ToolResult
    return result?.outcome?.artifacts?.indexOfFirst { it.path == path && it.mediaType == mediaType }?.takeIf { it >= 0 }
}

// Before preview support, the coding writer recorded HTML artifacts as text/plain.
internal fun ArtifactIdentity.isHtml(): Boolean =
    mediaType == "text/html" ||
        (mediaType == "text/plain" && (path.endsWith(".html", ignoreCase = true) || path.endsWith(".htm", ignoreCase = true)))

/** The entry summary's target: the recorded result target, else the request's own subject. */
internal fun actionTarget(call: TaskEvent.RequestedToolCall, outcome: ToolOutcome?): String? {
    if (call.description.key == CONNECTOR_CALL) return connectorTarget(call.description)
    return outcome?.target
        ?: call.description.args["path"]?.content
        ?: call.description.args["input"]?.content
        ?: call.description.args["output"]?.content
        ?: call.description.args["package"]?.content
        ?: call.description.args["operation"]?.content
        ?: call.description.args["version"]?.content
        ?: call.description.args["source"]?.content
        ?: call.description.args[ScheduleToolProvider.UI_PROMPT]?.content
        ?: call.description.args[ScheduleToolProvider.UI_SCHEDULE_ID]?.content
        ?: call.description.args["destination"]?.content
}

/**
 * What a call of a connected service was about, in one line (AD-38): what it looked for or named, else what the tool does. An ID or an
 * address says little to a person, so those do not count.
 */
internal fun connectorTarget(description: UiText): String? {
    val named = CONNECTOR_TARGET_ARGUMENTS.firstNotNullOfOrNull { name ->
        description.args[CONNECTOR_ARGUMENT_PREFIX + name]?.takeIf { it.isString }?.content?.lineSequence()?.firstOrNull { it.isNotBlank() }
    }
    return named?.let { escapeInvisibleCharacters(it.trim()) } ?: description.args[CONNECTOR_TITLE_FIELD]?.content
}

private val CONNECTOR_TARGET_ARGUMENTS = listOf("query", "q", "search", "title", "name", "content", "text")

/**
 * The read-only action log: every requested call keeps its request position, joined to its result,
 * denial, approval decision and task terminal event by task/call in event order. Nothing is inferred
 * from absent evidence, and no row carries an action the user could take on history.
 */
internal fun actionLogRows(events: List<TaskEvent>): List<ActionLogRow> = buildList {
    val actions = mutableMapOf<Pair<String, String>, Int>()
    val taskActions = mutableMapOf<String, MutableList<Int>>()
    val usage = mutableMapOf<String, UsageTotals>()
    fun actionIndex(taskId: String, callId: String) = actions[taskId to callId]
    for (event in events) {
        when (event) {
            is TaskEvent.ToolCallRequested -> {
                for (call in event.calls) {
                    // Preflight denies the whole batch before any call runs; only the assessed call is the denied one.
                    val denial = when {
                        call.call.id in event.deniedCallIds -> CallDenial.PREFLIGHT
                        event.deniedCallIds.isNotEmpty() -> CallDenial.BATCH_BLOCKED
                        else -> null
                    }
                    actions[event.taskId to call.call.id] = size
                    taskActions.getOrPut(event.taskId) { mutableListOf() } += size
                    add(
                        ActionLogRow.Action(
                            key = "${event.id}:${call.call.id}",
                            call = call,
                            denial = denial,
                            at = event.at,
                        ),
                    )
                }
            }
            is TaskEvent.ToolResult -> {
                val index = actionIndex(event.taskId, event.callId)
                if (index != null) {
                    set(
                        index,
                        (get(index) as ActionLogRow.Action).copy(
                            outcome = event.outcome, resultEventId = event.id, source = event.source,
                        ),
                    )
                } else {
                    // The request record is missing; keep the real result evidence as an unknown call.
                    actions[event.taskId to event.callId] = size
                    taskActions.getOrPut(event.taskId) { mutableListOf() } += size
                    add(
                        ActionLogRow.Action(
                            key = "${event.id}:${event.callId}",
                            call = TaskEvent.RequestedToolCall(ToolCall(event.callId, "", "{}"), UiText("")),
                            outcome = event.outcome,
                            resultEventId = event.id,
                            source = event.source,
                            at = event.at,
                        ),
                    )
                }
            }
            is TaskEvent.ToolExecutionDenied -> {
                val index = actionIndex(event.taskId, event.callId) ?: continue
                val row = get(index) as ActionLogRow.Action
                if (row.outcome == null && row.denial == null) set(index, row.copy(denial = CallDenial.EXECUTION))
            }
            is TaskEvent.ApprovalRequested -> {
                val callId = event.approval.call.call.id
                val index = actionIndex(event.taskId, callId)
                if (index != null) {
                    set(index, (get(index) as ActionLogRow.Action).copy(approvalId = event.approval.id))
                } else {
                    // A record without its request still belongs in the log, at the position it was stored.
                    actions[event.taskId to callId] = size
                    taskActions.getOrPut(event.taskId) { mutableListOf() } += size
                    add(
                        ActionLogRow.Action(
                            key = "${event.id}:$callId",
                            call = event.approval.call,
                            approvalId = event.approval.id,
                            at = event.at,
                        ),
                    )
                }
            }
            is TaskEvent.ApprovalResolved -> {
                val index = actionIndex(event.taskId, event.callId) ?: continue
                val row = get(index) as ActionLogRow.Action
                if (row.approvalId != event.approvalId) continue
                set(index, row.copy(approvalResolution = event.decision, approvalProjectRule = event.projectRule))
            }
            is TaskEvent.LlmUsage -> usage.getOrPut(event.taskId, ::UsageTotals).add(event)
            is TaskEvent.TaskFinished, is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> {
                for (index in taskActions[event.taskId].orEmpty()) {
                    set(index, (get(index) as ActionLogRow.Action).copy(taskEnd = event))
                }
                // One line per task, just before its end notice.
                usage.remove(event.taskId)?.let { add(it.row(event.taskId)) }
                add(ActionLogRow.Notice(event, event.id))
            }
            is TaskEvent.ToolCallRejected, is TaskEvent.LlmRetry, is TaskEvent.BudgetReached,
            is TaskEvent.ContextLimitAdjusted, is TaskEvent.ContextCompacted -> add(ActionLogRow.Notice(event, event.id))
            is TaskEvent.Unknown -> add(ActionLogRow.Notice(event, "unknown-$size"))
            else -> Unit
        }
    }
}

/** The length of the whole output in UTF-16 units, also when [ToolOutcome.output] is only its excerpt (AD-31). */
internal val ToolOutcome.outputLength: Int get() = fullOutputChars ?: output.length

/** What the opened entry of the log shows as its output. */
internal sealed interface DetailOutput {
    /** The log's rows hold only the excerpt of a large output; the whole one is being read. */
    data object Loading : DetailOutput

    /** [missing]: the stored copy of a large output is gone or damaged, so [text] is its excerpt. */
    data class Loaded(val text: String, val missing: Boolean = false) : DetailOutput
}

/** What an entry can show before anything is read: the output itself, unless the row has only the excerpt. */
internal fun ToolOutcome?.detailOutput(): DetailOutput =
    if (this?.fullOutputChars != null) DetailOutput.Loading else DetailOutput.Loaded(this?.output.orEmpty())

/** Reads the whole output of the one opened entry with [loadEvent]; the excerpt stays when its stored copy is missing. */
internal suspend fun ActionLogRow.Action.loadDetailOutput(loadEvent: suspend (String) -> TaskEvent?): DetailOutput {
    if (outcome?.fullOutputChars == null) return outcome.detailOutput()
    val whole = resultEventId?.let { loadEvent(it) } as? TaskEvent.ToolResult
    if (whole == null || whole.outcome.fullOutputChars != null) return DetailOutput.Loaded(outcome.output, missing = true)
    return DetailOutput.Loaded(whole.outcome.output)
}

/**
 * Splits stored output into bounded pieces for lazy composition. Pieces concatenate back to the exact
 * input, never exceed [maxChars] UTF-16 units, and never cut a surrogate pair, so the final character
 * of even a very large result stays reachable. Only chunk offsets are stored up front; text is
 * allocated per chunk when it is actually read.
 */
internal fun outputChunks(text: String, maxChars: Int = OUTPUT_CHUNK_CHARS): List<String> {
    require(maxChars >= 2) { "A chunk must fit at least one surrogate pair" }
    if (text.isEmpty()) return emptyList()
    var count = 0
    var start = 0
    while (start < text.length) {
        start = chunkEnd(text, start, maxChars)
        count++
    }
    val ends = IntArray(count)
    start = 0
    for (index in 0 until count) {
        start = chunkEnd(text, start, maxChars)
        ends[index] = start
    }
    return ChunkedOutput(text, ends)
}

private fun chunkEnd(text: String, start: Int, maxChars: Int): Int {
    val end = start + minOf(maxChars, text.length - start)
    return if (end < text.length && text[end - 1].isHighSurrogate()) end - 1 else end
}

/** A lazy view over one stored output: memory scales with the chunk count, not the output size. */
private class ChunkedOutput(private val text: String, private val ends: IntArray) : AbstractList<String>() {
    override val size: Int get() = ends.size

    override fun get(index: Int): String {
        if (index < 0 || index >= ends.size) throw IndexOutOfBoundsException("index $index, size ${ends.size}")
        val start = if (index == 0) 0 else ends[index - 1]
        return text.substring(start, ends[index])
    }
}

internal const val OUTPUT_CHUNK_CHARS = 4_096

/**
 * The index of the form the user is being asked to fill in, or -1: the last one, not answered and with no later message of the user.
 * The chat keeps its place there, so a reply that is still being written does not move the fields.
 */
internal fun openFormIndex(rows: List<ChatRow>): Int {
    val index = rows.indexOfLast { it is ChatRow.Form || it is ChatRow.Event && it.event is TaskEvent.UserMessage }
    val form = rows.getOrNull(index) as? ChatRow.Form
    return if (form != null && !form.answered) index else -1
}
