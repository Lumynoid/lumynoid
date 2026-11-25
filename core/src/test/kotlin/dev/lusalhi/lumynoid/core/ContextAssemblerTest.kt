package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ContextAssemblerTest {
    private var n = 0
    private fun user(task: String, text: String) = TaskEvent.UserMessage("e${n++}", task, n.toLong(), Origin.User, text)
    private fun answer(task: String, text: String) = TaskEvent.AssistantMessage("e${n++}", task, n.toLong(), text)
    private fun failed(task: String) = TaskEvent.TaskFailed("e${n++}", task, n.toLong(), FailureReason.NETWORK)
    private fun cancelled(task: String) = TaskEvent.TaskCancelled("e${n++}", task, n.toLong())

    private fun u(t: String) = LlmMessage(Role.USER, t)
    private fun a(t: String) = LlmMessage(Role.ASSISTANT, t)

    @Test
    fun earlierAnsweredTurnsComeInOrderThenTheNewMessage() {
        val history = listOf(user("t1", "one"), answer("t1", "A1"), user("t2", "two"), answer("t2", "A2"), user("t3", "three"))
        assertEquals(listOf(u("one"), a("A1"), u("two"), a("A2"), u("three")), messages(history, "t3"))
    }

    @Test
    fun failedAndCancelledTurnsAreLeftOut() {
        val history = listOf(
            user("t1", "one"), failed("t1"),
            user("t2", "two"), cancelled("t2"),
            user("t3", "three"), answer("t3", "A3"),
            user("t4", "four"),
        )
        assertEquals(listOf(u("three"), a("A3"), u("four")), messages(history, "t4"))
    }

    @Test
    fun messagesQueuedAfterTheCurrentOneNeverLeakIn() {
        val history = listOf(user("A", "a"), answer("A", "RA"), user("B", "b"), user("C", "c"))
        assertEquals(listOf(u("a"), a("RA"), u("b")), messages(history, "B"))
    }

    @Test
    fun unknownEventsAreIgnored() {
        val history = listOf(user("t1", "one"), TaskEvent.Unknown("x", "t1", 1L), answer("t1", "A1"), user("t2", "two"))
        assertEquals(listOf(u("one"), a("A1"), u("two")), messages(history, "t2"))
    }

    @Test
    fun nonblankInstructionsLeadTheContextVerbatim() {
        val history = listOf(user("t1", "one"), answer("t1", "A1"), user("t2", "two"))
        val instructions = "  Keep answers short.\nUse metric units.  "
        assertEquals(
            listOf(LlmMessage(Role.SYSTEM, instructions), u("one"), a("A1"), u("two")),
            messages(history, "t2", instructions),
        )
    }

    @Test
    fun blankOrMissingInstructionsAddNoSystemMessage() {
        val history = listOf(user("t1", "one"))
        for (instructions in listOf(null, "", " \n\t ")) {
            assertEquals(listOf(u("one")), messages(history, "t1", instructions))
        }
    }

    @Test
    fun onlyCompleteSameTaskToolRoundsEnterTheContext() {
        val old = ToolCall("old-call", "web_fixture_lookup", "{}")
        val failedCall = ToolCall("failed-call", old.name, "{}")
        val current = ToolCall("current-call", old.name, "{}")
        fun request(task: String, call: ToolCall) = TaskEvent.ToolCallRequested(
            "request-$task", task, 0L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup"))),
        )
        fun result(task: String, call: ToolCall, output: String) =
            TaskEvent.ToolResult("result-$task", task, 0L, call.id, ToolOutcome(output))
        val history = listOf(
            user("old", "previous"), request("old", old),
            user("failed", "failed"), request("failed", failedCall), result("failed", failedCall, "failed output"),
            answer("failed", "interrupted answer"), failed("failed"),
            user("current", "now"), user("later", "later"),
            result("later", old, "wrong task"), answer("old", "previous answer"),
            request("current", current), result("current", current, "right task"),
        )

        assertEquals(
            listOf(
                u("previous"), a("previous answer"), u("now"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(current)),
                LlmMessage(Role.TOOL, "right task", toolCallId = current.id),
            ),
            messages(history, "current"),
        )
    }

    @Test
    fun budgetKeepsAContiguousSuffixAndDropsToolRoundsWithTheirTurn() {
        val oversizedCall = ToolCall("big", "lookup", "{}")
        val recentCall = ToolCall("small", "lookup", "{}")
        fun round(task: String, call: ToolCall, output: String) = listOf(
            TaskEvent.ToolCallRequested(
                "req-$task", task, 1L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup"))),
            ),
            TaskEvent.ToolResult("res-$task", task, 2L, call.id, ToolOutcome(output)),
        )
        val events = listOf(user("earliest", "one"), answer("earliest", "you could fit")) +
            user("oversized", "two") + round("oversized", oversizedCall, "x".repeat(400)) +
            answer("oversized", "done") + user("recent", "three") + round("recent", recentCall, "found") +
            answer("recent", "here it is") + user("active", "four")
        val fitted = assertNotNull(ContextAssembler.capture(events, "active", "rules").fit(contextLimit = 160))
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "rules"), u("three"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(recentCall)),
                LlmMessage(Role.TOOL, "found", toolCallId = recentCall.id),
                a("here it is"), u("four"),
            ),
            fitted.messages,
        )
    }

    @Test
    fun includesToolSchemasAndTheOutputReserveInTheBudget() {
        val schema = JsonObject(mapOf("description" to JsonPrimitive("x".repeat(160))))
        val request = ContextAssembler.capture(listOf(user("now", "x".repeat(180))), "now")
        assertNotNull(request.fit(contextLimit = 100))
        assertNull(request.copy(tools = listOf(ToolDefinition("lookup", "look up", schema))).fit(contextLimit = 100))

        // This input fits the full 100-token window, but not the 80-token prompt budget.
        val fitsWithReserve = ContextAssembler.capture(listOf(user("now", "x".repeat(270))), "now")
        val tooLong = ContextAssembler.capture(listOf(user("now", "x".repeat(340))), "now")
        assertNotNull(fitsWithReserve.fit(contextLimit = 100))
        assertNull(tooLong.fit(contextLimit = 100))
    }

    private fun messages(history: List<TaskEvent>, task: String, instructions: String? = null): List<LlmMessage> =
        assertNotNull(ContextAssembler.capture(history, task, instructions).fit()).messages

    @Test
    fun titleIsTheFirstNonBlankLineCollapsedAndCut() {
        assertEquals("hello big world", ConversationTitle.from("\n  \n  hello   big\tworld \nsecond line"))
        assertEquals("", ConversationTitle.from("  \n\t "))
        assertEquals("x".repeat(60) + "…", ConversationTitle.from("x".repeat(61)))
        assertEquals("x".repeat(60), ConversationTitle.from("x".repeat(60)))
    }
}
