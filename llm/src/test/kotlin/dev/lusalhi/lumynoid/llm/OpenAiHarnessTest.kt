package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.client.engine.okhttp.OkHttp
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val OPENROUTER = "https://openrouter.ai/api/v1"

private fun content(text: String) = """data: {"choices":[{"delta":{"content":"$text"}}]}"""
private fun usageFrame(json: String) = """data: {"choices":[],"usage":$json}"""
private val FINISH = """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}"""

class OpenAiHarnessTest {
    private val ok = HttpStatusCode.OK
    private val bad = HttpStatusCode.BadRequest

    private fun loop(vararg replies: Pair<HttpStatusCode, String>): MockEngine {
        val queue = ArrayDeque(replies.toList())
        return MockEngine { val (status, body) = queue.removeFirst(); respond(body, status) }
    }

    private suspend fun OpenAiCompatibleAdapter.call(
        base: String = TEST_URL,
        model: String = TEST_MODEL,
    ) = stream(base, model, SECRET, request).toList()

    private fun adapter(engine: MockEngine) = OpenAiCompatibleAdapter(HttpClient(engine))

    @Test
    fun theUsageOptionIsAskedForAndTheLastUsageFrameWins() = runTest {
        val engine = loop(
            ok to sse(
                content("hi"),
                usageFrame("""{"prompt_tokens":5,"completion_tokens":1}"""),
                usageFrame("""{"prompt_tokens":50,"completion_tokens":9}"""),
                "data: [DONE]",
            ),
        )
        val chunks = adapter(engine).call()

        assertEquals(
            listOf(LlmChunk.TextDelta("hi"), LlmChunk.Usage(5, 1), LlmChunk.Usage(50, 9), LlmChunk.Done()),
            chunks,
        )
        assertEquals(LlmChunk.Usage(50, 9), chunks.filterIsInstance<LlmChunk.Usage>().last())
        assertEquals(buildJsonObject { put("include_usage", true) }, engine.requestJson(0).getValue("stream_options").jsonObject)
    }

    @Test
    fun cachedCountsAreReadFromBothSpellings() = runTest {
        val openAi = loop(
            ok to sse(
                content("a"),
                usageFrame("""{"prompt_tokens":120,"completion_tokens":4,"prompt_tokens_details":{"cached_tokens":100}}"""),
                "data: [DONE]",
            ),
        )
        assertEquals(LlmChunk.Usage(120, 4, 100, null), adapter(openAi).call().filterIsInstance<LlmChunk.Usage>().single())

        val deepSeek = loop(
            ok to sse(
                content("a"),
                usageFrame("""{"prompt_tokens":200,"completion_tokens":6,"prompt_cache_hit_tokens":150,"prompt_cache_miss_tokens":50}"""),
                "data: [DONE]",
            ),
        )
        assertEquals(LlmChunk.Usage(200, 6, 150, null), adapter(deepSeek).call().filterIsInstance<LlmChunk.Usage>().single())

        val openRouter = loop(
            ok to sse(
                content("a"),
                usageFrame("""{"prompt_tokens":300,"completion_tokens":6,"prompt_tokens_details":{"cached_tokens":0,"cache_write_tokens":280}}"""),
                "data: [DONE]",
            ),
        )
        assertEquals(LlmChunk.Usage(300, 6, 0, 280), adapter(openRouter).call().filterIsInstance<LlmChunk.Usage>().single())
    }

    @Test
    fun aStreamWithoutUsageReportsNoneAndAFailureStillReportsWhatCame() = runTest {
        val silent = loop(ok to sse(content("a"), "data: [DONE]"))
        assertEquals(listOf(LlmChunk.TextDelta("a"), LlmChunk.Done()), adapter(silent).call())

        val failed = loop(
            ok to sse(
                usageFrame("""{"prompt_tokens":8,"completion_tokens":2}"""),
                """data: {"error":{"message":"upstream failed"}}""",
            ),
        )
        assertEquals(listOf(LlmChunk.Usage(8, 2), LlmChunk.Failed(LlmError.Server)), adapter(failed).call())
    }

