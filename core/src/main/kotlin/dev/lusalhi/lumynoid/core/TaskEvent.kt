package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

/** Where a task came from (AD-23). */
@Serializable
sealed interface Origin {
    @Serializable
    @SerialName("user")
    data object User : Origin

    /**
     * A run of the schedule [scheduleId]. [allowShell] is the schedule's shell permission as the runner read it when it admitted the
     * run (AD-34): only the runner sets it, and it counts only while the schedule still has the permission.
     */
    @Serializable
    @SerialName("scheduled")
    data class Scheduled(val scheduleId: String, val allowShell: Boolean = false) : Origin

    /** The user tapped Continue on the ended task [taskId], which had reached its call limit (AD-26). */
    @Serializable
    @SerialName("continue")
    data class Continue(val taskId: String) : Origin

    /**
     * Round [round] of the project goal [goalId] (AD-35). Only the runner starts one, and its text is the app's, so it is never
     * something the user typed (AD-9, AD-21).
     */
    @Serializable
    @SerialName("goal")
    data class Goal(val goalId: String, val round: Int) : Origin

    /**
     * The user sent the answer of the canvas [canvasId] (AD-36). Its text is the values as JSON: made by the canvas page and sent by the
     * user's tap, so it is data and nothing in it counts as typed by the user (AD-8, AD-9).
     */
    @Serializable
    @SerialName("canvas")
    data class Canvas(val canvasId: String) : Origin

    /**
     * The user sent the answer of the form [formId] (AD-37). Its text is the values as JSON, made by the app from the user's taps, so it
     * is data and nothing in it counts as typed by the user (AD-8, AD-9).
     */
    @Serializable
    @SerialName("form")
    data class Form(val formId: String) : Origin
}

/**
 * A file the user attached to a message, as the app saved it in the task's workspace (AD-33): [path] is relative to the
 * workspace root (`attachments/data.csv`), [mediaType] comes from the file name and [size] is in bytes. The content is never in
 * the log; the model reads it through the file tools.
 */
@Serializable
data class Attachment(
    val path: String,
    val mediaType: String,
    val size: Long,
    /** The copy of a picture that models get; null for a file without one (AD-33). */
    val image: AttachmentImage? = null,
) {
    /** The last path segment, which is the saved file's name. */
    val name: String get() = path.substringAfterLast('/')
}

/**
 * The stored copy of a picture that a model gets (AD-33): [blobId] names a blob of the conversation, [sha256] is the hash of its bytes,
 * [size] is in bytes and [width] by [height] in pixels. The bytes are never in the log.
 */
@Serializable
data class AttachmentImage(val blobId: String, val sha256: String, val size: Long, val width: Int, val height: Int)

/** Why a task ended in failure. Stored by name; the UI maps each to a plain-language string. */
@Serializable
enum class FailureReason {
    @SerialName("auth_failed") AUTH_FAILED,
    @SerialName("rate_limited") RATE_LIMITED,
    @SerialName("quota_exhausted") QUOTA_EXHAUSTED,
    @SerialName("network") NETWORK,
    @SerialName("server") SERVER,
    @SerialName("interrupted") INTERRUPTED,
    @SerialName("tool_denied") TOOL_DENIED,
    @SerialName("approval_denied") APPROVAL_DENIED,
    @SerialName("approval_expired") APPROVAL_EXPIRED,
    @SerialName("approval_changed") APPROVAL_CHANGED,
    @SerialName("malformed_tool_call") MALFORMED_TOOL_CALL,
    @SerialName("budget_exhausted") BUDGET_EXHAUSTED,
    @SerialName("route_exhausted") ROUTE_EXHAUSTED,
    @SerialName("context_limit_exceeded") CONTEXT_LIMIT_EXCEEDED,
    @SerialName("web_search_exhausted") WEB_SEARCH_EXHAUSTED,
    @SerialName("skill_install_failed") SKILL_INSTALL_FAILED,
    @SerialName("skill_catalog_unreadable") SKILL_CATALOG_UNREADABLE,
}

