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

data class LlmMessage(
    val role: Role,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    /** Only an assistant message that requested tools in the running task carries it; null everywhere else. */
    val reasoning: Reasoning? = null,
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
) {
    /**
     * What the context assembler estimates this request to hold, in tokens; 0 for a request it did not assemble (AD-30). It
     * describes how the request was built, so it is no part of what makes two requests equal and a copy does not carry it.
     */
    var estimatedTokens: Int = 0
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
) {
    internal fun append(event: TaskEvent.ToolCallRequested, reasoning: Reasoning? = null) =
        assembler.appendToCurrent(event.toLlmMessage().copy(reasoning = reasoning))
    /** Keeps an app instruction in place for the rest of the task, so the prefix of later requests only grows. */
    internal fun appendInstruction(message: LlmMessage) = assembler.appendToCurrent(message)
    internal fun append(event: TaskEvent.ToolResult) = assembler.appendToCurrent(event.toLlmMessage())

    /** Null when even the mandatory context does not fit. Convert to transcript before sizing if needed. */
    fun fit(
        contextLimit: Int = ContextAssembler.DEFAULT_CONTEXT_LIMIT,
        transcript: ((LlmMessage) -> LlmMessage)? = null,
    ): LlmRequest? = assembler.assemble(this, contextLimit, transcript)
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
    data object RouteExhausted : LlmError
    data object BudgetExhausted : LlmError
    data object ContextLimitExceeded : LlmError

    /**
     * The provider refused the request as too long. [limitTokens] is the provider's maximum, not the size of the request, and is
     * null when the refusal names none (AD-30).
     */
    data class ContextOverflow(val limitTokens: Int?) : LlmError

    /** The provider refused `tool_choice` before any output. The router answers it by sending the transcript form (AD-26). */
    data object ToolChoiceUnsupported : LlmError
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

    /** The reasoning of the reply being streamed, sent before [Done]; the runner only passes it on with the tool calls. */
    data class ReasoningRecord(val reasoning: Reasoning) : LlmChunk

    /** The reply ended. [truncated] means the output limit cut it off, which the runner tells the model (AD-11). */
    data class Done(val truncated: Boolean = false) : LlmChunk

    /** Terminal: the stream failed. Collectors stop after this chunk. */
    data class Failed(val error: LlmError) : LlmChunk
}

/** The only door to a language model. UI and schedulers never call it (AD-2). */
fun interface LlmPort {
    fun stream(request: LlmRequest): Flow<LlmChunk>

    fun stream(request: ContextRequest): Flow<LlmChunk> =
        request.fit()?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
}
