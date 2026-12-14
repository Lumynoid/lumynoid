package dev.lusalhi.lumynoid.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a summary changes in the context, from the log alone and in place, and what a compaction chooses to cover (AD-31). */
class CompactionContextTest {
    private var n = 0
    private val window = 32_000

    private fun user(task: String, text: String) = TaskEvent.UserMessage("u-$task", task, n++.toLong(), Origin.User, text)
    private fun answer(task: String, text: String) = TaskEvent.AssistantMessage("a-$task", task, n++.toLong(), text)
    private fun finished(task: String) = TaskEvent.TaskFinished("end-$task", task, n++.toLong())

    /** One round: the request `req-<task>-<i>` and its result `res-<task>-<i>`. */
    private fun round(task: String, index: Int, output: String): List<TaskEvent> {
        val call = ToolCall("$task-c$index", "lookup", "{}")
        return listOf(
            TaskEvent.ToolCallRequested("req-$task-$index", task, n++.toLong(), "", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup")))),
            TaskEvent.ToolResult("res-$task-$index", task, n++.toLong(), call.id, ToolOutcome(output)),
        )
    }

    private fun turn(task: String, text: String, answer: String = "answer $task") = listOf(user(task, text), answer(task, answer), finished(task))

    private fun compacted(
        id: String,
        summary: String,
        covered: List<String>,
        partialTask: String? = null,
        partialEvent: String? = null,
        by: String = "running",
    ) = TaskEvent.ContextCompacted(id, by, n++.toLong(), summary, covered, partialTask, partialEvent, 1_000, 100)

    private fun TaskEvent.ContextCompacted.assertIsTheLabelledSummary(message: LlmMessage) {
        assertEquals(Role.USER, message.role)
        assertTrue(message.content.startsWith(APP_MESSAGE_LABEL), message.content)
        assertTrue(message.content.endsWith(summary), message.content)
    }

    private fun sent(request: ContextRequest, limit: Int = window): List<LlmMessage> {
        val fitted = assertNotNull(request.fit(limit))
        assertEquals(Role.SYSTEM, fitted.messages.first().role)
        return fitted.messages.drop(1)
    }

    private fun texts(messages: List<LlmMessage>) = messages.map { it.content }

    @Test
    fun aSummaryStandsAfterThePinnedMessagesInPlaceOfTheTasksItCovers() {
        val event = compacted("c1", "SUMMARY ONE", listOf("t1"))
        val history = turn("t1", "first question") + turn("t2", "second question") + event + user("t3", "third question")
        val messages = sent(ContextAssembler.capture(history, "t3", "project rules"))

        assertEquals(LlmMessage(Role.SYSTEM, "project rules"), messages[0])
        event.assertIsTheLabelledSummary(messages[1])
        assertEquals(listOf("second question", "answer t2", "third question"), texts(messages.drop(2)))
        // The log keeps every event: nothing was removed, only left out of the request.
        assertTrue(history.any { it is TaskEvent.UserMessage && it.text == "first question" })
    }

    @Test
    fun onlyTheLastSummaryReachesTheModelAndItCoversTheOneBefore() {
        val history = turn("t1", "first") + turn("t2", "second") + turn("t3", "third") +
            compacted("c1", "SUMMARY ONE", listOf("t1")) + compacted("c2", "SUMMARY TWO", listOf("t1", "t2")) + user("t4", "fourth")
        val messages = sent(ContextAssembler.capture(history, "t4"))

        assertEquals(1, messages.count { it.content.startsWith(APP_MESSAGE_LABEL) && "SUMMARY" in it.content })
        assertTrue(messages[0].content.endsWith("SUMMARY TWO"))
        assertEquals(listOf("third", "answer t3", "fourth"), texts(messages.drop(1)))
    }

    @Test
    fun aTaskCoveredInPartKeepsItsMessageAndTheRoundsAfterTheCoveredOne() {
        val history = listOf(user("t1", "big task")) + round("t1", 1, "out one") + round("t1", 2, "out two") +
            round("t1", 3, "out three") + answer("t1", "done") + finished("t1") +
            compacted("c1", "SUMMARY", emptyList(), "t1", "res-t1-2") + user("t2", "next")
        val messages = sent(ContextAssembler.capture(history, "t2"))

        assertEquals(listOf("SUMMARY", "big task", "", "out three", "done", "next"), texts(messages).mapIndexed { index, text ->
            if (index == 0) text.substringAfterLast("\n\n") else text
        })
        assertEquals(listOf(Role.USER, Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER), messages.map { it.role })
        assertEquals("t1-c3", messages[2].toolCalls.single().id)
    }

    @Test
    fun aCoveredEventThatIsNotInTheLogDropsNothingExtra() {
        val history = listOf(user("t1", "big task")) + round("t1", 1, "out one") + round("t1", 2, "out two") + answer("t1", "done") +
            finished("t1") + compacted("c1", "SUMMARY", emptyList(), "t1", "an-event-that-is-gone") + user("t2", "next")
        val messages = sent(ContextAssembler.capture(history, "t2"))

        assertEquals(listOf("big task", "", "out one", "", "out two", "done", "next"), texts(messages.drop(1)))
    }

    @Test
    fun theRunningTasksCoveredRoundsGoAndItsOwnMessageStays() {
        val base = listOf(user("t0", "earlier")) + answer("t0", "earlier answer") + finished("t0") + user("run", "the long job") +
            round("run", 1, "out one") + round("run", 2, "out two") + round("run", 3, "out three")
        val event = compacted("c1", "SUMMARY", listOf("t0"), "run", "res-run-2", by = "run")

        val fromTheLog = ContextAssembler.capture(base + event, "run")
        val inPlace = ContextAssembler.capture(base, "run")
        inPlace.applyCompaction(event)

        val expected = listOf("the long job", "", "out three")
        assertEquals(expected, texts(sent(fromTheLog).drop(1)))
        // The same rule applied to a prompt that is already in memory gives the same request.
        assertEquals(sent(fromTheLog), sent(inPlace))
    }

    @Test
    fun theEstimateIsTheWholeContextAndShrinksWithTheSummary() {
        val history = (1..6).flatMap { turn("t$it", "x".repeat(8_000)) } + user("now", "go")
        val request = ContextAssembler.capture(history, "now")
        val whole = request.estimate()
        assertEquals(assertNotNull(request.fit(1_000_000)).estimatedTokens, whole)
        // Fitted to a small window, the request holds less, but the estimate of the context does not change.
        assertTrue(assertNotNull(request.fit(8_000)).estimatedTokens < whole)
        assertEquals(whole, request.estimate())

        val event = compacted("c1", "short summary", (1..5).map { "t$it" })
        val after = request.estimateAfter(event)
        assertTrue(after < whole / 4, "$after of $whole")
        assertEquals(whole, request.estimate())
        request.applyCompaction(event)
        assertEquals(after, request.estimate())
        assertEquals(100, request.estimateAfterLastCompaction)
    }

    @Test
    fun aRequestThatMayNotDropTurnsIsNotAssembledWhenOneDoesNotFit() {
        val history = turn("t1", "x".repeat(80_000)) + turn("t2", "y".repeat(40_000)) + user("now", "go")
        val request = ContextAssembler.capture(history, "now")

        assertTrue(assertNotNull(request.fit(window)).messages.none { it.content.startsWith("x") })
        assertNull(request.copy(mayDropTurns = false).fit(window))
        assertNotNull(request.copy(mayDropTurns = false).fit(window * 4))
    }

    // --- what a compaction chooses to cover

    private val instruction = Compaction.instruction(ContextBudget.summaryTokens(window), hasEarlierSummary = false)

    private fun planOf(request: ContextRequest, limit: Int = window) = request.planCompaction(limit, instruction)

    @Test
    fun theNewestTurnsUpTo16PercentStayAndEveryOlderOneIsSent() {
        // A turn is about 1,260 tokens; 16 % of 24,000 is 3,840, which holds three of them.
        val history = (1..8).flatMap { turn("t$it", "x".repeat(5_000) + it) } + user("now", "go")
        val plan = assertNotNull(planOf(ContextAssembler.capture(history, "now")))

        assertEquals((1..5).map { "t$it" }, plan.coveredTaskIds)
        assertNull(plan.partialTaskId)
        val request = assertNotNull(plan.request.fit(window))
        val sentUsers = request.messages.filter { it.role == Role.USER && it.content.startsWith("x") }.map { it.content.last() }
        assertEquals("12345", sentUsers.joinToString(""))
        assertEquals(instruction, request.messages.last())
        assertEquals(ToolChoice.NONE, plan.request.toolChoice)
        assertFalse(plan.request.mayDropTurns)
        // The running task's message is not in it: nothing of the running task is covered then.
        assertTrue(request.messages.none { it.content == "go" })
    }

    @Test
    fun nothingIsCoveredWhenEverythingFitsInTheKeptSize() {
        val history = turn("t1", "small") + turn("t2", "also small") + user("now", "go")
        assertNull(planOf(ContextAssembler.capture(history, "now")))
    }

    @Test
    fun theRoundTheModelHasNotAnsweredStaysWhateverItsSize() {
        val history = listOf(user("run", "the long job")) + (1..5).flatMap { round("run", it, "r".repeat(3_000)) } +
            round("run", 6, "z".repeat(40_000))
        val request = ContextAssembler.capture(history, "run")
        val plan = assertNotNull(planOf(request))

        // The last round alone is over 16 % of this window's request, so every round before it is covered.
        assertEquals("res-run-5", plan.partialLastEventId)
        assertEquals("run", plan.partialTaskId)
        assertEquals(emptyList(), plan.coveredTaskIds)
        val sent = assertNotNull(plan.request.fit(window)).messages
        assertTrue(sent.any { it.content == "the long job" })
        assertEquals(5, sent.count { it.role == Role.TOOL })
        assertTrue(sent.none { it.content.startsWith("z") })
    }

    @Test
    fun theSummaryRequestOfTheRunningTaskStartsWithItsMessageAndCoversOnlyRoundsInOrder() {
        val history = turn("t0", "x".repeat(40_000)) + user("run", "the long job") +
            (1..4).flatMap { round("run", it, "r".repeat(20_000)) }
        val plan = assertNotNull(planOf(ContextAssembler.capture(history, "run"), 100_000))

        assertEquals(listOf("t0"), plan.coveredTaskIds)
        assertEquals("run", plan.partialTaskId)
        val last = plan.partialLastEventId
        assertTrue(last in setOf("res-run-1", "res-run-2", "res-run-3"), last)
        val sent = assertNotNull(plan.request.fit(100_000)).messages.map { it.content }
        assertEquals(1, sent.count { it == "the long job" })
        assertTrue(sent.indexOf("the long job") > sent.indexOfFirst { it.startsWith("x") })
    }

    @Test
    fun aTurnThatAloneIsTooBigIsCutBetweenTwoRoundsAndTheRestIsSummarizedNext() {
        val history = listOf(user("big", "huge job")) + (1..16).flatMap { round("big", it, "d".repeat(8_000)) } +
            answer("big", "finally") + finished("big") + user("now", "go")
        val request = ContextAssembler.capture(history, "now")
        val first = assertNotNull(planOf(request))

        assertEquals(emptyList(), first.coveredTaskIds)
        assertEquals("big", first.partialTaskId)
        val cutAt = first.partialLastEventId!!.removePrefix("res-big-").toInt()
        assertTrue(cutAt in 1..15, "$cutAt")
        val sent = assertNotNull(first.request.fit(window)).messages
        assertEquals(cutAt, sent.count { it.role == Role.TOOL })
        assertTrue(sent.any { it.content == "huge job" })
        assertTrue(sent.none { it.content == "finally" })

        // The next summary starts after the cut and ends with the answer; the turn is covered whole then.
        request.applyCompaction(compacted("c1", "S1", first.coveredTaskIds, first.partialTaskId, first.partialLastEventId, by = "now"))
        val second = assertNotNull(request.planCompaction(window, instruction))
        val remaining = assertNotNull(second.request.fit(window)).messages
        assertEquals(16 - cutAt, remaining.count { it.role == Role.TOOL })
        assertTrue(remaining.any { it.content == "finally" })
        assertEquals(listOf("big"), second.coveredTaskIds)
        assertNull(second.partialTaskId)
    }

    @Test
    fun nothingIsCoveredWhenNotEvenOneRoundOfTheOldestTurnFits() {
        val history = listOf(user("big", "huge job")) + round("big", 1, "d".repeat(120_000)) + round("big", 2, "d".repeat(120_000)) +
            answer("big", "finally") + finished("big") + user("now", "go")
        assertNull(planOf(ContextAssembler.capture(history, "now")))
    }

    @Test
    fun aLaterSummaryCoversTheEarlierOneAndWhatItCoveredStaysCovered() {
        val history = (1..8).flatMap { turn("t$it", "x".repeat(5_000) + it) } + user("now", "go")
        val request = ContextAssembler.capture(history, "now")
        val first = assertNotNull(planOf(request))
        request.applyCompaction(compacted("c1", "S1", first.coveredTaskIds, by = "now"))
        assertEquals((1..5).map { "t$it" }, first.coveredTaskIds)

        // Newer turns come in; the next plan holds the old summary and covers more, not less.
        val more = history.dropLast(1) + (9..12).flatMap { turn("t$it", "y".repeat(5_000) + it) } + user("now2", "go on")
        val later = ContextAssembler.capture(more + compacted("c1", "S1", first.coveredTaskIds, by = "now"), "now2")
        val plan = assertNotNull(later.planCompaction(window, Compaction.instruction(3_200, hasEarlierSummary = true)))
        assertEquals((1..9).map { "t$it" }, plan.coveredTaskIds)
        val sent = assertNotNull(plan.request.fit(window)).messages
        assertTrue(sent[1].content.endsWith("S1"), sent[1].content)
    }

    @Test
    fun picturesCountTowardTheSizeOfAUnitSoOlderTurnsAreCovered() {
        // 1568 by 1176 is 56 * 42 = 2,352 tokens a picture: eight of them pass the threshold (16,000) with almost no text.
        val bytes = HashMap<String, ByteArray>()
        val history = (1..8).flatMap { i ->
            val image = AttachmentImage("blob$i", "sha$i", 100, 1_568, 1_176)
            bytes["blob$i"] = ByteArray(100)
            listOf<TaskEvent>(
                TaskEvent.UserMessage("u-t$i", "t$i", n++.toLong(), Origin.User, "look $i", attachments = listOf(Attachment("a/$i.jpg", "image/jpeg", 9_999, image))),
                answer("t$i", "seen $i"),
                finished("t$i"),
            )
        } + user("now", "go")
        val request = ContextAssembler.capture(history, "now", images = bytes)
        assertTrue(request.estimate() > ContextBudget.threshold(window), "${request.estimate()}")

        val plan = assertNotNull(request.planCompaction(window, instruction))
        // The newest picture alone is about 2,400 tokens, under the 3,800 kept; two are not.
        assertEquals((1..7).map { "t$it" }, plan.coveredTaskIds)
    }

    @Test
    fun theReasoningOfRunningRoundsCountsWhenTheRequestHasTools() {
        val tools = listOf(ToolDefinition("lookup", "Look something up", kotlinx.serialization.json.JsonObject(emptyMap())))
        val request = ContextAssembler.capture(listOf(user("run", "the job")), "run").copy(tools = tools)
        for (i in 1..4) {
            val (asked, result) = round("run", i, "short")
            request.append(asked as TaskEvent.ToolCallRequested, Reasoning("r".repeat(20_000)))
            request.append(result as TaskEvent.ToolResult)
        }
        assertTrue(request.estimate() > ContextBudget.threshold(window), "${request.estimate()}")

        val plan = assertNotNull(request.planCompaction(window, instruction))
        assertEquals("run", plan.partialTaskId)
        assertEquals("res-run-3", plan.partialLastEventId)
        assertTrue(plan.coveredTaskIds.isEmpty())

        // Without tools the reasoning is not sent, and the same rounds are small: nothing to cover.
        assertNull(request.copy(tools = emptyList()).planCompaction(window, instruction))
    }
}