    @Test
    fun aRefusalNamingTheUsageOptionIsAskedAgainOnceWithoutItAndRememberedPerEndpoint() = runTest {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.UnprocessableEntity)) {
            val refusal = """{"error":{"message":"Unknown parameter: 'stream_options'."}}"""
            val engine = loop(status to refusal, ok to sse(content("hi"), "data: [DONE]"), ok to sse(content("again"), "data: [DONE]"))
            val adapter = adapter(engine)

            val first = adapter.call()

            assertEquals(listOf(LlmChunk.TextDelta("hi"), LlmChunk.Done()), first, status.toString())
            assertEquals(2, engine.requestHistory.size)
            assertTrue("stream_options" in engine.requestJson(0))
            assertFalse("stream_options" in engine.requestJson(1))
            // The endpoint is not asked again until restart; another endpoint still gets the option.
            adapter.call()
            assertEquals(3, engine.requestHistory.size)
            assertFalse("stream_options" in engine.requestJson(2))
        }
        val engine = loop(bad to """{"error":{"message":"include_usage is not supported"}}""", ok to sse(content("x"), "data: [DONE]"), ok to sse(content("y"), "data: [DONE]"))
        val adapter = adapter(engine)
        adapter.call()
        adapter.call(base = "https://other.example/v1/")
        assertTrue("stream_options" in engine.requestJson(2))
    }

    @Test
    fun anotherRefusalIsNotResentAndNothingIsRemembered() = runTest {
        val engine = loop(bad to """{"error":{"message":"model not found"}}""", ok to sse(content("x"), "data: [DONE]"))
        val adapter = adapter(engine)

        val first = adapter.call()

        assertEquals(1, engine.requestHistory.size)
        assertTrue(first.single() is LlmChunk.Failed)
        adapter.call()
        assertTrue("stream_options" in engine.requestJson(1))
    }

    @Test
    fun aSecondRefusalIsFinal() = runTest {
        val refusal = """{"error":{"message":"stream_options is not allowed"}}"""
        val engine = loop(bad to refusal, bad to refusal)
        val chunks = adapter(engine).call()

        assertEquals(2, engine.requestHistory.size)
        assertTrue(chunks.last() is LlmChunk.Failed)
    }

    @Test
    fun openRouterAnthropicModelsGetATopLevelCacheMarkerAndNoOtherEndpointDoes() = runTest {
        val reply = ok to sse(content("x"), "data: [DONE]")
        val engine = loop(reply, reply, reply, reply)
        val adapter = adapter(engine)

        adapter.call(base = OPENROUTER, model = "anthropic/claude-sonnet")
        adapter.call(base = OPENROUTER, model = "openai/gpt")
        adapter.call(base = "https://api.example.com/v1", model = "anthropic/claude-sonnet")
        adapter.call(base = TEST_URL)

        assertEquals(buildJsonObject { put("type", "ephemeral") }, engine.requestJson(0).getValue("cache_control").jsonObject)
        for (index in 1..3) assertNull(engine.requestJson(index)["cache_control"], "request $index")
        assertEquals(JsonPrimitive("anthropic/claude-sonnet"), engine.requestJson(0)["model"])
    }

    @Test
    fun usageSeenBeforeAnInvalidFrameIsStillReported() = runTest {
        val body = sse(usageFrame("""{"prompt_tokens":8,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":5}}"""), "data: {not json")

        val chunks = adapter(loop(ok to body)).call()

        assertEquals(listOf(LlmChunk.Usage(8, 2, 5, null), LlmChunk.Failed(LlmError.Server)), chunks)
    }

    @Test
    fun usageSeenBeforeTheConnectionDropsIsStillReported() = runTest {
        val body = sse(content("a"), usageFrame("""{"prompt_tokens":8,"completion_tokens":2}"""))

        val chunks = withDroppedConnection(body) { url ->
            OpenAiCompatibleAdapter(HttpClient(OkHttp)).stream(url, TEST_MODEL, SECRET, request).toList()
        }

        assertEquals(listOf(LlmChunk.TextDelta("a"), LlmChunk.Usage(8, 2), LlmChunk.Failed(LlmError.Network)), chunks)
    }

    @Test
    fun aNotFoundNamingTheUsageOptionIsNotAResendAndNothingIsRemembered() = runTest {
        val engine = loop(
            HttpStatusCode.NotFound to """{"error":{"message":"model stream_options-test not found"}}""",
            ok to sse(content("x"), "data: [DONE]"),
        )
        val adapter = adapter(engine)

        val first = adapter.call()

        assertEquals(1, engine.requestHistory.size)
        assertTrue(first.last() is LlmChunk.Failed)
        adapter.call()
        assertTrue("stream_options" in engine.requestJson(1))
    }
}
