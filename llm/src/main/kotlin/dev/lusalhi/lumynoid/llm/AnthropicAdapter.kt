package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ImagePart
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.Reasoning
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.parseToolArguments
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Streams answers from the Anthropic Messages API (AD-11), written directly on Ktor with no vendor SDK.
 * Only an API key is used (C10); it travels only in the `x-api-key` header.
 */
class AnthropicAdapter(private val client: HttpClient) : WireAdapter {

    /** Endpoint and model pairs that refused replayed thinking once; they get none until the app restarts. */
    private val thinkingRefused: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun stream(
        baseUrl: String,
        model: String,
        apiKey: String,
        request: LlmRequest,
        onRateLimits: (suspend (List<RateLimitQuota>) -> Unit)?,
    ): Flow<LlmChunk> = flow {
        val route = Route(baseUrl.trimEnd('/'), model)
        var replay = request.tools.isNotEmpty() && route.key !in thinkingRefused
        while (true) {
            val prepared = try {
                prepare(route, request, replay)
            } catch (_: IllegalArgumentException) {
                emit(LlmChunk.Failed(LlmError.MalformedToolCall))
                return@flow
            }
            val resent = streamPost(
                client,
                joinUrl(baseUrl, "/messages"),
                prepared.body,
                offersTools = request.tools.isNotEmpty(),
                toolChoiceSent = request.forbidsCalls,
                imagesSent = request.carriesImages,
                auth = { authenticate(apiKey) },
                kind = ProviderKind.ANTHROPIC,
                onRateLimits = onRateLimits,
                // A refusal that names thinking or its signature is asked again without the replayed blocks, as the same attempt.
                resend = if (prepared.replayedThinking) { status, body ->
                    (status == 400 && body.rejectsThinking()).also { if (it) thinkingRefused += route.key }
                } else null,
            ) { readStream(it, request, prepared, captureThinking = route.key !in thinkingRefused) }
            if (!resent) return@flow
            replay = false
        }
    }

    private class Route(val endpoint: String, val model: String) {
        val key = "$endpoint $model"
    }

    /** [prefixHash] covers everything this request carries, so a reply's thinking can be tied to it for the next one. */
    private class Prepared(val body: String, val prefixHash: String, val replayedThinking: Boolean)

    private fun prepare(route: Route, request: LlmRequest, replay: Boolean): Prepared {
        val system = request.messages.filter { it.role == Role.SYSTEM && it.content.isNotBlank() }.map { it.content }
        val tools = request.tools.map { tool -> ToolDefinition(tool.name, tool.description, tool.inputSchema) }
        val textOnly = request.tools.isEmpty()
        var replayed = false
        val turns = request.messages.toTurns(textOnly, replay && !textOnly) { message, before ->
            replayBlocks(message) { prefixHash(route, system, tools, before) }?.also { replayed = true }
        }
        val body = MessagesRequest(
            model = route.model,
            maxTokens = request.maxOutputTokens ?: MAX_TOKENS,
            stream = true,
            // Anthropic takes system text beside the turns, one block per app message; the last one carries the cache marker.
            system = system.mapIndexed { index, text ->
                SystemBlock("text", text, if (index == system.lastIndex) CacheMarker.ephemeral else null)
            }.ifEmpty { null },
            messages = turns.withCacheMarker(),
            tools = tools.mapIndexed { index, tool -> if (index == tools.lastIndex) tool.marked() else tool },
            // The tool list and the system text keep their cache; only the messages after `tool_choice` change (AD-26).
            toolChoice = if (request.forbidsCalls) buildJsonObject { put("type", "none") } else null,
        )
        return Prepared(
            wireJson.encodeToString(MessagesRequest.serializer(), body),
            prefixHash(route, system, tools, turns),
            replayed,
        )
    }

