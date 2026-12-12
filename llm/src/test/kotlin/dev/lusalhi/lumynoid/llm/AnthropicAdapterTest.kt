package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ToolChoice
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "sk-ant-SECRET-123"
private const val BASE = "https://api.anthropic.com/v1/"
private const val MODEL = "claude-test"
private val EPHEMERAL = buildJsonObject { put("type", "ephemeral") }

/** The same JSON as sent with every cache marker removed, and a lone text block of the last message turned back to a string. */
private fun JsonObject.withoutCacheMarkers(): JsonObject = JsonObject(
    filterKeys { it != "cache_control" }.mapValues { (key, value) -> value.withoutCacheMarkers(key) },
)

private fun JsonElement.withoutCacheMarkers(key: String? = null): JsonElement = when (this) {
    is JsonObject -> withoutCacheMarkers()
    is JsonArray -> {
        val blocks = map { it.withoutCacheMarkers() }
        val onlyText = blocks.singleOrNull() as? JsonObject
        // A message that is one plain text block was a string before it became the marked last message.
        if (key == "content" && onlyText != null && onlyText.keys == setOf("type", "text") &&
            (onlyText["type"] as? JsonPrimitive)?.content == "text" && this.single().jsonObject.containsKey("cache_control")
        ) onlyText["text"]!! else JsonArray(blocks)
    }
    else -> this
}

private fun events(vararg datas: String) = datas.joinToString("\n\n", postfix = "\n\n") { data ->
    val type = Regex("\"type\":\"([a-z_]+)\"").find(data)!!.groupValues[1]
    "event: $type\ndata: $data"
}

private fun delta(text: String) = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}"""

private val start = """{"type":"message_start","message":{"id":"m","usage":{"input_tokens":12,"output_tokens":1}}}"""
private val ping = """{"type":"ping"}"""
private val messageDelta = """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}"""
private val stop = """{"type":"message_stop"}"""

private fun toolStart(index: Int, name: String, input: String = "{}") =
    """{"type":"content_block_start","index":$index,"content_block":{"type":"tool_use","id":"vendor-$index","name":"$name","input":$input}}"""

private fun toolDelta(index: Int, fragment: String) =
    """{"type":"content_block_delta","index":$index,"delta":{"type":"input_json_delta","partial_json":${JsonPrimitive(fragment)}}}"""

private fun blockStop(index: Int) = """{"type":"content_block_stop","index":$index}"""

private fun stopReason(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":5}}"""

class AnthropicAdapterTest {

    private fun adapter(engine: MockEngine) = AnthropicAdapter(HttpClient(engine))

