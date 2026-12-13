package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolChoice
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A request without images is the same bytes on the wire as before images existed (story 12.8). The expected bodies are files in
 * `wire-golden/`, captured from the code of the commit before images; they are compared as exact text.
 */
class WireGoldenTest {
    private val lookup = ToolDefinition(
        "lookup", "Find a value",
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("key", buildJsonObject { put("type", "string") }) })
        },
    )
    private val call = ToolCall("c1", "lookup", """{"key":"one"}""")

    private val history = listOf(
        LlmMessage(Role.SYSTEM, "You are a test.\nSecond line with \"quotes\", a backslash \\ and a tab\t."),
        LlmMessage(Role.SYSTEM, "Pinned rules"),
        LlmMessage(Role.USER, "find it é中 😀 <b>&</b>\n[Attached by the user]\n- attachments/a.csv (text/csv, 12 bytes)"),
        LlmMessage(Role.ASSISTANT, "Checking.", listOf(call)),
        LlmMessage(Role.TOOL, "result \"one\"", toolCallId = "c1"),
        LlmMessage(Role.ASSISTANT, "It is one."),
        LlmMessage(Role.USER, "thanks"),
    )

    private fun openAi(model: String, base: String, request: LlmRequest): String {
        val engine = MockEngine { respond("data: [DONE]\n\n") }
        kotlinx.coroutines.runBlocking { OpenAiCompatibleAdapter(HttpClient(engine)).stream(base, model, "k", request).toList() }
        return kotlinx.coroutines.runBlocking { engine.requestHistory.last().body.toByteArray().decodeToString() }
    }

    private suspend fun anthropic(requests: List<LlmRequest>, replies: List<String>): List<String> {
        val queue = ArrayDeque(replies)
        val engine = MockEngine { respond(queue.removeFirst()) }
        val adapter = AnthropicAdapter(HttpClient(engine))
        for (request in requests) adapter.stream("https://api.anthropic.com/v1", "claude-test", "k", request).toList()
        return engine.requestHistory.map { it.body.toByteArray().decodeToString() }
    }

    private fun events(vararg datas: String) = datas.joinToString("\n\n", postfix = "\n\n") { data ->
        "event: ${Regex("\"type\":\"([a-z_]+)\"").find(data)!!.groupValues[1]}\ndata: $data"
    }

    private val thinkingReply = events(
        """{"type":"message_start","message":{"id":"m","usage":{"input_tokens":20,"output_tokens":1}}}""",
        """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"plan"}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG-1"}}""",
        """{"type":"content_block_stop","index":0}""",
        """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
        """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Checking."}}""",
        """{"type":"content_block_stop","index":1}""",
        """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"v","name":"lookup","input":{}}}""",
        """{"type":"content_block_stop","index":2}""",
        """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}""",
        """{"type":"message_stop"}""",
    )
    private val textReply = events(
        """{"type":"message_start","message":{"id":"m","usage":{"input_tokens":30,"output_tokens":1}}}""",
        """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
        """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""",
        """{"type":"message_stop"}""",
    )

    private suspend fun bodies(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        out["openai-text-only"] = openAi("some/model", "https://example.test/api/v1/", LlmRequest(listOf(LlmMessage(Role.USER, "hi"))))
        out["openai-tools-history"] = openAi("some/model", "https://example.test/api/v1/", LlmRequest(history, listOf(lookup)))
        out["openai-tool-choice-none"] =
            openAi("some/model", "https://example.test/api/v1/", LlmRequest(history, listOf(lookup), toolChoice = ToolChoice.NONE))
        out["openai-openrouter-anthropic"] =
            openAi("anthropic/claude-test", "https://openrouter.ai/api/v1", LlmRequest(history, listOf(lookup)))
        out["openai-no-tools-with-tool-history"] = openAi("some/model", "https://example.test/api/v1/", LlmRequest(history))

        val plain = anthropic(listOf(LlmRequest(history, listOf(lookup))), listOf(textReply))
        out["anthropic-tools-history"] = plain.single()
        out["anthropic-no-tools-with-tool-history"] = anthropic(listOf(LlmRequest(history)), listOf(textReply)).single()
        out["anthropic-tool-choice-none"] =
            anthropic(listOf(LlmRequest(history, listOf(lookup), toolChoice = ToolChoice.NONE)), listOf(textReply)).single()

        // A reply that thinks and asks for a tool; its reasoning is replayed in the next request.
        val first = listOf(LlmMessage(Role.SYSTEM, "base"), LlmMessage(Role.USER, "find it"))
        val engine = MockEngine { respond(if (it.body.toByteArray().decodeToString().contains("SIG-1")) textReply else thinkingReply) }
        val adapter = AnthropicAdapter(HttpClient(engine))
        val chunks = adapter.stream("https://api.anthropic.com/v1", "claude-test", "k", LlmRequest(first, listOf(lookup))).toList()
        val reasoning = assertNotNull(chunks.filterIsInstance<LlmChunk.ReasoningRecord>().single()).reasoning
        val second = first + listOf(
            LlmMessage(Role.ASSISTANT, "Checking.", listOf(ToolCall("c1", "lookup", "{}")), reasoning = reasoning),
            LlmMessage(Role.TOOL, "result", toolCallId = "c1"),
        )
        adapter.stream("https://api.anthropic.com/v1", "claude-test", "k", LlmRequest(second, listOf(lookup))).toList()
        out["anthropic-replayed-thinking-first"] = engine.requestHistory[0].body.toByteArray().decodeToString()
        out["anthropic-replayed-thinking-second"] = engine.requestHistory[1].body.toByteArray().decodeToString()
        return out
    }

    @Test
    fun aRequestWithoutImagesKeepsItsBytes() = runTest {
        val all = bodies()
        for ((name, actual) in all) {
            val expected = javaClass.getResourceAsStream("/wire-golden/$name.json")?.readBytes()?.decodeToString()
            assertEquals(expected, actual, "wire body of $name")
        }
    }
}