    /** What the model saw before a reply: endpoint, model, system, tools and every turn, without cache markers. */
    private fun prefixHash(route: Route, system: List<String>, tools: List<ToolDefinition>, turns: List<Turn>): String {
        val canonical = buildJsonObject {
            put("endpoint", route.endpoint)
            put("model", route.model)
            put("system", JsonArray(system.map(::JsonPrimitive)))
            put("tools", wireJson.encodeToJsonElement(ListSerializer(ToolDefinition.serializer()), tools))
            // A picture counts by its hash, not its data, so a reply's thinking is tied to it without hashing megabytes (AD-33).
            put("messages", wireJson.encodeToJsonElement(ListSerializer(Turn.serializer()), turns.map { Turn(it.role, it.digest) }))
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toString().encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** The last block of the last turn caches everything before it; blank text and thinking blocks cannot carry the marker. */
    private fun List<Turn>.withCacheMarker(): List<Turn> {
        val last = lastOrNull() ?: return this
        val content = when (val content = last.content) {
            is JsonPrimitive -> if (content.isString && content.content.isNotBlank()) {
                JsonArray(listOf(textBlock(content.content, marked = true)))
            } else {
                content
            }
            is JsonArray -> {
                val tail = content.lastOrNull() as? JsonObject
                val type = tail?.type
                val blankText = type == "text" && (tail["text"] as? JsonPrimitive)?.content.isNullOrBlank()
                if (tail == null || blankText || type == "thinking" || type == "redacted_thinking") {
                    content
                } else {
                    JsonArray(content.dropLast(1) + JsonObject(tail + ("cache_control" to CacheMarker.json)))
                }
            }
            else -> content
        }
        return dropLast(1) + Turn(last.role, content)
    }

    private fun textBlock(text: String, marked: Boolean = false) = buildJsonObject {
        put("type", "text")
        put("text", text)
        if (marked) put("cache_control", CacheMarker.json)
    }

    private fun String.rejectsThinking(): Boolean =
        contains("thinking", ignoreCase = true) || contains("signature", ignoreCase = true)

    override suspend fun models(baseUrl: String, apiKey: String): ModelListResult =
        client.listModelCatalog(joinUrl(baseUrl, "/models?limit=$MODEL_LIST_LIMIT"), readAnthropicMetadata = true) { authenticate(apiKey) }

    /**
     * [replay] is asked for the stored thinking of each assistant message that requested tools; it gets that message and the turns
     * before it, and returns the blocks to send in its place when they are still valid.
     */
    private fun List<LlmMessage>.toTurns(
        textOnly: Boolean,
        mayReplay: Boolean,
        replay: (LlmMessage, List<Turn>) -> JsonArray?,
    ): List<Turn> = buildList {
        val results = mutableListOf<JsonObject>()
        for (message in this@toTurns) {
            if (message.role == Role.SYSTEM) continue
            if (message.role == Role.TOOL) {
                val id = message.toolCallId ?: continue
                results += buildJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", callId(id))
                    if (message.content.isNotEmpty()) put("content", message.content)
                }
                continue
            }
            if (results.isNotEmpty()) {
                add(Turn("user", JsonArray(results.toList()).toolResultsContent(textOnly)))
                results.clear()
            }
            add(
                if (message.role == Role.ASSISTANT) {
                    val replayed = if (mayReplay && message.reasoning != null) replay(message, this) else null
                    Turn("assistant", replayed ?: message.assistantContent(textOnly))
                } else if (message.images.isEmpty()) {
                    Turn("user", JsonPrimitive(message.content))
                } else {
                    message.userTurnWithImages()
                },
            )
        }
        if (results.isNotEmpty()) add(Turn("user", JsonArray(results).toolResultsContent(textOnly)))
    }

    /** The pictures come before the text, so the cache marker of the last block stays on text (AD-33). */
    private fun LlmMessage.userTurnWithImages(): Turn {
        val text = textBlock(content)
        return Turn(
            "user",
            JsonArray(images.map(::imageBlock) + text),
            JsonArray(images.map(::imageDigest) + text),
        )
    }

    private fun imageSource(image: ImagePart, field: String, value: String) = buildJsonObject {
        put("type", "image")
        put("source", buildJsonObject {
            put("type", "base64")
            put("media_type", image.mediaType)
            put(field, value)
        })
    }

    private fun imageBlock(image: ImagePart) = imageSource(image, "data", Base64.getEncoder().encodeToString(image.data))

    /** What stands for a picture in the hash of a request. */
    private fun imageDigest(image: ImagePart) = imageSource(image, "sha256", image.sha256)

    // Anthropic rejects native tool blocks with no tool definitions. Keep their correlated data as text.
    private fun JsonArray.toolResultsContent(textOnly: Boolean): JsonElement =
        if (textOnly) JsonPrimitive("Application tool outcomes (transcript data only): $this") else this

    private fun LlmMessage.assistantContent(textOnly: Boolean): JsonElement {
        if (toolCalls.isEmpty()) return JsonPrimitive(content)
        val blocks = JsonArray(buildList {
            if (content.isNotEmpty()) add(textBlock(content))
            for (call in toolCalls) add(toolUseBlock(call))
        })
        return if (textOnly) JsonPrimitive("Earlier assistant tool requests (transcript data only): $blocks") else blocks
    }

    private fun toolUseBlock(call: ToolCall): JsonObject {
        // `:core` already sends `{}` for arguments that do not parse; a wrong call is never allowed to break the next request.
        val input = parseToolArguments(call.argsJson) ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("type", "tool_use")
            put("id", callId(call.id))
            put("name", call.name)
            put("input", input)
        }
    }

