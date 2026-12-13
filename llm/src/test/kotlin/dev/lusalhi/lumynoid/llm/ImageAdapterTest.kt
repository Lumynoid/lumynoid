package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ImagePart
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.Reasoning
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolChoice
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How both wire formats carry the pictures of a message, and how they read a refusal of them (AD-11, AD-33). */
class ImageAdapterTest {
    private val bytes = byteArrayOf(1, 2, 3, 4, 5, -1, -2)
    private val encoded = Base64.getEncoder().encodeToString(bytes)
    private fun part(sha: String = "sha-1", data: ByteArray = bytes) = ImagePart("image/jpeg", 56, 28, sha, data)
    private val withImage = LlmRequest(
        listOf(LlmMessage(Role.SYSTEM, "base"), LlmMessage(Role.USER, "what is this", images = listOf(part("a"), part("b")))),
    )
    private val lookup = ToolDefinition("lookup", "Find", JsonObject(emptyMap()))

    private fun openAi(engine: MockEngine) = OpenAiCompatibleAdapter(HttpClient(engine))
    private fun anthropic(engine: MockEngine) = AnthropicAdapter(HttpClient(engine))
    private suspend fun OpenAiCompatibleAdapter.call(request: LlmRequest) = stream(TEST_URL, TEST_MODEL, SECRET, request).toList()
    private suspend fun AnthropicAdapter.call(request: LlmRequest) = stream("https://api.anthropic.com/v1", "claude-test", SECRET, request).toList()
    private suspend fun MockEngine.json(index: Int = 0) = requestJson(index)
    private fun reply(status: HttpStatusCode, body: String) = MockEngine { respond(body, status) }

    // --- OpenAI-compatible ---

