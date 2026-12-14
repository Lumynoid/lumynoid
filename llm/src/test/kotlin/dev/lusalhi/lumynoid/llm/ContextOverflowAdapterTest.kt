package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What both wire adapters make of a provider refusing a request as too long (AD-11, AD-30). */
class ContextOverflowAdapterTest {
    private val tooLong = """{"error":{"message":"This model's maximum context length is 8192 tokens. However, you requested 9000 tokens"}}"""
    private val withTools = LlmRequest(
        listOf(LlmMessage(Role.USER, "hi")), listOf(ToolDefinition("lookup", "Look up", JsonObject(emptyMap()))),
    )

    private suspend fun openAi(engine: MockEngine, request: LlmRequest = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))) =
        adaptersFor(engine).forKind(ProviderKind.OPENAI_COMPATIBLE).stream(TEST_URL, TEST_MODEL, SECRET, request).toList()

    private suspend fun anthropic(engine: MockEngine, request: LlmRequest = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))) =
        adaptersFor(engine).forKind(ProviderKind.ANTHROPIC).stream(TEST_URL, TEST_MODEL, SECRET, request).toList()

    @Test
    fun theBodyOfA400A413AndA422IsReadEvenWithoutToolsOrToolChoice() = runTest {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.PayloadTooLarge, HttpStatusCode.UnprocessableEntity)) {
            assertEquals(
                listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(8192))),
                openAi(MockEngine { respond(tooLong, status) }),
                "openai $status",
            )
            assertEquals(
                listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(8192))),
                anthropic(MockEngine { respond(tooLong, status) }),
                "anthropic $status",
            )
        }
    }

    @Test
    fun theSameBodyIsRecognisedWithToolsToo() = runTest {
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(8192))),
            openAi(MockEngine { respond(tooLong, HttpStatusCode.BadRequest) }, withTools),
        )
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(8192))),
            anthropic(MockEngine { respond(tooLong, HttpStatusCode.BadRequest) }, withTools),
        )
    }

    @Test
    fun aRateLimitOrAnotherRefusalThatMentionsTokensIsNotAnOverflow() = runTest {
        val perMinute = """{"error":{"message":"Request too large on tokens per minute (TPM): Limit 6000, Requested 9000"}}"""
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)),
            openAi(MockEngine { respond(perMinute, HttpStatusCode.PayloadTooLarge) }),
        )
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.RateLimited(null))),
            openAi(MockEngine { respond(tooLong, HttpStatusCode.TooManyRequests) }),
        )
        val tooManyCompletionTokens =
            """{"error":{"message":"max_tokens is too large: 32000. This model supports at most 16384 completion tokens"}}"""
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)),
            openAi(MockEngine { respond(tooManyCompletionTokens, HttpStatusCode.BadRequest) }),
        )
    }

    @Test
    fun anErrorFrameInAnOpenAiCompatibleStreamIsRecognisedLikeABody() = runTest {
        val frame = """data: {"error":{"message":"prompt is too long: 213462 tokens > 200000 maximum"}}"""
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(200000))),
            openAi(MockEngine { respond(sse(frame)) }),
        )
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(200000))),
            openAi(MockEngine { respond(sse(frame)) }, withTools),
        )
    }

    @Test
    fun anErrorFrameInAnAnthropicStreamIsRecognisedLikeABody() = runTest {
        val frame = "event: error\n" +
            """data: {"type":"error","error":{"type":"invalid_request_error","message":"prompt is too long: 213462 tokens > 200000 maximum"}}""" +
            "\n\n"
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(200000))), anthropic(MockEngine { respond(frame) }))
        val overloaded = "event: error\n" + """data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""" + "\n\n"
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)), anthropic(MockEngine { respond(overloaded) }))
    }

    private fun windowFull(text: String?) = buildString {
        append("event: message_start\n" + """data: {"type":"message_start","message":{"usage":{"input_tokens":3}}}""" + "\n\n")
        if (text != null) {
            append("event: content_block_start\n" + """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""" + "\n\n")
            append("event: content_block_delta\n" + """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""" + "\n\n")
        }
        append("event: message_delta\n" + """data: {"type":"message_delta","delta":{"stop_reason":"model_context_window_exceeded"},"usage":{"output_tokens":1}}""" + "\n\n")
        append("event: message_stop\n" + """data: {"type":"message_stop"}""" + "\n\n")
    }

    @Test
    fun aFullClaudeWindowBeforeAnyOutputIsAnOverflowWithoutANumber() = runTest {
        val chunks = anthropic(MockEngine { respond(windowFull(null)) })

        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(null)), chunks.last())
        assertEquals(emptyList(), chunks.filter { it is LlmChunk.TextDelta || it is LlmChunk.ToolCallDelta })
    }

    @Test
    fun aClaudeReplyCutOffByAFullWindowKeepsItsText() = runTest {
        val chunks = anthropic(MockEngine { respond(windowFull("half an answer")) })

        assertEquals(listOf(LlmChunk.TextDelta("half an answer")), chunks.filterIsInstance<LlmChunk.TextDelta>())
        assertEquals(LlmChunk.Done(truncated = true), chunks.last())
    }

    @Test
    fun theModelListGivesTheLimitOfEveryEndpointAndToolSupportOnlyOnOpenRouter() = runTest {
        suspend fun list(kind: ProviderKind, url: String, body: String): List<dev.lusalhi.lumynoid.core.CatalogModel> {
            val result = adaptersFor(MockEngine { respond(body) }).forKind(kind).models(url, SECRET)
            return assertIs<ModelListResult.Models>(result).entries
        }
        assertEquals(
            listOf(
                dev.lusalhi.lumynoid.core.CatalogModel("claude-x", null, 200000, null, 64000),
                dev.lusalhi.lumynoid.core.CatalogModel("claude-y", null, null),
            ),
            list(
                ProviderKind.ANTHROPIC, "https://api.anthropic.com/v1",
                """{"data":[{"id":"claude-x","max_input_tokens":200000,"max_tokens":64000},{"id":"claude-y","max_input_tokens":"1"}]}""",
            ),
        )
        assertEquals(
            listOf(dev.lusalhi.lumynoid.core.CatalogModel("llama", null, 131072)),
            list(ProviderKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", """{"data":[{"id":"llama","context_window":131072}]}"""),
        )
        assertEquals(
            listOf(
                dev.lusalhi.lumynoid.core.CatalogModel("a", null, 32768),
                dev.lusalhi.lumynoid.core.CatalogModel("b", null, null),
                dev.lusalhi.lumynoid.core.CatalogModel("c", null, null),
                dev.lusalhi.lumynoid.core.CatalogModel("d", null, null),
            ),
            list(
                ProviderKind.OPENAI_COMPATIBLE, "https://other.test/v1",
                """{"data":[{"id":"a","context_length":32768,"supported_parameters":["tools"]},{"id":"b","context_length":0},
                    {"id":"c","context_length":"8192"},{"id":"d","context_length":8192.5}]}""",
            ),
        )
        assertEquals(
            listOf(dev.lusalhi.lumynoid.core.CatalogModel("o", true, 4096)),
            list(
                ProviderKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1",
                """{"data":[{"id":"o","context_length":4096,"supported_parameters":["tools"]}]}""",
            ),
        )
    }

    private val noCalls = withTools.copy(toolChoice = dev.lusalhi.lumynoid.core.ToolChoice.NONE)

    @Test
    fun aRefusalForLengthWinsOverTheWordsOfTheOtherReadings() = runTest {
        val streamOptions = """{"error":{"code":"context_length_exceeded","message":"Too long. (stream_options was not the problem)"}}"""
        val engine = MockEngine { respond(streamOptions, HttpStatusCode.BadRequest) }
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(null))), openAi(engine))
        // The request is not sent again without the option.
        assertEquals(1, engine.requestHistory.size)

        val toolChoice = """{"error":{"code":"context_length_exceeded","message":"Too long, even with tool_choice none"}}"""
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(null))),
            openAi(MockEngine { respond(toolChoice, HttpStatusCode.BadRequest) }, noCalls),
        )
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(null))),
            anthropic(MockEngine { respond(toolChoice, HttpStatusCode.BadRequest) }, noCalls),
        )
    }

    @Test
    fun anOverflowFrameThatAlsoCarriesTextAndUsageLetsBothThroughFirst() = runTest {
        val frame = """data: {"choices":[{"delta":{"content":"par"}}],"usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6},""" +
            """"error":{"message":"maximum context length is 8192 tokens. However, you requested 9000 tokens"}}"""

        val chunks = openAi(MockEngine { respond(sse(frame)) })

        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(8192)), chunks.last())
        assertEquals(listOf(LlmChunk.TextDelta("par")), chunks.filterIsInstance<LlmChunk.TextDelta>())
        assertEquals(1, chunks.count { it is LlmChunk.Usage })
        assertEquals(chunks.size - 1, chunks.indexOfLast { it is LlmChunk.Usage || it is LlmChunk.TextDelta } + 1)
    }

    @Test
    fun anOverflowFrameThatMentionsToolChoiceIsStillAnOverflow() = runTest {
        val frame = """data: {"error":{"message":"prompt is too long: 213462 tokens > 200000 maximum (tool_choice: none)"}}"""
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(200000))),
            openAi(MockEngine { respond(sse(frame)) }, noCalls),
        )
    }

    @Test
    fun anAnthropicErrorFrameIsClassifiedWhateverItsTypeAndARateLimitIsStillNoOverflow() = runTest {
        fun frame(type: String) = "event: error\n" +
            """data: {"type":"error","error":{"type":"$type","message":"prompt is too long: 213462 tokens > 200000 maximum"}}""" + "\n\n"
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextOverflow(200000))),
            anthropic(MockEngine { respond(frame("api_error")) }),
        )
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.RateLimited(null))),
            anthropic(MockEngine { respond(frame("rate_limit_error")) }),
        )
    }
}