    private fun callId(localId: String) = toolCallWireId("toolu_", localId)

    private fun HttpRequestBuilder.authenticate(apiKey: String) {
        header("x-api-key", apiKey)
        header("anthropic-version", API_VERSION)
    }

    private suspend fun FlowCollector<LlmChunk>.readStream(
        response: HttpResponse,
        request: LlmRequest,
        prepared: Prepared,
        captureThinking: Boolean,
    ) {
        // Whether any text or tool call has gone out: a window that fills up before that is an overflow, not a cut-off reply.
        var wroteOutput = false
        suspend fun output(chunk: LlmChunk) {
            wroteOutput = true
            emit(chunk)
        }
        var inputTokens: Int? = null
        var outputTokens: Int? = null
        var cacheReadTokens: Int? = null
        var cacheWriteTokens: Int? = null
        // A frame that changes the counts is reported at once, so a stream that breaks later has still told what it used.
        // The total input counts the cached parts, which Anthropic reports apart from `input_tokens`; it is unknown
        // while `input_tokens` is.
        var reported: LlmChunk.Usage? = null
        suspend fun noteUsage(usage: UsageDto?) {
            if (usage == null) return
            usage.inputTokens?.let { inputTokens = it }
            usage.outputTokens?.let { outputTokens = it }
            usage.cacheReadInputTokens?.let { cacheReadTokens = it }
            usage.cacheCreationInputTokens?.let { cacheWriteTokens = it }
            val total = inputTokens?.let { it + (cacheReadTokens ?: 0) + (cacheWriteTokens ?: 0) }
            if (total == null && outputTokens == null && cacheReadTokens == null && cacheWriteTokens == null) return
            val now = LlmChunk.Usage(total, outputTokens, cacheReadTokens, cacheWriteTokens)
            if (now != reported) {
                reported = now
                emit(now)
            }
        }
        var finished = false
        var stopReason: String? = null
        var malformed = false
        val toolBlocks = mutableMapOf<Int, ToolBlockProgress>()
        val recorded = TreeMap<Int, RecordedBlock>()
        var unrecordable = false
        response.readDataLines { payload ->
            val event = wireJson.decodeFromString(StreamEvent.serializer(), payload)
            val index = event.index
            when (event.type) {
                "message_start" -> noteUsage(event.message?.usage)
                "content_block_start" -> {
                    val block = event.contentBlock
                    when (block?.type) {
                        "tool_use" -> {
                            val input = block.input as? JsonObject
                            if (index == null || index < 0 || index in toolBlocks || block.name.isNullOrBlank() ||
                                (block.input != null && input == null)
                            ) {
                                malformed = true
                            } else {
                                toolBlocks[index] = ToolBlockProgress(input)
                                recorded[index] = RecordedBlock.Tool
                                output(LlmChunk.ToolCallDelta(index, nameFragment = block.name))
                            }
                        }
                        "thinking" -> if (index != null) {
                            recorded[index] = RecordedBlock.Thinking(
                                StringBuilder(block.thinking.orEmpty()), StringBuilder(block.signature.orEmpty()),
                            )
                        } else {
                            unrecordable = true
                        }
                        "redacted_thinking" -> if (index != null && block.data != null) {
                            recorded[index] = RecordedBlock.Redacted(block.data)
                        } else {
                            unrecordable = true
                        }
                        "text" -> if (index != null) {
                            recorded[index] = RecordedBlock.Text(StringBuilder(block.text.orEmpty()))
                            // Text that arrives in the start block is part of the answer like any delta.
                            block.text?.takeIf { it.isNotEmpty() }?.let { output(LlmChunk.TextDelta(it)) }
                        }
                    }
                }
                "content_block_delta" -> {
                    val delta = event.delta
                    val block = index?.let(toolBlocks::get)
                    if (delta?.type == "input_json_delta") {
                        val fragment = delta.partialJson.wireStringOrNull()
                        if (index == null || block == null || block.stopped || fragment == null ||
                            block.initialInput?.isNotEmpty() == true
                        ) {
                            malformed = true
                        } else {
                            block.appendArguments(fragment)
                            output(LlmChunk.ToolCallDelta(index, argumentsFragment = fragment))
                        }
                    } else if (block != null) {
                        malformed = true
                    } else {
                        val progress = index?.let(recorded::get)
                        delta?.thinking?.let { (progress as? RecordedBlock.Thinking)?.thinking?.append(it) }
                        delta?.signature?.let { (progress as? RecordedBlock.Thinking)?.signature?.append(it) }
                        delta?.text?.takeIf { it.isNotEmpty() }?.let { text ->
                            output(LlmChunk.TextDelta(text))
                            when {
                                progress is RecordedBlock.Text -> progress.text.append(text)
                                index != null && progress == null ->
                                    recorded[index] = RecordedBlock.Text(StringBuilder(text))
                                else -> unrecordable = true
                            }
                        }
                    }
                }
                "content_block_stop" -> {
                    val block = index?.let(toolBlocks::get)
                    if (index != null && block != null) {
                        if (block.stopped) {
                            malformed = true
                        } else if (block.argumentFragments == null && block.initialInput != null) {
                            output(LlmChunk.ToolCallDelta(index, argumentsFragment = block.initialInput.toString()))
                        }
                        block.stopped = true
                    }
                }
                "message_delta" -> {
                    noteUsage(event.usage)
                    stopReason = event.delta?.stopReason ?: stopReason
                }
                "message_stop" -> {
                    finished = true
                    return@readDataLines false
                }
                "error" -> {
                    val error = event.error
                    // The type is read with the message, whatever it is: a rate limit is excluded by the classifier itself.
                    val overflow = error?.let { ContextOverflowClassifier.classify(null, "${it.type.orEmpty()}: ${it.message.orEmpty()}") }
                    // An error that is not a server fault, for a request with images, may be their refusal (AD-33).
                    val imageRefusal = if (request.carriesImages && error != null) {
                        ImageRefusalClassifier.classify(ImageRefusalClassifier.statusOfErrorName(error.type), error.message)
                    } else {
                        null
                    }
                    emit(LlmChunk.Failed(
                        when {
                            overflow != null -> overflow
                            request.forbidsCalls && error?.type == "invalid_request_error" &&
                                error.message?.mentionsToolChoice() == true -> LlmError.ToolChoiceUnsupported
                            request.tools.isNotEmpty() && error?.type == "invalid_request_error" &&
                                error.message.isToolRejection() -> LlmError.ToolsUnsupported
                            imageRefusal != null -> imageRefusal
                            else -> anthropicError(error?.type)
                        },
                    ))
                    return
                }
            }
            true
        }
        // A stream that ends without message_stop was cut off: never record it as an answer.
        if (!finished) {
            emit(LlmChunk.Failed(LlmError.Network))
            return
        }
        // The window filled up before anything was written: nothing to keep, and no number to learn (AD-30).
        if (stopReason == "model_context_window_exceeded" && !wroteOutput) {
            emit(LlmChunk.Failed(LlmError.ContextOverflow(null)))
            return
        }
        val truncated = stopReason == "max_tokens" || stopReason == "model_context_window_exceeded"
        if (request.forbidsCalls) {
            // The last reply may not call tools (AD-26): any call it carries is dropped, so none is checked.
            emit(if (stopReason == "refusal") LlmChunk.Failed(LlmError.Server) else LlmChunk.Done(truncated))
            return
        }
        // Arguments that stop short or do not parse reach the runner as they are; it answers them with an error result (AD-26).
        if (malformed ||
            (stopReason == "tool_use" && toolBlocks.isEmpty()) ||
            toolBlocks.values.any { !it.stopped && !truncated }
        ) {
            emit(LlmChunk.Failed(LlmError.MalformedToolCall))
            return
        }
        if (request.requireCompleteText && truncated) {
            emit(LlmChunk.Failed(LlmError.Server))
            return
        }
        // Only a reply that asks for tools continues the loop, and only that reply's thinking has to come back with it.
        if (captureThinking && !unrecordable && toolBlocks.isNotEmpty()) {
            thinkingRecord(prepared.prefixHash, recorded.values)?.let {
                emit(LlmChunk.ReasoningRecord(Reasoning(it.encode())))
            }
        }
        emit(LlmChunk.Done(truncated))
    }