    @Test
    fun aMessageWithImagesHasTextThenOneImageUrlPerPictureAsADataUrl() = runTest {
        val engine = MockEngine { respond(okStream) }
        openAi(engine).call(withImage)

        val messages = engine.json().getValue("messages").jsonArray
        assertEquals("base", messages[0].jsonObject.getValue("content").jsonPrimitive.content)
        val parts = messages[1].jsonObject.getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "image_url", "image_url"), parts.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("what is this", parts[0].getValue("text").jsonPrimitive.content)
        assertEquals("data:image/jpeg;base64,$encoded", parts[1].getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content)
    }

    @Test
    fun theStatusOfARefusalOfImagesIsReadFromItsWordsAndItsStatus() = runTest {
        suspend fun error(status: HttpStatusCode, body: String) = openAi(reply(status, body)).call(withImage).single()
        assertEquals(
            LlmChunk.Failed(LlmError.ImagesUnsupported),
            error(HttpStatusCode.NotFound, """{"error":{"message":"No endpoints found that support image input"}}"""),
        )
        assertEquals(
            LlmChunk.Failed(LlmError.ImagesUnsupported),
            error(HttpStatusCode.BadRequest, """{"error":{"message":"image_url is only supported by certain models."}}"""),
        )
        assertEquals(
            LlmChunk.Failed(LlmError.ImagesRejected(countOrSize = true)),
            error(HttpStatusCode.BadRequest, """{"error":{"message":"At most 1 image(s) may be provided in one request."}}"""),
        )
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(true)), error(HttpStatusCode.PayloadTooLarge, "too large"))
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), error(HttpStatusCode.BadRequest, """{"error":{"message":"Invalid request"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), error(HttpStatusCode.UnsupportedMediaType, "nope"))
        // A body over 8 KiB is not read, and the status is still the refusal.
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), error(HttpStatusCode.BadRequest, "x".repeat(20_000)))
    }

    @Test
    fun anOutageASignInAQuotaAndARateLimitKeepTheirOwnError() = runTest {
        suspend fun error(status: HttpStatusCode, body: String = "image") = openAi(reply(status, body)).call(withImage).single()
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.ServiceUnavailable, "Service Unavailable"))
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.BadGateway, "x".repeat(20_000)))
        assertEquals(LlmChunk.Failed(LlmError.AuthFailed), error(HttpStatusCode.Unauthorized))
        assertEquals(LlmChunk.Failed(LlmError.QuotaExhausted), error(HttpStatusCode.PaymentRequired))
        assertIs<LlmError.RateLimited>((error(HttpStatusCode.TooManyRequests) as LlmChunk.Failed).error)
        // An outage whose text names images is a refusal of them.
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), error(HttpStatusCode.InternalServerError, "failed to decode image"))
    }

    @Test
    fun aRequestWithoutImagesKeepsTodaysErrors() = runTest {
        val plain = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))
        suspend fun error(status: HttpStatusCode, body: String) = openAi(reply(status, body)).call(plain).single()
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.NotFound, """{"error":{"message":"No endpoints found that support image input"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.BadRequest, """{"error":{"message":"Invalid request"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.UnsupportedMediaType, "nope"))
    }

    @Test
    fun theOtherRefusalsKeepTheirHandlingEvenWithImages() = runTest {
        val overflow = """{"error":{"message":"This model's maximum context length is 8192 tokens. However, you requested 9000 tokens"}}"""
        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(8192)), openAi(reply(HttpStatusCode.BadRequest, overflow)).call(withImage).single())

        val choice = """{"error":{"message":"Unknown parameter: tool_choice"}}"""
        val forbidding = withImage.copy(tools = listOf(lookup), toolChoice = ToolChoice.NONE)
        assertEquals(LlmChunk.Failed(LlmError.ToolChoiceUnsupported), openAi(reply(HttpStatusCode.BadRequest, choice)).call(forbidding).single())

        val tools = """{"error":{"message":"No endpoints found that support tool use"}}"""
        val offering = withImage.copy(tools = listOf(lookup))
        assertEquals(LlmChunk.Failed(LlmError.ToolsUnsupported), openAi(reply(HttpStatusCode.NotFound, tools)).call(offering).single())
    }

    @Test
    fun anErrorFrameIsARefusalOfImagesUnlessItIsAServerFault() = runTest {
        suspend fun frame(json: String) = openAi(MockEngine { respond(sse("data: $json")) }).call(withImage).single()
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), frame("""{"error":{"message":"Provider returned error"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), frame("""{"error":{"code":400,"message":"bad"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.ImagesUnsupported), frame("""{"error":{"code":404,"message":"No endpoints found that support image input"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"code":502,"message":"upstream failed"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"code":429,"message":"slow down"}}"""))
        // Frames with a name and no number keep their own handling.
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"code":"server_error","message":"upstream failed"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"type":"service_unavailable","message":"later"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"code":"rate_limit_exceeded","message":"slow"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("""{"error":{"code":"insufficient_quota","message":"pay"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), frame("""{"error":{"code":"a_new_code","message":"bad"}}"""))
        // A bare finish reason of error names nothing: for a request with images it is an unknown refusal.
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), frame("""{"choices":[{"delta":{},"finish_reason":"error"}]}"""))
        // Without images the same frame is the server error it always was.
        val plain = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))
        assertEquals(
            LlmChunk.Failed(LlmError.Server),
            openAi(MockEngine { respond(sse("""data: {"error":{"message":"Provider returned error"}}""")) }).call(plain).single(),
        )
        assertEquals(
            LlmChunk.Failed(LlmError.Server),
            openAi(MockEngine { respond(sse("""data: {"choices":[{"delta":{},"finish_reason":"error"}]}""")) }).call(plain).single(),
        )
    }

    // --- Anthropic ---

    private fun events(vararg datas: String) = datas.joinToString("\n\n", postfix = "\n\n") { data ->
        "event: ${Regex("\"type\":\"([a-z_]+)\"").find(data)!!.groupValues[1]}\ndata: $data"
    }

    @Test
    fun anthropicPutsEachPictureBeforeTheTextAndTheCacheMarkerStaysOnTheText() = runTest {
        val engine = MockEngine { respond(anthropicStream) }
        anthropic(engine).call(withImage)

        val content = engine.json().getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf("image", "image", "text"), content.map { it.getValue("type").jsonPrimitive.content })
        val source = content[0].getValue("source").jsonObject
        assertEquals("base64", source.getValue("type").jsonPrimitive.content)
        assertEquals("image/jpeg", source.getValue("media_type").jsonPrimitive.content)
        assertEquals(encoded, source.getValue("data").jsonPrimitive.content)
        assertEquals(listOf(false, false, true), content.map { "cache_control" in it })
        assertEquals("what is this", content[2].getValue("text").jsonPrimitive.content)
    }

    @Test
    fun anthropicSendsPicturesAlsoWhenTheRequestHasNoToolsAndAMessageWithoutPicturesStaysText() = runTest {
        val engine = MockEngine { respond(anthropicStream) }
        anthropic(engine).call(
            LlmRequest(listOf(LlmMessage(Role.USER, "one"), LlmMessage(Role.ASSISTANT, "two"), LlmMessage(Role.USER, "three", images = listOf(part())))),
        )
        val turns = engine.json().getValue("messages").jsonArray.map { it.jsonObject.getValue("content") }
        assertEquals("one", turns[0].jsonPrimitive.content)
        assertEquals(listOf("image", "text"), turns[2].jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content })
    }

    @Test
    fun thinkingThatFollowedAPictureIsReplayedAndTheHashCoversTheHashOfThePictureNotItsBytes() = runTest {
        val thinking = events(
            """{"type":"message_start","message":{"id":"m","usage":{"input_tokens":20,"output_tokens":1}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG-1"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"v","name":"lookup","input":{}}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}""",
            """{"type":"message_stop"}""",
        )
        val replies = ArrayDeque(listOf(thinking, anthropicStream, anthropicStream))
        val engine = MockEngine { respond(replies.removeFirst()) }
        val adapter = anthropic(engine)
        val first = LlmRequest(listOf(LlmMessage(Role.USER, "look", images = listOf(part("same")))), listOf(lookup))
        val reasoning: Reasoning = adapter.call(first).filterIsInstance<LlmChunk.ReasoningRecord>().single().reasoning

        fun next(image: ImagePart) = LlmRequest(
            listOf(
                LlmMessage(Role.USER, "look", images = listOf(image)),
                LlmMessage(Role.ASSISTANT, "", listOf(ToolCall("c1", "lookup", "{}")), reasoning = reasoning),
                LlmMessage(Role.TOOL, "result", toolCallId = "c1"),
            ),
            listOf(lookup),
        )
        adapter.call(next(part("same")))
        fun blocks(index: Int) = engine.requestHistory[index].let { kotlinx.coroutines.runBlocking { it.body.toByteArray() }.decodeToString() }
            .let { wireJson.parseToJsonElement(it).jsonObject.getValue("messages").jsonArray[1].jsonObject.getValue("content").jsonArray }
        assertEquals("thinking", blocks(1).first().jsonObject.getValue("type").jsonPrimitive.content)

        // The hash is of the picture's hash: another picture is no longer what the thinking followed, whatever its bytes.
        adapter.call(next(part("other")))
        assertFalse(blocks(2).any { it.jsonObject.getValue("type").jsonPrimitive.content == "thinking" })
    }

    @Test
    fun anthropicReadsARefusalOfImagesAndKeepsItsOtherErrors() = runTest {
        suspend fun error(status: HttpStatusCode, body: String) = anthropic(reply(status, body)).call(withImage).single()
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), error(HttpStatusCode.BadRequest, """{"type":"error","error":{"type":"invalid_request_error","message":"Could not process image"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(true)), error(HttpStatusCode.PayloadTooLarge, """{"type":"error","error":{"type":"request_too_large","message":"Request exceeds the maximum allowed number of bytes."}}"""))
        assertEquals(LlmChunk.Failed(LlmError.Server), error(HttpStatusCode.ServiceUnavailable, """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""))

        suspend fun frame(type: String) = anthropic(MockEngine { respond(events("""{"type":"error","error":{"type":"$type","message":"m"}}""")) }).call(withImage).single()
        assertEquals(LlmChunk.Failed(LlmError.ImagesRejected(false)), frame("invalid_request_error"))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("overloaded_error"))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("api_error"))
        assertEquals(LlmChunk.Failed(LlmError.RateLimited(null)), frame("rate_limit_error"))
        assertEquals(LlmChunk.Failed(LlmError.Server), frame("timeout_error"))
    }

    // --- Catalogs ---

    @Test
    fun openRouterListsWhatAModelTakesIn() = runTest {
        val list = """{"data":[
            {"id":"a/vision","architecture":{"input_modalities":["text","image"]}},
            {"id":"b/text","architecture":{"input_modalities":["text"]}},
            {"id":"c/none","architecture":{"input_modalities":[]}},
            {"id":"d/missing"}]}"""
        val adapter = OpenAiCompatibleAdapter(HttpClient(MockEngine { respond(list) }))
        val result = adapter.models("https://openrouter.ai/api/v1", SECRET)
        assertEquals(
            listOf(true, false, null, null),
            assertIs<ModelListResult.Models>(result).entries.map { it.supportsImages },
        )
        // Another endpoint says nothing of images with the same field.
        assertEquals(
            listOf(null, null, null, null),
            assertIs<ModelListResult.Models>(adapter.models("https://example.test/v1", SECRET)).entries.map { it.supportsImages },
        )
    }

    @Test
    fun anthropicListsImageInputAsAnObjectOrABooleanAndOnlyAClearAnswerCounts() = runTest {
        val list = """{"data":[
            {"id":"yes","capabilities":{"image_input":{"supported":true}}},
            {"id":"no","capabilities":{"image_input":{"supported":false}}},
            {"id":"plain","capabilities":{"image_input":true}},
            {"id":"odd","capabilities":{"image_input":"maybe"}},
            {"id":"none","capabilities":{}},
            {"id":"bare"}]}"""
        val adapter = AnthropicAdapter(HttpClient(MockEngine { respond(list) }))
        val result = adapter.models("https://api.anthropic.com/v1", SECRET)
        assertEquals(
            listOf(true, false, true, null, null, null),
            assertIs<ModelListResult.Models>(result).entries.map { it.supportsImages },
        )
    }
}
