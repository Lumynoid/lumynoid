package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

data class LlmMessage(
    val role: Role,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
)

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
)

/** A conversation snapshot plus the current reply's input, not yet fitted to a provider. */
data class ContextRequest(
    private val assembler: ContextAssembler,
    internal val additionalResults: List<LlmMessage> = emptyList(),
    val tools: List<ToolDefinition> = emptyList(),
    val instruction: LlmMessage? = null,
    val requireCompleteText: Boolean = false,
    val maxAttempts: Int = Int.MAX_VALUE,
) {
    internal fun append(event: TaskEvent.ToolCallRequested) = assembler.appendToCurrent(event, event.toLlmMessage())
    internal fun append(event: TaskEvent.ToolResult) = assembler.appendToCurrent(event, event.toLlmMessage())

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
}

@Serializable
enum class ProviderSwitchReason {
    @SerialName("rate_limited") RATE_LIMITED,
    @SerialName("quota_exhausted") QUOTA_EXHAUSTED,
    @SerialName("auth_failed") AUTH_FAILED,
    @SerialName("tools_unsupported") TOOLS_UNSUPPORTED,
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
    data class Usage(val promptTokens: Int, val completionTokens: Int) : LlmChunk
    data object Done : LlmChunk

    /** Terminal: the stream failed. Collectors stop after this chunk. */
    data class Failed(val error: LlmError) : LlmChunk
}

/** The only door to a language model. UI and schedulers never call it (AD-2). */
fun interface LlmPort {
    fun stream(request: LlmRequest): Flow<LlmChunk>

    fun stream(request: ContextRequest): Flow<LlmChunk> =
        request.fit()?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
}