    /** Builds the blocks of an assistant reply from its stored thinking, or null when it no longer applies. */
    private fun replayBlocks(message: LlmMessage, prefixHash: () -> String): JsonArray? {
        val record = message.reasoning?.let { ThinkingRecord.decode(it.payload) } ?: return null
        val tools = record.blocks.count { it.type == "tool_use" }
        val text = record.blocks.filter { it.type == "text" }.joinToString("") { it.getValue("text").jsonPrimitive.content }
        // The reply must still be the one that was recorded, and must follow exactly what the model saw before it.
        if (tools != message.toolCalls.size || text != message.content || record.prefixHash != prefixHash()) return null
        val calls = message.toolCalls.iterator()
        return JsonArray(record.blocks.map { if (it.type == "tool_use") toolUseBlock(calls.next()) else it })
    }

    private val JsonObject.type: String? get() = (this["type"] as? JsonPrimitive)?.content

    /** One content block of a reply, in the order it streamed. */
    private sealed interface RecordedBlock {
        class Thinking(val thinking: StringBuilder, val signature: StringBuilder) : RecordedBlock
        class Redacted(val data: String) : RecordedBlock
        class Text(val text: StringBuilder) : RecordedBlock
        data object Tool : RecordedBlock
    }

    private fun RecordedBlock.toJson(): JsonObject = when (this) {
        is RecordedBlock.Thinking -> buildJsonObject {
            put("type", "thinking")
            put("thinking", thinking.toString())
            put("signature", signature.toString())
        }
        is RecordedBlock.Redacted -> buildJsonObject {
            put("type", "redacted_thinking")
            put("data", data)
        }
        is RecordedBlock.Text -> textBlock(text.toString())
        // Only the place of a call is kept; the message itself holds the call.
        RecordedBlock.Tool -> buildJsonObject { put("type", "tool_use") }
    }

