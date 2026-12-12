package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Reasoning
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.client.engine.okhttp.OkHttp
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "sk-ant-SECRET-123"
private const val BASE = "https://api.anthropic.com/v1/"
private const val MODEL = "claude-test"
private val MARKER = buildJsonObject { put("type", "ephemeral") }
private val LOOKUP = ToolDefinition("lookup", "Find a value", JsonObject(emptyMap()))
private val OTHER = ToolDefinition("other", "Another", JsonObject(emptyMap()))
private val CALL = ToolCall("c1", "lookup", "{}")

private fun events(vararg datas: String) = datas.joinToString("\n\n", postfix = "\n\n") { data ->
    "event: ${Regex("\"type\":\"([a-z_]+)\"").find(data)!!.groupValues[1]}\ndata: $data"
}

private fun usageStart(usage: String) = """{"type":"message_start","message":{"id":"m","usage":$usage}}"""
private fun outputDelta(reason: String, output: Int) =
    """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":$output}}"""
private val STOP = """{"type":"message_stop"}"""

private fun blockStart(index: Int, block: String) = """{"type":"content_block_start","index":$index,"content_block":$block}"""
private fun blockDelta(index: Int, delta: String) = """{"type":"content_block_delta","index":$index,"delta":$delta}"""
private fun endBlock(index: Int) = """{"type":"content_block_stop","index":$index}"""

/** A reply that thinks, says a line, and asks for the lookup tool, as the provider streams it. */
private fun thinkingToolReply(signature: String = "SIG-1", text: String = "Checking.") = events(
    usageStart("""{"input_tokens":20,"output_tokens":1}"""),
    blockStart(0, """{"type":"thinking","thinking":""}"""),
    blockDelta(0, """{"type":"thinking_delta","thinking":"plan "}"""),
    blockDelta(0, """{"type":"thinking_delta","thinking":"carefully"}"""),
    blockDelta(0, """{"type":"signature_delta","signature":"$signature"}"""),
    endBlock(0),
    blockStart(1, """{"type":"text","text":""}"""),
    blockDelta(1, """{"type":"text_delta","text":"$text"}"""),
    endBlock(1),
    blockStart(2, """{"type":"tool_use","id":"vendor-2","name":"lookup","input":{}}"""),
    endBlock(2),
    outputDelta("tool_use", 9),
    STOP,
)

private fun textReply(text: String = "done") = events(
    usageStart("""{"input_tokens":30,"output_tokens":1}"""),
    blockDelta(0, """{"type":"text_delta","text":"$text"}"""),
    outputDelta("end_turn", 2),
    STOP,
)

class AnthropicHarnessTest {
    private fun adapter(engine: MockEngine) = AnthropicAdapter(HttpClient(engine))

    private suspend fun AnthropicAdapter.call(request: LlmRequest, model: String = MODEL, base: String = BASE) =
        stream(base, model, KEY, request).toList()

    private fun io.ktor.client.request.HttpRequestData.json() =
        Json.parseToJsonElement(kotlinx.coroutines.runBlocking { body.toByteArray() }.decodeToString()).jsonObject

    private val ask = listOf(LlmMessage(Role.USER, "find it"))
    private fun toolRequest(messages: List<LlmMessage> = ask, tools: List<ToolDefinition> = listOf(LOOKUP)) = LlmRequest(messages, tools)

    private fun afterTool(reasoning: Reasoning?, content: String = "Checking.", first: String = "find it") = listOf(
        LlmMessage(Role.USER, first),
        LlmMessage(Role.ASSISTANT, content, listOf(CALL), reasoning = reasoning),
        LlmMessage(Role.TOOL, "result", toolCallId = "c1"),
    )

    /** Runs the first request of a loop and returns the reasoning record its reply produced. */
    private suspend fun AnthropicAdapter.firstRound(): Reasoning? =
        call(toolRequest()).filterIsInstance<LlmChunk.ReasoningRecord>().singleOrNull()?.reasoning

    private fun MockEngine.lastBlocks(): List<JsonObject> =
        requestHistory.last().json().getValue("messages").jsonArray[1].jsonObject.getValue("content").jsonArray.map { it.jsonObject }

    private fun loop(vararg replies: Pair<HttpStatusCode, String>): MockEngine {
        val queue = ArrayDeque(replies.toList())
        return MockEngine { val (status, body) = queue.removeFirst(); respond(body, status) }
    }

    private val ok = HttpStatusCode.OK