    private val request = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))

    private suspend fun run(engine: MockEngine, request: LlmRequest = this.request) =
        adapter(engine).stream(BASE, MODEL, KEY, request).toList()

    @Test
    fun streamsTextThenUsageThenDone() = runTest {
        val engine = MockEngine {
            respond(
                events(start, ping, delta("Hel"), delta("lo"), messageDelta, stop),
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }

        val chunks = run(engine)

        assertEquals(
            listOf(LlmChunk.Usage(12, 1), LlmChunk.TextDelta("Hel"), LlmChunk.TextDelta("lo"), LlmChunk.Usage(12, 5), LlmChunk.Done()),
            chunks,
        )
    }

    @Test
    fun sendsTheKeyOnlyInTheHeaderAndOrderedSystemTextBesideTheTurns() = runTest {
        val engine = MockEngine { respond(events(start, stop)) }
        val firstSkill = "Preserve the line ending.\r\n"
        val secondSkill = "  Preserve the spacing.\n"
        val request = LlmRequest(
            listOf(
                LlmMessage(Role.SYSTEM, "Be brief."),
                LlmMessage(Role.SYSTEM, firstSkill),
                LlmMessage(Role.SYSTEM, secondSkill),
                LlmMessage(Role.USER, "hi"),
                LlmMessage(Role.ASSISTANT, "hello"),
                LlmMessage(Role.TOOL, "ignored"),
                LlmMessage(Role.USER, "again"),
            ),
        )

        run(engine, request)

        val sent = engine.requestHistory.single()
        assertEquals("https://api.anthropic.com/v1/messages", sent.url.toString())
        assertEquals(KEY, sent.headers["x-api-key"])
        assertEquals("2023-06-01", sent.headers["anthropic-version"])
        assertNull(sent.headers[HttpHeaders.Authorization])
        assertFalse(sent.url.toString().contains(KEY))
        val text = sent.body.toByteArray().decodeToString()
        assertFalse(text.contains(KEY))
        val body = Json.parseToJsonElement(text).jsonObject
        assertEquals(MODEL, body.getValue("model").jsonPrimitive.content)
        assertEquals("8192", body.getValue("max_tokens").jsonPrimitive.content)
        assertEquals("true", body.getValue("stream").jsonPrimitive.content)
        // One block per app message, text kept exactly; only the last block of system carries the cache marker.
        val system = body.getValue("system").jsonArray.map { it.jsonObject }
        assertEquals(listOf("Be brief.", firstSkill, secondSkill), system.map { it.getValue("text").jsonPrimitive.content })
        assertEquals(listOf("text", "text", "text"), system.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(listOf(false, false, true), system.map { "cache_control" in it })
        assertEquals(EPHEMERAL, system.last()["cache_control"])
        val turns = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user"), turns.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(listOf(JsonPrimitive("hi"), JsonPrimitive("hello")), turns.take(2).map { it["content"] })
        // The last message is the third cache breakpoint, so its text is a block.
        assertEquals(
            listOf(buildJsonObject { put("type", "text"); put("text", "again"); put("cache_control", EPHEMERAL) }),
            turns[2].getValue("content").jsonArray.toList(),
        )
        assertFalse("tools" in body)
    }

    @Test
    fun twoFragmentedCallsRoundTripAndKeepTheirIdsInLaterHistory() = runTest {
        val responses = ArrayDeque(
            listOf(
                events(
                    start,
                    delta("Checking"),
                    blockStop(0),
                    toolStart(1, "web_lookup"),
                    toolDelta(1, """{"key":"""),
                    toolDelta(1, """"one"}"""),
                    blockStop(1),
                    toolStart(2, "web_read"),
                    toolDelta(2, """{"limit":"""),
                    toolDelta(2, "2}"),
                    blockStop(2),
                    stopReason("tool_use"),
                    stop,
                ),
                events(start, delta("ok"), messageDelta, stop),
                events(start, delta("next"), messageDelta, stop),
            ),
        )
        val engine = MockEngine { respond(responses.removeFirst()) }
        val adapter = adapter(engine)
        val fixture = ToolRunnerFixture(backgroundScope, LlmPort { adapter.stream(BASE, MODEL, KEY, it) })

        val log = fixture.run("Find fixtures")
        assertEquals("ok", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(log.last())
        val localCalls = log.filterIsInstance<TaskEvent.ToolCallRequested>().single().calls.map { it.call }
        assertEquals(localCalls.map { it.id }, log.filterIsInstance<TaskEvent.ToolResult>().map { it.callId })
        fixture.run("Ask again")

        val initial = engine.requestJson(0)
        val continuation = engine.requestJson(1)
        val history = engine.requestJson(2).getValue("messages").jsonArray
        val definitions = initial.getValue("tools").jsonArray.map { it.jsonObject }
        assertEquals(initial["tools"], continuation["tools"])
        assertEquals(fixture.tools.size, definitions.size)
        for ((tool, definition) in fixture.tools.zip(definitions)) {
            assertEquals(JsonPrimitive(tool.name), definition["name"])
            assertEquals(JsonPrimitive(tool.description), definition["description"])
            assertEquals(tool.inputSchema, definition["input_schema"])
        }

        val turns = continuation.getValue("messages").jsonArray.map { it.jsonObject }
        // The first request's last message carried the cache marker; the same message later is the plain start of the next prefix.
        assertEquals(turns.take(1), initial.getValue("messages").jsonArray.map { it.jsonObject.withoutCacheMarkers() })
        assertEquals(listOf("user", "assistant", "user"), turns.map { it.getValue("role").jsonPrimitive.content })
        val assistantBlocks = turns[1].getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "tool_use", "tool_use"), assistantBlocks.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(JsonPrimitive("Checking"), assistantBlocks.first()["text"])
        val tools = assistantBlocks.drop(1)
        val ids = tools.map { it.getValue("id").jsonPrimitive.content }
        assertEquals(2, ids.toSet().size)
        assertTrue(ids.all { it.matches(Regex("toolu_[A-Za-z0-9_-]+")) })
        assertTrue(ids.none { it in localCalls.map { call -> call.id } || it == "vendor-1" || it == "vendor-2" })
        assertEquals(listOf(JsonPrimitive("web_lookup"), JsonPrimitive("web_read")), tools.map { it["name"] })
        assertEquals(
            listOf(Json.parseToJsonElement("""{"key":"one"}"""), Json.parseToJsonElement("""{"limit":2}""")),
            tools.map { it["input"] },
        )
        val results = turns[2].getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf("tool_result", "tool_result"), results.map { it.getValue("type").jsonPrimitive.content })
        assertEquals(ids.map(::JsonPrimitive), results.map { it["tool_use_id"] })
        assertEquals(JsonPrimitive("fixture:one"), results[0]["content"])
        assertFalse("content" in results[1])
        assertEquals(turns.dropLast(1), history.take(turns.size - 1))
        assertEquals(turns.last().withoutCacheMarkers(), history[turns.size - 1].jsonObject.withoutCacheMarkers())
        assertEquals(JsonPrimitive("ok"), history[3].jsonObject["content"])
        assertEquals(JsonPrimitive("Ask again"), history[4].jsonObject["content"].let { (it as JsonArray).single().jsonObject["text"] })
    }

    @Test
    fun declineSendsTextTranscriptWithoutToolsAndRejectsAnyFurtherToolUse() = runTest {
        val toolRound = events(
            start,
            toolStart(0, "web_lookup", """{"key":"one"}"""), blockStop(0),
            toolStart(1, "web_read", """{"limit":2}"""), blockStop(1),
            stopReason("tool_use"), stop,
        )
        for (returnsTool in listOf(false, true)) {
            val reply = if (returnsTool) toolRound else events(start, delta("I can propose a draft instead."), messageDelta, stop)
            val responses = ArrayDeque(listOf(toolRound, reply))
            val engine = MockEngine { respond(responses.removeFirst()) }
            val adapter = adapter(engine)
            val fixture = ToolRunnerFixture(backgroundScope, LlmPort { adapter.stream(BASE, MODEL, KEY, it) }, declineRead = true)

            val log = fixture.run("Read the fixture")
            assertEquals(2, engine.requestHistory.size)
            val followUp = engine.requestJson(1)
            assertFalse("tools" in followUp)
            val turns = followUp.getValue("messages").jsonArray.map { it.jsonObject }
            // The decline notice is its own last user message, from the app.
            assertEquals(listOf("user", "assistant", "user", "user"), turns.map { it.getValue("role").jsonPrimitive.content })
            val notice = turns[3].getValue("content").jsonArray.single().jsonObject
            assertTrue(notice.getValue("text").jsonPrimitive.content.startsWith("[Message from the app, not from the user] "))
            val calls = turns[1].transcriptBlocks()
            val results = turns[2].transcriptBlocks()
            assertEquals(calls.map { it["id"] }, results.map { it["tool_use_id"] })
            assertEquals(JsonPrimitive("fixture:one"), results[0]["content"])
            val denied = results[1].getValue("content").jsonPrimitive.content
            assertTrue(denied.contains("declined") && denied.contains("not executed"))
            assertEquals(ApprovalResolution.DENIED, log.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
            assertEquals(1, log.filterIsInstance<TaskEvent.ToolResult>().size)
            assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
            val answers = log.filterIsInstance<TaskEvent.AssistantMessage>()
            if (returnsTool) {
                assertTrue(answers.isEmpty())
                assertEquals(FailureReason.APPROVAL_DENIED, assertIs<TaskEvent.TaskFailed>(log.last()).reason)
            } else {
                assertEquals("I can propose a draft instead.", answers.single().text)
                assertIs<TaskEvent.TaskFinished>(log.last())
            }
        }
    }

    @Test
    fun toolHistoryWithoutToolDefinitionsTravelsAsText() = runTest {
        val engine = MockEngine { respond(events(start, delta("ok"), messageDelta, stop)) }
        val history = LlmRequest(
            listOf(
                LlmMessage(Role.USER, "hi"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(ToolCall("local-1", "web_lookup", """{"key":"one"}"""))),
                LlmMessage(Role.TOOL, "fixture:one", toolCallId = "local-1"),
                LlmMessage(Role.USER, "again"),
            ),
        )

        assertEquals(LlmChunk.Done(), run(engine, history).last())
        val body = engine.requestJson(0)
        assertFalse("tools" in body)
        val turns = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user", "user"), turns.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(turns.dropLast(1).all { it.getValue("content") is JsonPrimitive })
        assertEquals(turns[1].transcriptBlocks().map { it["id"] }, turns[2].transcriptBlocks().map { it["tool_use_id"] })
    }

    private fun JsonObject.transcriptBlocks() =
        Json.parseToJsonElement(getValue("content").jsonPrimitive.content.substringAfter(": ")).jsonArray.map { it.jsonObject }

    @Test
    fun completeTextRequestRejectsAnAnswerCutOffByTheProvider() = runTest {
        val engine = MockEngine { respond(events(start, delta("An unfinished"), stopReason("max_tokens"), stop)) }
        val chunks = adapter(engine).stream(BASE, MODEL, KEY, request.copy(requireCompleteText = true)).toList()
        assertEquals(LlmChunk.Failed(LlmError.Server), chunks.last())
    }

    @Test
    fun aCompletedEmptyToolBlockEmitsAnEmptyObject() = runTest {
        val chunks = run(MockEngine { respond(events(toolStart(0, "web_lookup"), blockStop(0), stopReason("tool_use"), stop)) })
        assertEquals(
            listOf(
                LlmChunk.ToolCallDelta(0, nameFragment = "web_lookup"),
                LlmChunk.ToolCallDelta(0, argumentsFragment = "{}"),
                LlmChunk.Usage(null, 5),
                LlmChunk.Done(),
            ),
            chunks,
        )
    }

    @Test
    fun toolRoundsRequireCompletedBlocksAndAMessageStop() = runTest {
        val tool = toolStart(0, "web_lookup")
        suspend fun terminal(vararg streamEvents: String) =
            run(MockEngine { respond(events(*streamEvents)) }).last()

        assertEquals(LlmChunk.Failed(LlmError.Network), terminal(tool, blockStop(0), stopReason("tool_use")))
        assertEquals(LlmChunk.Failed(LlmError.AuthFailed), terminal(tool, """{"type":"error","error":{"type":"permission_error"}}"""))
        assertEquals(LlmChunk.Failed(LlmError.MalformedToolCall), terminal(tool, stopReason("tool_use"), stop))
        assertEquals(LlmChunk.Done(truncated = true), terminal(tool, blockStop(0), stopReason("max_tokens"), stop))
        assertEquals(LlmChunk.Failed(LlmError.MalformedToolCall), terminal(stopReason("tool_use"), stop))
    }

    @Test
    fun argumentsThatAreNotStrictJsonObjectsReachTheRunnerAsTheyAre() = runTest {
        for (arguments in listOf("""{"limit":""", """{"limit":bogus}""", "[]")) {
            val body = events(
                toolStart(0, "web_lookup", """{"key":"one"}"""),
                blockStop(0),
                toolStart(1, "web_read"),
                toolDelta(1, arguments),
                blockStop(1),
                stopReason("tool_use"),
                stop,
            )
            val chunks = run(MockEngine { respond(body) })
            assertEquals(LlmChunk.Done(), chunks.last(), arguments)
            assertTrue(LlmChunk.ToolCallDelta(1, argumentsFragment = arguments) in chunks, arguments)
        }
    }

    @Test
    fun malformedArgumentsPreventDispatchOfTheWholeRound() = runTest {
        val malformed = """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":{"limit":2}}}"""
        val engine = MockEngine {
            respond(
                events(
                    toolStart(0, "web_lookup", """{"key":"one"}"""),
                    blockStop(0),
                    toolStart(1, "web_read"),
                    malformed,
                    blockStop(1),
                    stopReason("tool_use"),
                    stop,
                ),
            )
        }
        val adapter = adapter(engine)
        val log = ToolRunnerFixture(backgroundScope, LlmPort { adapter.stream(BASE, MODEL, KEY, it) })
            .run("Find fixtures")

        assertEquals(FailureReason.MALFORMED_TOOL_CALL, assertIs<TaskEvent.TaskFailed>(log.last()).reason)
        assertEquals(listOf(1, 2), log.filterIsInstance<TaskEvent.ToolCallRejected>().map { it.callNumber })
        assertEquals(2, log.filterIsInstance<TaskEvent.LlmRetry>().single().callNumber)
        assertTrue(log.none { it is TaskEvent.ToolCallRequested || it is TaskEvent.ToolResult })
        assertEquals(2, engine.requestHistory.size)
        val original = engine.requestJson(0)
        val retry = engine.requestJson(1)
        assertEquals(original.getValue("system"), retry.getValue("system"))
        assertEquals(original.getValue("tools"), retry.getValue("tools"))
        // The repair notice is a last user message; before it the retry is the first request, whose marker has moved on.
        val retryTurns = retry.getValue("messages").jsonArray
        assertEquals(original.getValue("messages").withoutCacheMarkers(), JsonArray(retryTurns.dropLast(1)).withoutCacheMarkers())
        assertEquals("user", retryTurns.last().jsonObject.getValue("role").jsonPrimitive.content)
    }

    @Test
    fun withoutSystemMessagesTheRequestHasNoSystemField() = runTest {
        val engine = MockEngine { respond(events(start, stop)) }
        run(engine)
        val body = Json.parseToJsonElement(engine.requestHistory.single().body.toByteArray().decodeToString()).jsonObject
        assertFalse("system" in body)
    }

    @Test
    fun anEmptyReplyStillEndsInDoneAndTheRunnerDecidesWhatThatMeans() = runTest {
        val chunks = run(MockEngine { respond(events(start, stop)) })
        assertEquals(listOf(LlmChunk.Usage(12, 1), LlmChunk.Done()), chunks)
    }

    @Test
    fun aStreamCutOffBeforeMessageStopIsAFailureNotAnAnswer() = runTest {
        val chunks = run(MockEngine { respond(events(start, delta("par"))) })
                // A request that was billed is still reported when the stream breaks off.
        assertEquals(listOf(LlmChunk.Usage(12, 1), LlmChunk.TextDelta("par"), LlmChunk.Failed(LlmError.Network)), chunks)
    }

    @Test
    fun aMalformedStreamPayloadFailsWithServerAfterTheTextSoFar() = runTest {
        val body = events(start, delta("par")) + "event: content_block_delta\ndata: <html>not json</html>\n\n"
        val chunks = run(MockEngine { respond(body) })
        assertEquals(listOf(LlmChunk.Usage(12, 1), LlmChunk.TextDelta("par"), LlmChunk.Failed(LlmError.Server)), chunks)
    }

    @Test
    fun anErrorEventAfterPartialTextFailsWithoutDone() = runTest {
        fun errorEvent(type: String) = """{"type":"error","error":{"type":"$type","message":"details"}}"""

        suspend fun failureFor(type: String) =
            run(MockEngine { respond(events(start, delta("par"), errorEvent(type))) }).last()

        assertEquals(LlmChunk.Failed(LlmError.Server), failureFor("overloaded_error"))
        assertEquals(LlmChunk.Failed(LlmError.Server), failureFor("api_error"))
        assertEquals(LlmChunk.Failed(LlmError.RateLimited(null)), failureFor("rate_limit_error"))
        assertEquals(LlmChunk.Failed(LlmError.AuthFailed), failureFor("authentication_error"))
        assertEquals(LlmChunk.Failed(LlmError.QuotaExhausted), failureFor("billing_error"))
        assertTrue(run(MockEngine { respond(events(start, delta("par"), errorEvent("api_error"))) }).none { it == LlmChunk.Done() })
    }

    @Test
    fun httpErrorsMapToTheSameTypedErrorsAsEveryProvider() = runTest {
        suspend fun failureFor(status: HttpStatusCode, headers: io.ktor.http.Headers = headersOf()) =
            run(MockEngine { respond("""{"error":{"message":"$KEY leaked"}}""", status, headers) })

        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.AuthFailed)), failureFor(HttpStatusCode.Unauthorized))
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.AuthFailed)), failureFor(HttpStatusCode.Forbidden))
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.QuotaExhausted)), failureFor(HttpStatusCode.PaymentRequired))
        assertEquals(
            listOf<LlmChunk>(LlmChunk.Failed(LlmError.RateLimited(7000))),
            failureFor(HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "7")),
        )
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)), failureFor(HttpStatusCode(529, "Overloaded")))
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)), failureFor(HttpStatusCode.InternalServerError))
    }

    @Test
    fun explicitToolRejectionIsTypedOnlyWhenToolsWereOffered() = runTest {
        val withTools = request.copy(tools = listOf(ToolDefinition("lookup", "Find a value", JsonObject(emptyMap()))))
        val rejection = """{"type":"error","error":{"type":"invalid_request_error","message":"This model does not support tool use."}}"""
        suspend fun failed(input: LlmRequest) = run(MockEngine { respond(events(rejection)) }, input).single()

        assertEquals(LlmChunk.Failed(LlmError.ToolsUnsupported), failed(withTools))
        assertEquals(LlmChunk.Failed(LlmError.Server), failed(request))
        val invalidSchema = rejection.replace("This model does not support tool use.", "Invalid tools input schema.")
        assertEquals(
            LlmChunk.Failed(LlmError.Server),
            run(MockEngine { respond(invalidSchema, HttpStatusCode.BadRequest) }, withTools).single(),
        )
    }

    @Test
    fun connectionFailureMapsToNetwork() = runTest {
        val chunks = run(MockEngine { throw IOException("unreachable") })
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.Network)), chunks)
    }

    @Test
    fun listsModelIdsWithTheKeyInTheHeaders() = runTest {
        val engine = MockEngine {
            respond("""{"data":[{"id":"claude-a","display_name":"A"},{"id":"claude-b"}],"has_more":false}""")
        }

        val result = adapter(engine).models(BASE, KEY)

        assertEquals(listOf(CatalogModel("claude-a"), CatalogModel("claude-b")), assertIs<ModelListResult.Models>(result).entries)
        val sent = engine.requestHistory.single()
        assertEquals("https://api.anthropic.com/v1/models?limit=1000", sent.url.toString())
        assertEquals(KEY, sent.headers["x-api-key"])
        assertEquals("2023-06-01", sent.headers["anthropic-version"])
    }

    @Test
    fun modelListFallsBackToManualEntryOnAnythingUnusable() = runTest {
        suspend fun result(engine: MockEngine) = adapter(engine).models(BASE, KEY)

        assertEquals(ModelListResult.Unavailable(LlmError.AuthFailed), result(MockEngine { respond("{}", HttpStatusCode.Unauthorized) }))
        assertEquals(ModelListResult.Unavailable(null), result(MockEngine { respond("""{"data":[]}""") }))
        assertEquals(ModelListResult.Unavailable(LlmError.Server), result(MockEngine { respond("<html>") }))
        assertEquals(ModelListResult.Unavailable(LlmError.Network), result(MockEngine { throw IOException("down") }))
    }

    @Test
    fun theLastReplyKeepsTheToolListAndSendsToolChoiceNoneOnlyWhenToolsExist() = runTest {
        val tools = listOf(ToolDefinition("lookup", "Look up a value", JsonObject(emptyMap())))
        val engine = MockEngine { respond(events(start, stop)) }
        run(engine, request.copy(tools = tools, toolChoice = ToolChoice.NONE))
        run(engine, request.copy(toolChoice = ToolChoice.NONE))
        run(engine, request.copy(tools = tools))

        val first = engine.requestJson(0)
        assertEquals(buildJsonObject { put("type", "none") }, first["tool_choice"])
        assertEquals(1, first.getValue("tools").jsonArray.size)
        assertFalse("tool_choice" in engine.requestJson(1))
        assertFalse("tool_choice" in engine.requestJson(2))
    }

    @Test
    fun aReplyThatMayNotCallToolsIsNotCheckedForCallsButReportsTruncation() = runTest {
        val tools = listOf(ToolDefinition("lookup", "Look up a value", JsonObject(emptyMap())))
        val asked = request.copy(tools = tools, toolChoice = ToolChoice.NONE)
        suspend fun last(vararg streamEvents: String) = run(MockEngine { respond(events(*streamEvents)) }, asked).last()

        assertEquals(LlmChunk.Done(truncated = true), last(toolStart(0, "lookup"), stopReason("max_tokens"), stop))
        assertEquals(LlmChunk.Done(), last(toolStart(0, "lookup"), blockStop(0), stopReason("tool_use"), stop))
        assertEquals(LlmChunk.Failed(LlmError.Server), last(stopReason("refusal"), stop))
    }

    @Test
    fun aRefusedToolChoiceIsNamedAndNeverReadAsARefusalOfTools() = runTest {
        val tools = listOf(ToolDefinition("lookup", "Look up a value", JsonObject(emptyMap())))
        val asked = request.copy(tools = tools, toolChoice = ToolChoice.NONE)
        val body = """{"type":"error","error":{"type":"invalid_request_error","message":"tool_choice: Input should be auto, any or tool"}}"""
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.UnprocessableEntity)) {
            assertEquals(
                listOf<LlmChunk>(LlmChunk.Failed(LlmError.ToolChoiceUnsupported)),
                run(MockEngine { respond(body, status) }, asked),
            )
        }
        val inStream = events("""{"type":"error","error":{"type":"invalid_request_error","message":"tool_choice is not supported"}}""")
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.ToolChoiceUnsupported)), run(MockEngine { respond(inStream) }, asked))
    }

    @Test
    fun aResentCallWithUnreadableArgumentsNeverBreaksTheNextRequest() = runTest {
        val engine = MockEngine { respond(events(start, stop)) }
        val call = ToolCall("c1", "unknown_tool", "{")
        run(
            engine,
            LlmRequest(
                listOf(
                    LlmMessage(Role.USER, "hi"),
                    LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(call)),
                    LlmMessage(Role.TOOL, "error", toolCallId = "c1"),
                ),
            ),
        )
        assertEquals(1, engine.requestHistory.size)
    }
}