    /** Null when the reply has no thinking, or a block of it could not be sent back (no signature). */
    private fun thinkingRecord(prefixHash: String, blocks: Collection<RecordedBlock>): ThinkingRecord? {
        if (blocks.none { it is RecordedBlock.Thinking || it is RecordedBlock.Redacted }) return null
        if (blocks.any { it is RecordedBlock.Thinking && it.signature.isEmpty() }) return null
        val kept = blocks.filter { it !is RecordedBlock.Text || it.text.isNotEmpty() }
        return ThinkingRecord(prefixHash, kept.map { it.toJson() })
    }

    /**
     * The content blocks of one tool reply in wire form, with the hash of what its request carried. It travels through `:core`
     * as opaque text and is never stored, shown or logged.
     */
    @Serializable
    private class ThinkingRecord(val prefixHash: String, val blocks: List<JsonObject>) {
        fun encode(): String = wireJson.encodeToString(serializer(), this)

        companion object {
            fun decode(payload: String): ThinkingRecord? = try {
                wireJson.decodeFromString(serializer(), payload)
            } catch (_: SerializationException) {
                null
            }
        }
    }

    private fun anthropicError(type: String?): LlmError = when (type) {
        "authentication_error", "permission_error" -> LlmError.AuthFailed
        "rate_limit_error" -> LlmError.RateLimited(null)
        "billing_error" -> LlmError.QuotaExhausted
        else -> LlmError.Server // overloaded_error, api_error and anything new
    }

