package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.Role
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Streams chat completions from any OpenAI Chat Completions-compatible endpoint (AD-11), written
 * directly on Ktor with no vendor SDK. The API key travels only in the `Authorization` header.
 */
class OpenAiCompatibleAdapter(private val client: HttpClient) : WireAdapter {
    /** Base URLs that refused `stream_options` once; they are not asked again until the app restarts. */
    private val withoutUsageOption: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun stream(
        baseUrl: String,
        model: String,
        apiKey: String,
        request: LlmRequest,
        onRateLimits: (suspend (List<RateLimitQuota>) -> Unit)?,
    ): Flow<LlmChunk> = flow {
        val endpoint = baseUrl.trimEnd('/')
        var sendUsageOption = endpoint !in withoutUsageOption
        while (true) {
            val resent = streamPost(
                client,
                joinUrl(baseUrl, "/chat/completions"),
                wireJson.encodeToString(ChatRequest.serializer(), chatRequest(baseUrl, model, request, sendUsageOption)),
                offersTools = request.tools.isNotEmpty(),
                toolChoiceSent = request.forbidsCalls,
                imagesSent = request.carriesImages,
                auth = { header(HttpHeaders.Authorization, "Bearer $apiKey") },
                kind = ProviderKind.OPENAI_COMPATIBLE,
                onRateLimits = onRateLimits,
                // An endpoint that names the option in its refusal is asked again without it, as the same attempt.
                resend = if (sendUsageOption) { status, body ->
                    ((status == 400 || status == 422) && body.rejectsUsageOption()).also { if (it) withoutUsageOption += endpoint }
                } else null,
            ) { readStream(it, request) }
            if (!resent) return@flow
            sendUsageOption = false
        }
    }

    private fun chatRequest(baseUrl: String, model: String, request: LlmRequest, includeUsage: Boolean): ChatRequest =
        ChatRequest(
            model = model,
            messages = request.messages.map { message ->
                ChatMessage(
                    role = message.role.wire(),
                    // A message without images keeps its plain text; only one with images has parts (AD-33).
                    content = if (message.images.isEmpty()) JsonPrimitive(message.content) else message.contentParts(),
                    toolCalls = message.toolCalls.map { call ->
                        FunctionCall(callId(call.id), "function", FunctionArguments(call.name, call.argsJson))
                    },
                    toolCallId = message.toolCallId?.let(::callId),
                )
            },
            stream = true,
            streamOptions = if (includeUsage) StreamOptions(includeUsage = true) else null,
            tools = request.tools.map { tool ->
                FunctionTool("function", FunctionDefinition(tool.name, tool.description, tool.inputSchema))
            },
            toolChoice = if (request.forbidsCalls) "none" else null,
            // OpenRouter caches an Anthropic model only on request (AD-11); every other endpoint caches by prefix alone.
            cacheControl = if (isOpenRouterEndpoint(baseUrl) && model.startsWith("anthropic/")) CacheControl("ephemeral") else null,
        )

    private fun LlmMessage.contentParts(): JsonElement = JsonArray(buildList {
        add(buildJsonObject {
            put("type", "text")
            put("text", content)
        })
        for (image in images) {
            add(buildJsonObject {
                put("type", "image_url")
                put("image_url", buildJsonObject { put("url", "data:${image.mediaType};base64," + Base64.getEncoder().encodeToString(image.data)) })
            })
        }
    })

    private fun String.rejectsUsageOption(): Boolean =
        contains("stream_options", ignoreCase = true) || contains("include_usage", ignoreCase = true)

    override suspend fun models(baseUrl: String, apiKey: String): ModelListResult =
        client.listModelCatalog(joinUrl(baseUrl, "/models"), readOpenRouterMetadata = isOpenRouterEndpoint(baseUrl)) {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
        }

