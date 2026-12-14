package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextAssemblerTest {
    private var n = 0
    private fun user(task: String, text: String) = TaskEvent.UserMessage("e${n++}", task, n.toLong(), Origin.User, text)
    private fun answer(task: String, text: String) = TaskEvent.AssistantMessage("e${n++}", task, n.toLong(), text)
    private fun failed(task: String) = TaskEvent.TaskFailed("e${n++}", task, n.toLong(), FailureReason.NETWORK)
    private fun cancelled(task: String) = TaskEvent.TaskCancelled("e${n++}", task, n.toLong())

    private fun note(reason: String) = LlmMessage(
        Role.USER, "[Message from the app, not from the user] The task above ended without an answer: $reason. Its completed steps are shown.",
    )

    private fun u(t: String) = LlmMessage(Role.USER, t)
    private fun a(t: String) = LlmMessage(Role.ASSISTANT, t)

    @Test
    fun earlierAnsweredTurnsComeInOrderThenTheNewMessage() {
        val history = listOf(user("t1", "one"), answer("t1", "A1"), user("t2", "two"), answer("t2", "A2"), user("t3", "three"))
        assertEquals(listOf(u("one"), a("A1"), u("two"), a("A2"), u("three")), messages(history, "t3"))
    }

    @Test
    fun failedAndCancelledTurnsStayWithAStatusNoteAndATaskStillRunningStaysOut() {
        val history = listOf(
            user("t1", "one"), failed("t1"),
            user("t2", "two"), cancelled("t2"),
            user("t3", "three"), answer("t3", "A3"),
            user("running", "no terminal event yet"),
            user("t4", "four"),
        )
        assertEquals(
            listOf(
                u("one"), note("the network failed"),
                u("two"), note("the user stopped it"),
                u("three"), a("A3"),
                u("four"),
            ),
            messages(history, "t4"),
        )
    }

    @Test
    fun anEndedTaskKeepsItsCompleteRoundsBeforeItsNoteAndLeavesAnUnfinishedOneOut() {
        val done = ToolCall("done", "web_fixture_lookup", "{}")
        val cut = ToolCall("cut", "web_fixture_lookup", "{}")
        fun request(call: ToolCall) = TaskEvent.ToolCallRequested(
            "request-${call.id}", "t1", 0L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup"))),
        )
        val history = listOf(
            user("t1", "one"),
            request(done), TaskEvent.ToolResult("result-done", "t1", 0L, done.id, ToolOutcome("found")),
            request(cut),
            TaskEvent.TaskFailed("e${n++}", "t1", 0L, FailureReason.INTERRUPTED),
            user("t2", "two"),
        )
        assertEquals(
            listOf(
                u("one"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(done)),
                LlmMessage(Role.TOOL, "found", toolCallId = done.id),
                note("the app was closed or stopped while it ran"),
                u("two"),
            ),
            messages(history, "t2"),
        )
    }

    @Test
    fun aResentCallKeepsOnlyANameAndArgumentsAProviderCanReadAndTheLogKeepsTheOriginals() {
        val odd = ToolCall("odd", "Not A Tool!", """{"a":""")
        val fine = ToolCall("fine", "web_missing", """{"a":1}""")
        val history = listOf(
            user("t1", "one"),
            TaskEvent.ToolCallRequested(
                "req", "t1", 0L, "", listOf(odd, fine).map { TaskEvent.RequestedToolCall(it, UiText("card.tool.unknown")) },
            ),
            TaskEvent.ToolResult("r1", "t1", 0L, odd.id, ToolOutcome("bad name", succeeded = false)),
            TaskEvent.ToolResult("r2", "t1", 0L, fine.id, ToolOutcome("no such tool", succeeded = false)),
            answer("t1", "A1"),
            user("t2", "two"),
        )
        val sent = messages(history, "t2").single { it.toolCalls.isNotEmpty() }.toolCalls
        assertEquals(listOf(ToolCall("odd", "unknown_tool", "{}"), fine), sent)
        assertEquals("Not A Tool!", (history[1] as TaskEvent.ToolCallRequested).calls[0].call.name)
    }

    @Test
    fun aReminderComesAfterTheResultAndAfterAnyTruncation() {
        val call = ToolCall("c", "web_fixture_lookup", "{}")
        val long = "x".repeat(60_000)
        val history = listOf(
            user("t1", "one"),
            TaskEvent.ToolCallRequested("req", "t1", 0L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup")))),
            TaskEvent.ToolResult(
                "r", "t1", 0L, call.id, ToolOutcome(long, truncationHint = TruncationHint.TEXT), reminder = "REMINDER",
            ),
            answer("t1", "A1"),
            user("t1b", "next"),
        )
        val result = messages(history, "t1b").first { it.role == Role.TOOL }.content
        assertTrue(result.endsWith("\n\nREMINDER"))
    }

    @Test
    fun theFittedRequestCarriesTheToolChoice() {
        val request = ContextAssembler.capture(listOf(user("t1", "one")), "t1").copy(toolChoice = ToolChoice.NONE)
        assertEquals(ToolChoice.NONE, assertNotNull(request.fit()).toolChoice)
        assertEquals(ToolChoice.AUTO, assertNotNull(ContextAssembler.capture(listOf(user("t1", "one")), "t1").fit()).toolChoice)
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
                u("previous"), a("previous answer"),
                // An answered task that failed afterwards keeps its complete round and its answer.
                u("failed"), LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(failedCall)),
                LlmMessage(Role.TOOL, "failed output", toolCallId = failedCall.id), a("interrupted answer"),
                u("now"),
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
        val fitted = assertNotNull(ContextAssembler.capture(events, "active", "rules").fit(contextLimit = withPrompt(128)))
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "rules"), u("three"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(recentCall)),
                LlmMessage(Role.TOOL, "found", toolCallId = recentCall.id),
                a("here it is"), u("four"),
            ),
            fitted.messages.afterBasePrompt(),
        )
    }

    @Test
    fun includesToolSchemasAndTheOutputReserveInTheBudget() {
        val schema = JsonObject(mapOf("description" to JsonPrimitive("x".repeat(160))))
        val request = ContextAssembler.capture(listOf(user("now", "x".repeat(180))), "now")
        assertNotNull(request.fit(contextLimit = withPrompt(80)))
        assertNull(request.copy(tools = listOf(ToolDefinition("lookup", "look up", schema))).fit(contextLimit = withPrompt(80)))

        // This input is 76 tokens, within the room of 80, and the next one is 93 tokens, over it: the reserve is not room.
        val fitsWithReserve = ContextAssembler.capture(listOf(user("now", "x".repeat(270))), "now")
        val tooLong = ContextAssembler.capture(listOf(user("now", "x".repeat(340))), "now")
        assertNotNull(fitsWithReserve.fit(contextLimit = withPrompt(80)))
        assertNull(tooLong.fit(contextLimit = withPrompt(80)))
    }

    @Test
    fun currentTextResultKeepsItsSourceAndShortensBeforeSizingWithoutSplittingUnicode() {
        val call = ToolCall("read", "web_fixture", "{}")
        val request = ContextAssembler.capture(listOf(user("now", "lookup")), "now")
        request.append(requested("now", call))
        val prefix = "x".repeat(3_999)
        val source = "https://fixture.example/page?q=" + "s".repeat(4_300)
        val outcome = ToolOutcome(
            prefix + "😀" + "x".repeat(20_000), sourceUrls = listOf(source), truncationHint = TruncationHint.TEXT,
        )
        request.append(TaskEvent.ToolResult("result", "now", 2L, call.id, outcome))

        val fitted = assertNotNull(request.fit(contextLimit = 5_000) { message ->
            if (message.role == Role.TOOL) a("result ${message.toolCallId}: ${message.content}") else message
        })
        val displayed = fitted.messages.last().content
        val (sourceLine, start, marker, end, note) = displayed.split('\n')
        assertEquals("result read: Source URL: $source", sourceLine)
        assertEquals(prefix, start)
        assertEquals("[... 16,002 of 24,001 characters left out ...]", marker)
        assertEquals("x".repeat(4_000), end)
        assertEquals("[The full output was not saved in a file.]", note)
    }

    @Test
    fun nullShortAndUnexpectedResultsAreNotRewritten() {
        val call = ToolCall("read", "shell_read_file", "{}")
        val unchanged = listOf(
            ToolOutcome("x".repeat(5_000)),
            ToolOutcome("""{ "content": "small", "sha256": "digest" }""", truncationHint = TruncationHint.FILE_CONTENT),
            ToolOutcome("x".repeat(16_000), truncationHint = TruncationHint.TEXT),
            ToolOutcome("{" + " ".repeat(40_000), truncationHint = TruncationHint.FILE_CONTENT),
            ToolOutcome("""{"content":${"1".repeat(40_000)}}""", truncationHint = TruncationHint.FILE_CONTENT),
        )
        for (outcome in unchanged) {
            val result = TaskEvent.ToolResult("result", "now", 2L, call.id, outcome)
            val events = listOf(user("now", "read"), requested("now", call), result)
            assertEquals(LlmMessage(Role.TOOL, outcome.output, toolCallId = call.id), messages(events, "now").last())
        }
    }

    @Test
    fun legacyHintDoesNotInterfereWithReadingFullOutput() {
        val call = ToolCall("read", "shell_read_file", "{}")
        val output = "x".repeat(5_000)
        val result = TaskEventJson.decode(
            """{"type":"tool_result","id":"result","taskId":"now","at":2,"callId":"read","outcome":{"output":"$output","truncationHint":"old capture note"}}""",
        )
        val events = listOf(user("now", "read"), requested("now", call), result)
        assertEquals(LlmMessage(Role.TOOL, output, toolCallId = call.id), messages(events, "now").last())
    }

    /** A tool round of the current task whose reply carried [payload] characters of opaque reasoning. */
    private fun roundWithReasoning(request: ContextRequest, id: String, payload: Int) {
        val call = ToolCall(id, "web_fixture", "{}")
        request.append(requested("now", call), Reasoning("r".repeat(payload)))
        request.append(TaskEvent.ToolResult("result-$id", "now", 3L, id, ToolOutcome("ok")))
    }

    private val lookup = ToolDefinition("web_fixture", "look up", JsonObject(emptyMap()))

    /** The window the sizes of the reasoning tests were chosen for; the default is 400,000 now (AD-30). */
    private val SMALL_WINDOW = 32_000

    @Test
    fun reasoningThatFitsTravelsWithItsToolCallAndNothingElseDoes() {
        val request = ContextAssembler.capture(listOf(user("old", "before"), answer("old", "earlier"), user("now", "go")), "now")
            .copy(tools = listOf(lookup))
        roundWithReasoning(request, "a", 20_000)

        val sent = assertNotNull(request.fit()).messages
        assertEquals(listOf(20_000), sent.mapNotNull { it.reasoning?.payload?.length })
        assertTrue(sent.single { it.reasoning != null }.toolCalls.isNotEmpty())
    }

    @Test
    fun reasoningThatDoesNotFitIsLeftOutAndNeverCostsHistoryOrFailsTheRequest() {
        val history = listOf(user("old", "before"), answer("old", "earlier"), user("now", "go"))
        val withoutReasoning = ContextAssembler.capture(history, "now").copy(tools = listOf(lookup))
        val baseline = assertNotNull(withoutReasoning.fit(SMALL_WINDOW)).messages

        val request = ContextAssembler.capture(history, "now").copy(tools = listOf(lookup))
        roundWithReasoning(request, "a", 400_000)
        val sent = assertNotNull(request.fit(SMALL_WINDOW)).messages

        assertTrue(sent.all { it.reasoning == null })
        // The older turn is still there: the reasoning was sized after it, from what was left over.
        assertTrue(sent.any { it.content == "earlier" })
        assertEquals(baseline.size + 2, sent.size)
    }

    @Test
    fun eachMessagesReasoningIsDecidedOnItsOwnSizeSoALaterSmallOneStaysAfterAnOversizedOne() {
        val request = ContextAssembler.capture(listOf(user("now", "go")), "now").copy(tools = listOf(lookup))
        roundWithReasoning(request, "a", 90_000)
        roundWithReasoning(request, "b", 60_000)
        roundWithReasoning(request, "c", 10)

        val sent = assertNotNull(request.fit(SMALL_WINDOW)).messages

        // "b" does not fit in what "a" left, and "c" does: the provider side decides whether "c" still applies.
        assertEquals(listOf(90_000, 10), sent.mapNotNull { it.reasoning?.payload?.length })
        assertEquals(listOf("a", "c"), sent.filter { it.reasoning != null }.map { it.toolCalls.single().id })
    }

    @Test
    fun aRequestWithoutToolsOrWithATranscriptConversionCarriesNoReasoning() {
        val request = ContextAssembler.capture(listOf(user("now", "go")), "now").copy(tools = listOf(lookup))
        roundWithReasoning(request, "a", 100)

        assertTrue(assertNotNull(request.copy(tools = emptyList()).fit()).messages.all { it.reasoning == null })
        assertTrue(assertNotNull(request.fit(transcript = { it })).messages.all { it.reasoning == null })
    }

    private fun requested(task: String, call: ToolCall) = TaskEvent.ToolCallRequested(
        "request-$task", task, 1L, "", listOf(TaskEvent.RequestedToolCall(call, UiText(call.name))),
    )

    private fun messages(history: List<TaskEvent>, task: String, instructions: String? = null): List<LlmMessage> =
        assertNotNull(ContextAssembler.capture(history, task, instructions).fit()).messages.afterBasePrompt()

    /** The prompt's own text is covered in BasePromptTest; here only that it comes first, as `system`. */
    private fun List<LlmMessage>.afterBasePrompt(): List<LlmMessage> {
        assertEquals(Role.SYSTEM, first().role)
        assertTrue(first().content.startsWith("You are Lumy"))
        return drop(1)
    }

    /** The smallest context limit whose request budget (`W - O`) holds the base prompt and [room] tokens more. */
    private fun withPrompt(room: Int): Int {
        val chars = 32 + BasePrompt.render(emptyList(), BasePrompt.Setting()).length
        return ContextBudget.smallestWindowFor(room + (chars + 3) / 4)
    }

    @Test
    fun titleIsTheFirstNonBlankLineCollapsedAndCut() {
        assertEquals("hello big world", ConversationTitle.from("\n  \n  hello   big\tworld \nsecond line"))
        assertEquals("", ConversationTitle.from("  \n\t "))
        assertEquals("x".repeat(60) + "…", ConversationTitle.from("x".repeat(61)))
        assertEquals("x".repeat(60), ConversationTitle.from("x".repeat(60)))
    }
}