/** Why a call ran without a card of its own (AD-7). [SCHEDULE] is a schedule's shell permission (AD-34), [CONNECTOR] a connector's own setting (AD-38). */
@Serializable
enum class PermissionSource {
    @SerialName("conversation") CONVERSATION,
    @SerialName("project_rule") PROJECT_RULE,
    @SerialName("schedule") SCHEDULE,
    @SerialName("connector") CONNECTOR,
}

@Serializable
data class ToolApproval(
    val id: String,
    val call: TaskEvent.RequestedToolCall,
    val risk: RiskAssessment,
    val expiresAt: Long,
)

@Serializable
enum class ApprovalResolution {
    @SerialName("approved") APPROVED,
    @SerialName("denied") DENIED,
    @SerialName("expired") EXPIRED,
    @SerialName("cancelled") CANCELLED,
}

/**
 * The append-only record of everything a task did (AD-4). Only [TaskRunner] appends.
 * Persisted as versioned JSON; subtypes this build does not know decode to [Unknown].
 */
@Serializable
sealed class TaskEvent {
    abstract val id: String
    abstract val taskId: String
    abstract val at: Long

    /** The task of this event is over: it finished, failed or was cancelled. */
    val isEnd: Boolean
        get() = this is TaskFinished || this is TaskFailed || this is TaskCancelled

    val needsRecovery: Boolean
        get() = when (this) {
            is TaskQueued, is UserMessage, is AssistantMessage, is ToolCallRequested, is ToolResult,
            is ApprovalRequested, is ApprovalResolved, is ToolCallRejected, is ToolExecutionDenied, is LlmRetry,
            is ProviderSwitched, is LlmUsage, is BudgetReached, is ContextLimitAdjusted, is ContextCompacted,
            is ScheduleReported, is CanvasShown, is FormShown -> true
            is TaskFinished, is TaskFailed, is TaskCancelled, is Unknown -> false
        }

    @Serializable
    @SerialName("task_queued")
    data class TaskQueued(
        override val id: String,
        override val taskId: String,
        override val at: Long,
    ) : TaskEvent()

    @Serializable
    @SerialName("user_message")
    data class UserMessage(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val origin: Origin,
        val text: String,
        /** The device's time zone when the message was sent; null on older messages. */
        val zoneId: String? = null,
        /** The files the user attached, as the app saved them in the workspace (AD-33). Empty on older messages. */
        val attachments: List<Attachment> = emptyList(),
    ) : TaskEvent()

    @Serializable
    @SerialName("assistant_message")
    data class AssistantMessage(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val text: String,
        /** Stored with the reply so reopening chat cannot show a notice without its message. */
        val textOnlyFallback: Boolean = false,
        /** An image of the message this answers was not shown to the model; stored for the same reason (AD-33). */
        val imagesLeftOut: Boolean = false,
    ) : TaskEvent()

    @Serializable
    @SerialName("provider_switched")
    data class ProviderSwitched(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val primaryName: String,
        val backupName: String,
        val reason: ProviderSwitchReason,
    ) : TaskEvent()

    @Serializable
    data class RequestedToolCall(val call: ToolCall, val description: UiText)