    private suspend fun FlowCollector<LlmChunk>.readStream(response: HttpResponse, request: LlmRequest) {
        var doneMarker = false
        var finishReason: String? = null
        var malformed = false
        var usage: LlmChunk.Usage? = null
        val calls = mutableMapOf<Int, CallProgress>()
        response.readDataLines { payload ->
            if (payload == "[DONE]") {
                doneMarker = true
                return@readDataLines false
            }
            val chunk = wireJson.decodeFromString(StreamChunk.serializer(), payload)
            val choice = chunk.choices.firstOrNull()
            // A refusal for length that also mentions `tool_choice` is still a refusal for length.
            val overflow = chunk.error?.let { ContextOverflowClassifier.classify(null, it.toString()) }
            if (overflow == null && chunk.error != null && request.forbidsCalls && chunk.error.toString().mentionsToolChoice()) {
                emit(LlmChunk.Failed(LlmError.ToolChoiceUnsupported))
                return
            }
            val rejectsTools = chunk.error != null && request.tools.isNotEmpty() && chunk.error.hasToolRejectionMessage()
            // An error frame that is not a server fault, for a request with images, may be their refusal (AD-33).
            val rejectsImages = if (overflow == null && !rejectsTools && request.carriesImages &&
                (chunk.error != null || choice?.finishReason == "error")
            ) {
                // A bare `finish_reason: "error"` names nothing: for a request with images it is an unknown refusal.
                ImageRefusalClassifier.classify(ImageRefusalClassifier.statusOfFrame(chunk.error), chunk.error?.toString())
            } else {
                null
            }
            // A frame that reports usage is passed on at once, so a stream that breaks later has still told what it used; the
            // last one wins.
            chunk.usage?.toChunk()?.takeIf { it != usage }?.let {
                usage = it
                emit(it)
            }
            if (!rejectsTools && overflow == null && (chunk.error != null || choice?.finishReason == "error")) {
                emit(LlmChunk.Failed(rejectsImages ?: LlmError.Server))
                return
            }
            val delta = choice?.delta
            delta?.content?.takeIf { it.isNotEmpty() }?.let { emit(LlmChunk.TextDelta(it)) }
            for (call in delta?.toolCalls.orEmpty()) {
                val index = call.index
                if (finishReason != null || index == null || index < 0 ||
                    (call.type != null && call.type != "function")
                ) {
                    malformed = true
                    continue
                }
                val name = call.function?.name
                val rawArguments = call.function?.arguments
                val arguments = rawArguments.wireStringOrNull()
                if (rawArguments != null && rawArguments != JsonNull && arguments == null) {
                    malformed = true
                    continue
                }
                val progress = calls.getOrPut(index, ::CallProgress)
                if (!name.isNullOrBlank()) progress.hasName = true
                arguments?.let(progress.arguments::append)
                if (name != null || arguments != null) emit(LlmChunk.ToolCallDelta(index, name, arguments))
            }
            // A rejection can share a frame with partial output. Let the router see the delta before the failure.
            if (overflow != null) {
                emit(LlmChunk.Failed(overflow))
                return
            }
            if (rejectsTools) {
                emit(LlmChunk.Failed(LlmError.ToolsUnsupported))
                return
            }
            if (finishReason == null) finishReason = choice?.finishReason
            true
        }
        val error = when {
            !doneMarker && finishReason == null -> LlmError.Network
            // The last reply may not call tools (AD-26): whatever calls it carries are not checked, because they are dropped. Only
            // a filtered reply is a failure.
            request.forbidsCalls -> if (finishReason == "content_filter") LlmError.Server else null
            malformed || calls.keys.any { it !in 0 until calls.size } -> LlmError.MalformedToolCall
            calls.isEmpty() && (finishReason == "tool_calls" || finishReason == "function_call") ->
                LlmError.MalformedToolCall
            calls.isNotEmpty() && finishReason == "content_filter" -> LlmError.MalformedToolCall
            // A call without a name maps to no call at all. Arguments that do not parse are the runner's to answer (AD-26).
            calls.values.any { !it.hasName } -> LlmError.MalformedToolCall
            request.requireCompleteText && (finishReason == "length" || finishReason == "content_filter") -> LlmError.Server
            else -> null
        }
        emit(if (error == null) LlmChunk.Done(truncated = finishReason == "length") else LlmChunk.Failed(error))
    }

    private fun callId(localId: String) = toolCallWireId("call_", localId)

    private fun Role.wire(): String = when (this) {
        Role.SYSTEM -> "system"
        Role.USER -> "user"
        Role.ASSISTANT -> "assistant"
        Role.TOOL -> "tool"
    }

    @Serializable
    private class ChatRequest(
        val model: String,
        val messages: List<ChatMessage>,
        val stream: Boolean,
        @SerialName("stream_options") val streamOptions: StreamOptions? = null,
        val tools: List<FunctionTool> = emptyList(),
        @SerialName("cache_control") val cacheControl: CacheControl? = null,
        @SerialName("tool_choice") val toolChoice: String? = null,
    )

    @Serializable
    private class StreamOptions(@SerialName("include_usage") val includeUsage: Boolean)

    // The type has no default, so it is always written: the wire format omits properties that equal their default.
    @Serializable
    private class CacheControl(val type: String)

    @Serializable
    private class ChatMessage(
        val role: String,
        val content: JsonElement,
        @SerialName("tool_calls") val toolCalls: List<FunctionCall> = emptyList(),
        @SerialName("tool_call_id") val toolCallId: String? = null,
    )

    @Serializable
    private class FunctionTool(val type: String, val function: FunctionDefinition)

    @Serializable
    private class FunctionDefinition(val name: String, val description: String, val parameters: JsonObject)

    @Serializable
    private class FunctionCall(val id: String, val type: String, val function: FunctionArguments)

    @Serializable
    private class FunctionArguments(val name: String, val arguments: String)

    @Serializable
    private class StreamChunk(
        val choices: List<Choice> = emptyList(),
        val usage: UsageDto? = null,
        val error: JsonElement? = null,
    )

    @Serializable
    private class Choice(
        val delta: Delta? = null,
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    private class Delta(
        val content: String? = null,
        @SerialName("tool_calls") val toolCalls: List<CallDelta>? = null,
    )

    @Serializable
    private class CallDelta(
        val index: Int? = null,
        val type: String? = null,
        val function: FunctionDelta? = null,
    )

    @Serializable
    private class FunctionDelta(val name: String? = null, val arguments: JsonElement? = null)

    private class CallProgress {
        var hasName = false
        val arguments = StringBuilder()
    }

    @Serializable
    private class UsageDto(
        @SerialName("prompt_tokens") val promptTokens: Int? = null,
        @SerialName("completion_tokens") val completionTokens: Int? = null,
        @SerialName("prompt_tokens_details") val promptTokensDetails: PromptDetails? = null,
        /** DeepSeek's own name for the cached part of the prompt. */
        @SerialName("prompt_cache_hit_tokens") val promptCacheHitTokens: Int? = null,
    ) {
        /** Null when the frame reports no count at all. The prompt total already includes the cached tokens. */
        fun toChunk(): LlmChunk.Usage? {
            val cached = promptTokensDetails?.cachedTokens ?: promptCacheHitTokens
            val written = promptTokensDetails?.cacheWriteTokens
            if (promptTokens == null && completionTokens == null && cached == null && written == null) return null
            return LlmChunk.Usage(promptTokens, completionTokens, cached, written)
        }
    }

    @Serializable
    private class PromptDetails(
        @SerialName("cached_tokens") val cachedTokens: Int? = null,
        @SerialName("cache_write_tokens") val cacheWriteTokens: Int? = null,
    )
}
