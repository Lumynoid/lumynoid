package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

/**
 * A provider's own record of a reply's reasoning, handed back to the same provider unchanged within one task. [:core] never reads,
 * shows, stores or logs it; it lives in memory with the task's running context only (AD-11).
 */
class Reasoning(val payload: String) {
    override fun equals(other: Any?) = other is Reasoning && other.payload == payload
    override fun hashCode() = payload.hashCode()
    override fun toString() = "Reasoning(opaque)"
}

/**
 * A picture a model is shown (AD-33): the app's own small JPEG copy of what the user attached. [sha256] is the hash of [data] and tells
 * two pictures apart, so equality never reads the bytes. The bytes never reach a log, a text or an error: [toString] says nothing of them.
 */
class ImagePart(
    val mediaType: String,
    val width: Int,
    val height: Int,
    val sha256: String,
    val data: ByteArray,
) {
    override fun equals(other: Any?) = other is ImagePart && other.sha256 == sha256 && other.mediaType == mediaType
    override fun hashCode() = sha256.hashCode()
    override fun toString() = "ImagePart(${width}x$height)"
}

/**
 * How many of the pictures of a request a model gets: all that fit the limits, only the newest one, or none (AD-33), in
 * the order from the least to the most limited.
 */
enum class ImageMode {
    ALL, NEWEST, NONE;

    /** The more limited of the two. */
    fun limitedBy(other: ImageMode): ImageMode = maxOf(this, other)
}

/**
 * A picture the user attached to a message: its [path] in the workspace, and [part] when its copy could be read. Only `:core` sees it;
 * the assembler turns the slots of a message into [LlmMessage.images] and a line for the ones left out.
 */
class ImageSlot internal constructor(val path: String, val part: ImagePart?)

data class LlmMessage(
    val role: Role,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    /** Only an assistant message that requested tools in the running task carries it; null everywhere else. */
    val reasoning: Reasoning? = null,
    /** The pictures of a user message, in the order they were attached; filled by `:core` and never read from storage by an adapter (AD-33). */
    val images: List<ImagePart> = emptyList(),
    /** The pictures a message was attached with, before the request decides which of them it carries. */
    internal val slots: List<ImageSlot> = emptyList(),
    /** The end of [content] that stays last when a line is added before it (the sent-time line); set only while [slots] are. */
    internal val tail: String = "",
)

/** Whether the model may call the listed tools. Adapters send it only when the request lists tools (AD-11, AD-26). */
enum class ToolChoice {
    AUTO,

    /** The last reply of a task at its call limit: the tool list stays, so the cached prefix does, but no call may be made. */
    NONE,
}

data class LlmRequest(
    val messages: List<LlmMessage>,
    val tools: List<ToolDefinition> = emptyList(),
    /**
     * Adapters reject truncated replies when full text is required. For the reply after Decline,
     * the runner also suppresses live text and treats any tool-call delta as a failed reply.
     * Adapters that encode tool history as transcript text key on an empty [tools] list, not this flag.
     */
    val requireCompleteText: Boolean = false,
    /** Remaining provider requests for this reply, including the first attempt. */
    val maxAttempts: Int = Int.MAX_VALUE,
    val toolChoice: ToolChoice = ToolChoice.AUTO,
    /**
     * The most output the reply may have, in tokens, or null when the sender sets none. The router sets it from the model's catalog,
     * the window and the size of the request; an adapter that has to send a limit (the Anthropic one) falls back to a fixed one (AD-30).
     */
    val maxOutputTokens: Int? = null,
) {
    /**
     * What the context assembler estimates this request to hold, in tokens; 0 for a request it did not assemble (AD-30). It
     * describes how the request was built, so it is no part of what makes two requests equal and a copy does not carry it.
     */
    var estimatedTokens: Int = 0
        internal set

    /**
     * An image of the message the task answers is not in this request, so the model could not see it (AD-33). Like [estimatedTokens]
     * it describes how the request was built and is no part of what makes two requests equal.
     */
    var currentImagesLeftOut: Boolean = false
        internal set
}

/** One model of one provider. */
data class ModelRef(val providerId: String, val modelId: String)