    @Serializable
    private class MessagesRequest(
        val model: String,
        @SerialName("max_tokens") val maxTokens: Int,
        val stream: Boolean,
        val system: List<SystemBlock>? = null,
        val messages: List<Turn>,
        val tools: List<ToolDefinition> = emptyList(),
        @SerialName("tool_choice") val toolChoice: JsonObject? = null,
    )

    @Serializable
    private class SystemBlock(
        val type: String,
        val text: String,
        @SerialName("cache_control") val cacheControl: CacheMarker? = null,
    )

    // The type has no default, so it is always written: the wire format omits properties that equal their default.
    @Serializable
    private class CacheMarker(val type: String) {
        companion object {
            val ephemeral = CacheMarker("ephemeral")
            val json = buildJsonObject { put("type", "ephemeral") }
        }
    }

    /** [digest] is what the request's hash covers: [content], with each picture's hash in place of its data. */
    @Serializable
    private class Turn(val role: String, val content: JsonElement, @Transient val digest: JsonElement = content)

    @Serializable
    private class ToolDefinition(
        val name: String,
        val description: String,
        @SerialName("input_schema") val inputSchema: JsonObject,
        @SerialName("cache_control") val cacheControl: CacheMarker? = null,
    ) {
        fun marked() = ToolDefinition(name, description, inputSchema, CacheMarker.ephemeral)
    }

    @Serializable
    private class StreamEvent(
        val type: String,
        val message: StartedMessage? = null,
        val index: Int? = null,
        @SerialName("content_block") val contentBlock: ContentBlock? = null,
        val delta: Delta? = null,
        val usage: UsageDto? = null,
        val error: ErrorBody? = null,
    )

    @Serializable
    private class StartedMessage(val usage: UsageDto? = null)

    @Serializable
    private class ContentBlock(
        val type: String? = null,
        val name: String? = null,
        val input: JsonElement? = null,
        val text: String? = null,
        val thinking: String? = null,
        val signature: String? = null,
        val data: String? = null,
    )

    @Serializable
    private class Delta(
        val type: String? = null,
        val text: String? = null,
        val thinking: String? = null,
        val signature: String? = null,
        @SerialName("partial_json") val partialJson: JsonElement? = null,
        @SerialName("stop_reason") val stopReason: String? = null,
    )

    private class ToolBlockProgress(val initialInput: JsonObject?) {
        var argumentFragments: StringBuilder? = null
            private set
        var stopped = false

        fun appendArguments(fragment: String) {
            val fragments = argumentFragments ?: StringBuilder().also { argumentFragments = it }
            fragments.append(fragment)
        }
    }

    @Serializable
    private class UsageDto(
        @SerialName("input_tokens") val inputTokens: Int? = null,
        @SerialName("output_tokens") val outputTokens: Int? = null,
        @SerialName("cache_read_input_tokens") val cacheReadInputTokens: Int? = null,
        @SerialName("cache_creation_input_tokens") val cacheCreationInputTokens: Int? = null,
    )

    @Serializable
    private class ErrorBody(val type: String? = null, val message: String? = null)

    private companion object {
        const val API_VERSION = "2023-06-01"

        /** Messages requires `max_tokens`; this is what a request that names none gets. A reply that reaches it still ends in `message_stop`. */
        const val MAX_TOKENS = 8192
        const val MODEL_LIST_LIMIT = 1000
    }
}