    /** One assistant reply can request several calls; each result carries its own call ID. */
    @Serializable
    @SerialName("tool_call_requested")
    data class ToolCallRequested(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val assistantText: String,
        val calls: List<RequestedToolCall>,
        /** Older logs only: the first denied assessment stopped the whole batch. New denials are error results (AD-26). */
        val deniedCallIds: List<String> = emptyList(),
        /** An app-selected action, not an assistant tool-call message. */
        val auditOnly: Boolean = false,
    ) : TaskEvent()

    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val callId: String,
        val outcome: ToolOutcome,
        /** The original assistant call ID, or null for an audit-only outcome. */
        val modelCallId: String? = callId,
        /** The call ran without a card because the user allowed all commands in this chat (AD-29). Old name of [source]. */
        val viaConversationGrant: Boolean = false,
        /** The app's note for the model, shown after the content: this exact call was made again and again (AD-26). */
        val reminder: String? = null,
        /** Why the call ran without a card; null when it ran under its own card or needed none (AD-7). */
        val permissionSource: PermissionSource? = null,
        /**
         * The file that holds the whole of a large output, as commands and the file tools name it (`/workspace/...`). Null when the
         * output is small or the file could not be written (AD-31). The file is a copy for the model and may be gone.
         */
        val spillPath: String? = null,
    ) : TaskEvent() {
        /** [permissionSource], or for a result written before it existed, the chat permission. */
        val source: PermissionSource?
            get() = permissionSource ?: PermissionSource.CONVERSATION.takeIf { viaConversationGrant }
    }

    /**
     * The task used all [limit] of its AI calls and is asking for one last answer without tools (AD-26). Written at most once
     * per task, before that last request.
     */
    @Serializable
    @SerialName("budget_reached")
    data class BudgetReached(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val limit: Int,
    ) : TaskEvent()

    /**
     * A provider refused a request as too long, and the next request of the reply was fitted to [tokens] for this model (AD-30).
     * [saved] says whether the limit was stored for later tasks. [userLimit] is the limit the user set, when the provider's own
     * number was below it; the chat then tells the user. Never holds request content or the provider's error text.
     */
    @Serializable
    @SerialName("context_limit_adjusted")
    data class ContextLimitAdjusted(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val providerId: String,
        val modelId: String,
        val tokens: Int,
        val saved: Boolean,
        val userLimit: Int? = null,
    ) : TaskEvent()

    /**
     * The older part of the conversation was summarized, so later requests carry [summary] in its place (AD-31). Only the last one of a
     * chat counts: it covers the one before it, so [coveredTaskIds] holds every task that ended and is covered whole. A task covered in
     * part (the running one, or an ended one too big to go in one piece) is named by [partialTaskId] and the last event of the last
     * round the summary covers; its user message always stays. Coverage is never an event order, because a message that was still
     * queued can be recorded before a task that started earlier. The estimates are the whole context, in tokens, before and after.
     * Holds the summary text, so it is never written to a log line.
     */
    @Serializable
    @SerialName("context_compacted")
    data class ContextCompacted(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val summary: String,
        val coveredTaskIds: List<String>,
        val partialTaskId: String? = null,
        val partialLastEventId: String? = null,
        val estimateBefore: Int,
        val estimateAfter: Int,
    ) : TaskEvent()

    /**
     * The agent said what this scheduled run found (AD-34). The last one of a run counts, and only together with the rest of the log:
     * see [ScheduleRuns].
     */
    @Serializable
    @SerialName("schedule_reported")
    data class ScheduleReported(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val outcome: ScheduleOutcome,
        val summary: String,
    ) : TaskEvent()

    /**
     * The agent showed an interactive page (AD-36). The [id] of this event names the canvas, and the page is only ever loaded from here,
     * so it cannot change after it was shown. [expects] says what it may send back; empty for a page that only explains.
     */
    @Serializable
    @SerialName("canvas_shown")
    data class CanvasShown(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val title: String,
        val html: String,
        val expects: List<CanvasField> = emptyList(),
    ) : TaskEvent()

    /**
     * The agent asked a question in the chat itself (AD-37). The [id] of this event names the form, and the form is only ever drawn from
     * here, so it cannot change after it was shown. [components] and [dataModel] are A2UI JSON, as a later move to the library needs.
     */
    @Serializable
    @SerialName("form_shown")
    data class FormShown(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val title: String,
        val components: JsonArray,
        val dataModel: JsonObject = JsonObject(emptyMap()),
    ) : TaskEvent()

    /** A previously requested call was denied when its risk was checked again. Older logs only; new denials are results. */
    @Serializable
    @SerialName("tool_execution_denied")
    data class ToolExecutionDenied(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val callId: String,
    ) : TaskEvent()

    /** A malformed assistant reply was discarded. [callNumber] is its one-based LLM invocation number. */
    @Serializable
    @SerialName("tool_call_rejected")
    data class ToolCallRejected(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val callNumber: Int,
    ) : TaskEvent()

    /** A repair request is about to be sent as invocation [callNumber]. */
    @Serializable
    @SerialName("llm_retry")
    data class LlmRetry(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val callNumber: Int,
    ) : TaskEvent()

    /**
     * One provider request of the task, written whether it succeeded or not and before the task's terminal event. Counts the
     * provider did not report are null; [inputTokens] is the total and includes the cached tokens.
     */
    @Serializable
    @SerialName("llm_usage")
    data class LlmUsage(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        /** The one-based LLM invocation number of the task. */
        val callNumber: Int,
        val providerId: String? = null,
        val modelId: String? = null,
        val inputTokens: Int? = null,
        val outputTokens: Int? = null,
        val cacheReadTokens: Int? = null,
        val cacheWriteTokens: Int? = null,
    ) : TaskEvent()

    @Serializable
    @SerialName("approval_requested")
    data class ApprovalRequested(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val approval: ToolApproval,
        /** The card may offer "Allow all commands in this chat" (AD-29). Old events only; see [offered]. */
        val conversationGrantOffered: Boolean = false,
        /** Every choice the card may show (AD-7). Null in events written before the field existed. */
        val offeredDecisions: List<ApprovalDecision>? = null,
    ) : TaskEvent() {
        /** The choices the card may show: [offeredDecisions], or for an old event what its grant flag says. */
        val offered: List<ApprovalDecision>
            get() = offeredDecisions ?: buildList {
                add(ApprovalDecision.APPROVE)
                add(ApprovalDecision.DENY)
                if (conversationGrantOffered) add(ApprovalDecision.APPROVE_FOR_CONVERSATION)
            }
    }

    @Serializable
    @SerialName("approval_resolved")
    data class ApprovalResolved(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val approvalId: String,
        val callId: String,
        val decision: ApprovalResolution,
        /** The user also allowed all later shell commands in this chat (AD-29). */
        val conversationGrant: Boolean = false,
        /**
         * The rule the user chose on the card (AD-32): [ProjectRuleEffect.ALLOW] with an approval, [ProjectRuleEffect.BLOCK] with
         * [ApprovalResolution.DENIED]. A block refuses this call and the task goes on; a plain decline ends it.
         */
        val projectRule: ProjectRuleEffect? = null,
    ) : TaskEvent() {
        /** The user blocked the tool in the project on this card (AD-32). */
        val isBlock: Boolean get() = decision == ApprovalResolution.DENIED && projectRule == ProjectRuleEffect.BLOCK

        /** The user declined the call with a plain No: unlike a block, it ends the task. */
        val isDecline: Boolean get() = decision == ApprovalResolution.DENIED && !isBlock
    }

    @Serializable
    @SerialName("task_finished")
    data class TaskFinished(
        override val id: String,
        override val taskId: String,
        override val at: Long,
    ) : TaskEvent()

    @Serializable
    @SerialName("task_failed")
    data class TaskFailed(
        override val id: String,
        override val taskId: String,
        override val at: Long,
        val reason: FailureReason,
    ) : TaskEvent()

    @Serializable
    @SerialName("task_cancelled")
    data class TaskCancelled(
        override val id: String,
        override val taskId: String,
        override val at: Long,
    ) : TaskEvent()

    /** Any event type written by a different build; never crashes a reader. */
    @Serializable
    @SerialName("unknown")
    data class Unknown(
        override val id: String = "",
        override val taskId: String = "",
        override val at: Long = 0L,
    ) : TaskEvent()
}

object TaskEventJson {
    val json: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        serializersModule = SerializersModule {
            polymorphic(TaskEvent::class) {
                defaultDeserializer { TaskEvent.Unknown.serializer() }
            }
        }
    }

    fun encode(event: TaskEvent): String = json.encodeToString(TaskEvent.serializer(), event)

    fun decode(text: String): TaskEvent = json.decodeFromString(TaskEvent.serializer(), text)
}