/** A conversation snapshot plus the current reply's input, not yet fitted to a provider. */
data class ContextRequest(
    private val assembler: ContextAssembler,
    internal val additionalResults: List<LlmMessage> = emptyList(),
    val tools: List<ToolDefinition> = emptyList(),
    val instruction: LlmMessage? = null,
    val requireCompleteText: Boolean = false,
    val maxAttempts: Int = Int.MAX_VALUE,
    val toolChoice: ToolChoice = ToolChoice.AUTO,
    /**
     * A size a provider's refusal showed to be too big for one model, kept for the rest of the task (AD-30). It lowers the limit
     * of that model only and never applies to another.
     */
    val taskLimits: Map<ModelRef, Int> = emptyMap(),
    /**
     * What a provider's refusal showed about the images of one model, kept for the rest of the task (AD-33). It limits that model
     * only and is never saved.
     */
    val taskImages: Map<ModelRef, ImageMode> = emptyMap(),
    /**
     * False for a summary request (AD-31): it holds every turn it was made for, so what the summary covers is exactly what the
     * model was sent. A request that cannot is not assembled, and the router skips a candidate whose window is too small for it.
     */
    val mayDropTurns: Boolean = true,
    /** The most output tokens the reply may have, when the request wants fewer than the model allows: a summary asks for [ContextBudget.summaryTokens] (AD-31). */
    val maxOutputTokens: Int? = null,
    /** The model the conversation picked; null follows the app-wide default. The router falls back when it is gone. */
    val target: ModelRef? = null,
) {
    internal fun append(event: TaskEvent.ToolCallRequested, reasoning: Reasoning? = null) = assembler.appendRound(event, reasoning)
    /** Keeps an app instruction in place for the rest of the task, so the prefix of later requests only grows. */
    internal fun appendInstruction(message: LlmMessage) = assembler.appendNote(message)
    internal fun append(event: TaskEvent.ToolResult) = assembler.appendResult(event)

    /** What the whole context of this request is in tokens, nothing left out but what the project notes' share of [window] cuts (AD-31). */
    internal fun estimate(window: Int = Int.MAX_VALUE): Int = assembler.estimate(this, window)

    /** The size the context would have after [event]; the prompt itself is not changed. */
    internal fun estimateAfter(event: TaskEvent.ContextCompacted, window: Int = Int.MAX_VALUE): Int =
        assembler.estimateAfter(this, event, window)

    /** Where the wait for the next compaction starts: the size the chat's last compaction left the context at. */
    internal val estimateAfterLastCompaction: Int? get() = assembler.estimateAfterLastCompaction

    internal fun planCompaction(window: Int, instruction: LlmMessage): CompactionPlan? =
        assembler.planCompaction(this, window, instruction)

    /** Appended to the log first, then applied here, so a card that waits keeps this very request and sees the change (AD-31). */
    internal fun applyCompaction(event: TaskEvent.ContextCompacted) = assembler.apply(event)

    /**
     * Null when even the mandatory context does not fit. Convert to transcript before sizing if needed. Pictures are a separate input:
     * they never make this null, they are left out when they do not fit or when [images] allows fewer (AD-33).
     */
    fun fit(
        contextLimit: Int = ContextAssembler.DEFAULT_CONTEXT_LIMIT,
        images: ImageMode = ImageMode.ALL,
        transcript: ((LlmMessage) -> LlmMessage)? = null,
    ): LlmRequest? = assembler.assemble(this, contextLimit, transcript, images)
}

/** Errors normalised by the adapters (AD-11). They travel as [LlmChunk.Failed], never as exceptions. */
sealed interface LlmError {
    data class RateLimited(val retryAfterMillis: Long?) : LlmError
    data object QuotaExhausted : LlmError
    data object AuthFailed : LlmError
    data object ToolsUnsupported : LlmError
    data object MalformedToolCall : LlmError
    data object Network : LlmError
    data object Server : LlmError

    /**
     * No candidate could answer. [reason] says why the only one was given up; it is null when backups were tried too, as each may have
     * its own reason, or when nothing is configured.
     */
    data class RouteExhausted(val reason: ProviderSwitchReason? = null) : LlmError

    data object BudgetExhausted : LlmError
    data object ContextLimitExceeded : LlmError

    /**
     * The provider refused the request as too long. [limitTokens] is the provider's maximum, not the size of the request, and is
     * null when the refusal names none (AD-30).
     */
    data class ContextOverflow(val limitTokens: Int?) : LlmError

    /** The provider refused `tool_choice` before any output. The router answers it by sending the transcript form (AD-26). */
    data object ToolChoiceUnsupported : LlmError