    @Test
    fun threeBreakpointsAreMarkedAndOnlyThose() = runTest {
        val engine = loop(ok to textReply())
        adapter(engine).call(
            LlmRequest(
                listOf(
                    LlmMessage(Role.SYSTEM, "base"), LlmMessage(Role.SYSTEM, "  "), LlmMessage(Role.SYSTEM, "rules"),
                    LlmMessage(Role.USER, "one"), LlmMessage(Role.ASSISTANT, "two"), LlmMessage(Role.USER, "three"),
                ),
                listOf(LOOKUP, OTHER),
            ),
        )

        val body = engine.requestHistory.single().json()
        assertEquals(listOf(false, true), body.getValue("tools").jsonArray.map { "cache_control" in it.jsonObject })
        assertEquals(MARKER, body.getValue("tools").jsonArray.last().jsonObject["cache_control"])
        val system = body.getValue("system").jsonArray.map { it.jsonObject }
        assertEquals(listOf("base", "rules"), system.map { it.getValue("text").jsonPrimitive.content })
        assertEquals(listOf(false, true), system.map { "cache_control" in it })
        val turns = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf(false, false, true), turns.map { it.getValue("content").let { c -> c is kotlinx.serialization.json.JsonArray } })
        assertEquals(MARKER, turns.last().getValue("content").jsonArray.single().jsonObject["cache_control"])
        assertEquals(3, Regex("\"cache_control\"").findAll(body.toString()).count())
    }

    @Test
    fun aMissingSectionOrBlankTextCarriesNoMarker() = runTest {
        val engine = loop(ok to textReply(), ok to textReply())
        val adapter = adapter(engine)
        // No tools, no system, and a last message that is blank.
        adapter.call(LlmRequest(listOf(LlmMessage(Role.USER, "   "))))
        val bare = engine.requestHistory.single().json()
        assertFalse("tools" in bare)
        assertFalse("system" in bare)
        assertFalse("cache_control" in bare.toString())
        // A last assistant text block that is blank is skipped too.
        adapter.call(LlmRequest(listOf(LlmMessage(Role.USER, "hi"), LlmMessage(Role.ASSISTANT, "", listOf(CALL))), listOf(LOOKUP)))
        val last = engine.requestHistory.last().json().getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonArray
        assertEquals(1, last.size)
        assertEquals(MARKER, last.single().jsonObject["cache_control"])
        assertEquals("tool_use", last.single().jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun theInputTotalIncludesBothCachedPartsAndTheOutputIsTheLastReported() = runTest {
        val engine = loop(
            ok to events(
                usageStart("""{"input_tokens":10,"cache_read_input_tokens":100,"cache_creation_input_tokens":5,"output_tokens":1}"""),
                blockDelta(0, """{"type":"text_delta","text":"x"}"""),
                outputDelta("end_turn", 7),
                STOP,
            ),
        )
        val chunks = adapter(engine).call(toolRequest())
        assertEquals(
            listOf(LlmChunk.Usage(115, 1, 100, 5), LlmChunk.TextDelta("x"), LlmChunk.Usage(115, 7, 100, 5), LlmChunk.Done()),
            chunks,
        )
    }

    @Test
    fun aFailedRequestStillReportsItsUsageBeforeTheFailure() = runTest {
        val error = """{"type":"error","error":{"type":"overloaded_error","message":"busy"}}"""
        val engine = loop(ok to events(usageStart("""{"input_tokens":12,"cache_read_input_tokens":3,"output_tokens":1}"""), error))
        assertEquals(
            listOf(LlmChunk.Usage(15, 1, 3, null), LlmChunk.Failed(LlmError.Server)),
            adapter(engine).call(toolRequest()),
        )
        // A stream cut off before its end reports too; one that told nothing reports nothing.
        val cut = loop(ok to events(usageStart("""{"input_tokens":4,"output_tokens":1}""")))
        assertEquals(listOf(LlmChunk.Usage(4, 1), LlmChunk.Failed(LlmError.Network)), adapter(cut).call(toolRequest()))
        val silent = loop(ok to events(error))
        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.Server)), adapter(silent).call(toolRequest()))
    }

    @Test
    fun thinkingAndItsSignatureComeBackByteForByteInTheOrderTheyStreamed() = runTest {
        val engine = loop(ok to thinkingToolReply(signature = "SIG/+=="), ok to textReply())
        val adapter = adapter(engine)
        val chunks = adapter.call(toolRequest())
        // The thinking text is never shown: no text delta carries it.
        assertEquals(listOf("Checking."), chunks.filterIsInstance<LlmChunk.TextDelta>().map { it.text })
        val reasoning = assertNotNull(chunks.filterIsInstance<LlmChunk.ReasoningRecord>().singleOrNull()).reasoning
        assertEquals("Reasoning(opaque)", reasoning.toString())

        adapter.call(toolRequest(afterTool(reasoning)))

        val blocks = engine.lastBlocks()
        assertEquals(listOf("thinking", "text", "tool_use"), blocks.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("plan carefully", blocks[0].getValue("thinking").jsonPrimitive.content)
        assertEquals("SIG/+==", blocks[0].getValue("signature").jsonPrimitive.content)
        assertEquals("Checking.", blocks[1].getValue("text").jsonPrimitive.content)
    }

    @Test
    fun redactedThinkingIsReplayedToo() = runTest {
        val reply = events(
            usageStart("""{"input_tokens":20,"output_tokens":1}"""),
            blockStart(0, """{"type":"redacted_thinking","data":"ENCRYPTED=="}"""),
            endBlock(0),
            blockStart(1, """{"type":"tool_use","id":"vendor-1","name":"lookup","input":{}}"""),
            endBlock(1),
            outputDelta("tool_use", 4),
            STOP,
        )
        val engine = loop(ok to reply, ok to textReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())
        adapter.call(toolRequest(afterTool(reasoning, content = "")))

        val blocks = engine.lastBlocks()
        assertEquals(listOf("redacted_thinking", "tool_use"), blocks.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("ENCRYPTED==", blocks[0].getValue("data").jsonPrimitive.content)
    }

    @Test
    fun theTrackingOfAThinkingBlockWithoutASignatureOrAFinalAnswerIsNotKept() = runTest {
        val unsigned = events(
            usageStart("""{"input_tokens":20,"output_tokens":1}"""),
            blockStart(0, """{"type":"thinking","thinking":"hmm"}"""),
            endBlock(0),
            blockStart(1, """{"type":"tool_use","id":"vendor-1","name":"lookup","input":{}}"""),
            endBlock(1),
            outputDelta("tool_use", 4),
            STOP,
        )
        val final = events(
            usageStart("""{"input_tokens":20,"output_tokens":1}"""),
            blockStart(0, """{"type":"thinking","thinking":"hmm"}"""),
            blockDelta(0, """{"type":"signature_delta","signature":"S"}"""),
            endBlock(0),
            blockDelta(1, """{"type":"text_delta","text":"answer"}"""),
            outputDelta("end_turn", 4),
            STOP,
        )
        val engine = loop(ok to unsigned, ok to final, ok to thinkingToolReply())
        val adapter = adapter(engine)
        assertNull(adapter.firstRound())
        assertTrue(adapter.call(toolRequest()).none { it is LlmChunk.ReasoningRecord })
        // A reply without thinking blocks never produces one either.
        assertTrue(adapter.call(toolRequest()).any { it is LlmChunk.ReasoningRecord })
    }

    @Test
    fun theBlocksAreLeftOutWhenWhatTheModelSawHasChanged() = runTest {
        val engine = loop(ok to thinkingToolReply(), ok to textReply(), ok to textReply(), ok to textReply(), ok to textReply(), ok to textReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())
        fun plain() = engine.lastBlocks().map { it.getValue("type").jsonPrimitive.content }

        // Older history was trimmed, or an earlier message changed: the prefix differs.
        adapter.call(toolRequest(afterTool(reasoning, first = "find it, edited")))
        assertEquals(listOf("text", "tool_use"), plain())
        // A different tool list changes the prefix.
        adapter.call(toolRequest(afterTool(reasoning), tools = listOf(LOOKUP, OTHER)))
        assertEquals(listOf("text", "tool_use"), plain())
        // A backup model or endpoint never receives thinking signed for another.
        adapter.call(toolRequest(afterTool(reasoning)), model = "claude-backup")
        assertEquals(listOf("text", "tool_use"), plain())
        adapter.call(toolRequest(afterTool(reasoning)), base = "https://backup.example.com/v1/")
        assertEquals(listOf("text", "tool_use"), plain())
        // The assistant's text is no longer the recorded one.
        adapter.call(toolRequest(afterTool(reasoning, content = "Other words.")))
        assertEquals(listOf("text", "tool_use"), plain())
    }

    @Test
    fun aTextOnlyRequestNeverReplaysAndMakesNoRecord() = runTest {
        val engine = loop(ok to thinkingToolReply(), ok to textReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())
        val chunks = adapter.call(toolRequest(afterTool(reasoning), tools = emptyList()))

        assertTrue(chunks.none { it is LlmChunk.ReasoningRecord })
        assertFalse("thinking" in engine.requestHistory.last().json().toString())
    }

    @Test
    fun aRefusalNamingThinkingIsAskedAgainOnceWithoutItAndThenNeverForThatEndpointAndModel() = runTest {
        val refusal = """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0.thinking.signature: Invalid signature"}}"""
        val engine = loop(ok to thinkingToolReply(), HttpStatusCode.BadRequest to refusal, ok to textReply(), ok to thinkingToolReply(), ok to thinkingToolReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())

        val chunks = adapter.call(toolRequest(afterTool(reasoning)))

        assertEquals(3, engine.requestHistory.size)
        assertEquals("thinking", engine.requestHistory[1].json().getValue("messages").jsonArray[1].jsonObject
            .getValue("content").jsonArray.first().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(listOf("text", "tool_use"), engine.lastBlocks().map { it.getValue("type").jsonPrimitive.content })
        assertTrue(chunks.none { it is LlmChunk.Failed })
        assertIs<LlmChunk.Done>(chunks.last())

        // The endpoint and model now get no thinking: not sent and not recorded.
        val next = adapter.call(toolRequest())
        assertTrue(next.none { it is LlmChunk.ReasoningRecord })
        // Another model on the same endpoint is not affected.
        val other = adapter.call(toolRequest(), model = "claude-backup")
        assertTrue(other.any { it is LlmChunk.ReasoningRecord })
    }

    @Test
    fun anotherRefusalIsNotResentAndTheLaterRepliesStillCarryThinking() = runTest {
        val refusal = """{"type":"error","error":{"type":"invalid_request_error","message":"prompt is too long"}}"""
        val engine = loop(ok to thinkingToolReply(), HttpStatusCode.BadRequest to refusal, ok to thinkingToolReply(), ok to textReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())

        val chunks = adapter.call(toolRequest(afterTool(reasoning)))

        assertEquals(2, engine.requestHistory.size)
        assertEquals(LlmChunk.Failed(LlmError.Server), chunks.last())
        // Nothing was blocked for the endpoint: its next reply is recorded.
        assertTrue(adapter.call(toolRequest()).any { it is LlmChunk.ReasoningRecord })
    }

    @Test
    fun theSecondRefusalIsFinalSoThereIsNoLoop() = runTest {
        val refusal = """{"type":"error","error":{"type":"invalid_request_error","message":"thinking blocks cannot be modified"}}"""
        val engine = loop(ok to thinkingToolReply(), HttpStatusCode.BadRequest to refusal, HttpStatusCode.BadRequest to refusal)
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())

        val chunks = adapter.call(toolRequest(afterTool(reasoning)))

        assertEquals(3, engine.requestHistory.size)
        assertIs<LlmChunk.Failed>(chunks.last())
    }

    @Test
    fun theRequestNeverAsksForThinkingAndNothingIsSentBesidesTheNormalHeaders() = runTest {
        val engine = loop(ok to thinkingToolReply())
        adapter(engine).call(toolRequest())

        val sent = engine.requestHistory.single()
        assertFalse("thinking" in sent.json().keys)
        assertNull(sent.headers["anthropic-beta"])
    }

    @Test
    fun usageSeenBeforeAnInvalidFrameIsStillReported() = runTest {
        val body = events(usageStart("""{"input_tokens":12,"cache_read_input_tokens":4,"output_tokens":1}""")) +
            "event: content_block_delta\ndata: <html>not json</html>\n\n"

        val chunks = adapter(loop(ok to body)).call(toolRequest())

        assertEquals(listOf(LlmChunk.Usage(16, 1, 4, null), LlmChunk.Failed(LlmError.Server)), chunks)
    }

    @Test
    fun usageSeenBeforeTheConnectionDropsIsStillReported() = runTest {
        val body = events(usageStart("""{"input_tokens":12,"output_tokens":1}"""))

        val chunks = withDroppedConnection(body) { url ->
            AnthropicAdapter(HttpClient(OkHttp)).stream(url, MODEL, KEY, toolRequest()).toList()
        }

        assertEquals(listOf(LlmChunk.Usage(12, 1), LlmChunk.Failed(LlmError.Network)), chunks)
    }

    @Test
    fun withoutInputTokensTheTotalIsUnknownButCachedCountsAreStillReported() = runTest {
        val body = events(
            usageStart("""{"cache_read_input_tokens":100,"cache_creation_input_tokens":7,"output_tokens":1}"""),
            blockDelta(0, """{"type":"text_delta","text":"x"}"""),
            outputDelta("end_turn", 3),
            STOP,
        )

        val chunks = adapter(loop(ok to body)).call(toolRequest())

        assertEquals(
            listOf(
                LlmChunk.Usage(null, 1, 100, 7), LlmChunk.TextDelta("x"), LlmChunk.Usage(null, 3, 100, 7), LlmChunk.Done(),
            ),
            chunks,
        )
    }

    @Test
    fun textThatArrivesInTheStartBlockIsShownAndKeepsTheReplayValid() = runTest {
        val reply = events(
            usageStart("""{"input_tokens":20,"output_tokens":1}"""),
            blockStart(0, """{"type":"thinking","thinking":""}"""),
            blockDelta(0, """{"type":"signature_delta","signature":"SIG-S"}"""),
            endBlock(0),
            blockStart(1, """{"type":"text","text":"Check"}"""),
            blockDelta(1, """{"type":"text_delta","text":"ing."}"""),
            endBlock(1),
            blockStart(2, """{"type":"tool_use","id":"vendor-2","name":"lookup","input":{}}"""),
            endBlock(2),
            outputDelta("tool_use", 9),
            STOP,
        )
        val engine = loop(ok to reply, ok to textReply())
        val adapter = adapter(engine)

        val chunks = adapter.call(toolRequest())

        assertEquals("Checking.", chunks.filterIsInstance<LlmChunk.TextDelta>().joinToString("") { it.text })
        val reasoning = assertNotNull(chunks.filterIsInstance<LlmChunk.ReasoningRecord>().singleOrNull()).reasoning
        adapter.call(toolRequest(afterTool(reasoning, content = "Checking.")))
        assertEquals(listOf("thinking", "text", "tool_use"), engine.lastBlocks().map { it.getValue("type").jsonPrimitive.content })
        assertEquals("Checking.", engine.lastBlocks()[1].getValue("text").jsonPrimitive.content)
    }

    @Test
    fun aNotFoundNamingThinkingIsNotAResendAndNothingIsRemembered() = runTest {
        val missing = """{"type":"error","error":{"type":"not_found_error","message":"model: claude-thinking-test"}}"""
        val engine = loop(ok to thinkingToolReply(), HttpStatusCode.NotFound to missing, ok to thinkingToolReply())
        val adapter = adapter(engine)
        val reasoning = assertNotNull(adapter.firstRound())

        val chunks = adapter.call(toolRequest(afterTool(reasoning)))

        assertEquals(2, engine.requestHistory.size)
        assertIs<LlmChunk.Failed>(chunks.last())
        assertTrue(adapter.call(toolRequest()).any { it is LlmChunk.ReasoningRecord })
    }

    @Test
    fun aRecordLeftOutOfOneRequestDoesNotStopTheNextRecordFromBeingReplayed() = runTest {
        val engine = loop(
            ok to thinkingToolReply(), ok to thinkingToolReply(signature = "SIG-2"), ok to textReply(),
        )
        val adapter = adapter(engine)
        assertNotNull(adapter.firstRound())
        val second = ToolCall("c2", "lookup", "{}")
        val firstRound = afterTool(reasoning = null)

        // Request two: the first record did not fit and was left out.
        val reply = adapter.call(toolRequest(firstRound))
        val newRecord = assertNotNull(reply.filterIsInstance<LlmChunk.ReasoningRecord>().singleOrNull()).reasoning

        // Request three: the first assistant message stays plain, the second one gets its blocks back.
        adapter.call(
            toolRequest(
                firstRound + listOf(
                    LlmMessage(Role.ASSISTANT, "Checking.", listOf(second), reasoning = newRecord),
                    LlmMessage(Role.TOOL, "result two", toolCallId = "c2"),
                ),
            ),
        )

        val turns = engine.requestHistory.last().json().getValue("messages").jsonArray.map { it.jsonObject }
        fun types(index: Int) = turns[index].getValue("content").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content }
        assertEquals(listOf("text", "tool_use"), types(1))
        assertEquals(listOf("thinking", "text", "tool_use"), types(3))
        assertEquals("SIG-2", turns[3].getValue("content").jsonArray.first().jsonObject.getValue("signature").jsonPrimitive.content)
    }
}