    /**
     * The provider refused a request that carried images, in words from a known source: this model takes none (AD-33). The router
     * saves it and asks again without images.
     */
    data object ImagesUnsupported : LlmError

    /**
     * The provider refused a request that carried images, for a reason that does not say it takes none. [countOrSize] is a refusal of
     * how many or how big: the router asks again with the newest image only. Any other refusal is asked again without images and is not
     * saved (AD-33).
     */
    data class ImagesRejected(val countOrSize: Boolean) : LlmError
}

@Serializable
enum class ProviderSwitchReason {
    @SerialName("rate_limited") RATE_LIMITED,
    @SerialName("quota_exhausted") QUOTA_EXHAUSTED,
    @SerialName("auth_failed") AUTH_FAILED,
    @SerialName("tools_unsupported") TOOLS_UNSUPPORTED,

    /** The task did not fit the model's context limit, so the model was skipped (AD-30). */
    @SerialName("context_limit") CONTEXT_LIMIT,
}

data class ProviderSwitch(val primaryName: String, val backupName: String, val reason: ProviderSwitchReason)

sealed interface LlmChunk {
    /** Starts one provider request. Skipped candidates do not emit this chunk. */
    data class Routed(
        val providerId: String,
        val modelId: String,
        val providerSwitch: ProviderSwitch? = null,
        val textOnlyFallback: Boolean = false,
        /** An image of the message the task answers is not in this request (AD-33). */
        val imagesLeftOut: Boolean = false,
    ) : LlmChunk
    data class TextDelta(val text: String) : LlmChunk
    /** The index groups fragments within this assistant reply; it is not a durable call ID. */
    data class ToolCallDelta(
        val index: Int,
        val nameFragment: String? = null,
        val argumentsFragment: String? = null,
    ) : LlmChunk
    /**
     * Token counts of one provider request; each is null when the provider did not report it. [promptTokens] is the total input
     * and includes [cacheReadTokens] and [cacheWriteTokens]. A later chunk of the same request replaces an earlier one.
     */
    data class Usage(
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
        val cacheReadTokens: Int? = null,
        val cacheWriteTokens: Int? = null,
    ) : LlmChunk

    /**
     * A refusal showed that a model's context limit was too high, and the reply is about to be fitted to [tokens] for that model.
     * [saved] says whether the limit was stored for later tasks; [userLimit] is the limit the user set when the provider's number
     * was below it. The runner keeps [tokens] for the rest of the task and records the change (AD-30).
     */
    data class LimitLearned(
        val providerId: String,
        val modelId: String,
        val tokens: Int,
        val saved: Boolean,
        val userLimit: Int? = null,
    ) : LlmChunk

    /**
     * A refusal showed that a model gets at most [mode] of the images for the rest of the task, and the reply is about to be sent again
     * with that. Nothing of it is saved (AD-33).
     */
    data class ImagesLimited(val providerId: String, val modelId: String, val mode: ImageMode) : LlmChunk

    /** The reasoning of the reply being streamed, sent before [Done]; the runner only passes it on with the tool calls. */
    data class ReasoningRecord(val reasoning: Reasoning) : LlmChunk

    /** The reply ended. [truncated] means the output limit cut it off, which the runner tells the model (AD-11). */
    data class Done(val truncated: Boolean = false) : LlmChunk

    /** Terminal: the stream failed. Collectors stop after this chunk. */
    data class Failed(val error: LlmError) : LlmChunk
}

/** The model a chat's requests go to first, and the window `W` of it (AD-30); the model is null when the port does not know one. */
data class ActiveLimits(val model: ModelRef?, val window: Int)

/** The only door to a language model. UI and schedulers never call it (AD-2). */
fun interface LlmPort {
    fun stream(request: LlmRequest): Flow<LlmChunk>

    fun stream(request: ContextRequest): Flow<LlmChunk> =
        request.fit()?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))

    /**
     * The model that is active now and its window, which compaction sizes itself by, not a backup's (AD-30, AD-31). A port without
     * models says 400,000 and names none.
     */
    suspend fun limits(): ActiveLimits = ActiveLimits(null, ContextAssembler.DEFAULT_CONTEXT_LIMIT)

    /** The window for a request to [target], or the app-wide default when it is null or gone. */
    suspend fun limits(target: ModelRef?): ActiveLimits = limits()
}
