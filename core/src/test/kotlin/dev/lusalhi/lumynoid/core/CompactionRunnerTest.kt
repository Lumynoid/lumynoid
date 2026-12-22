package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CHAT = "chat-1"

/** A log of JSON events that outlives any runner, with the task rows a restart reads (AD-4, AD-22). */
private class CompactionLog : EventRepository {
    private class Row(val request: TaskRequest, val workspaceId: String?, val maxLlmCalls: Int?, val kind: TaskKind?)

    private val rows = linkedMapOf<String, Row>()
    val state = MutableStateFlow<List<String>>(emptyList())
    var frozen = false

    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
        rows[taskId] = Row(request, workspaceId, maxLlmCalls, kind)
        return true
    }

    /** Throws, without storing, for the events it returns true for. */
    var failAppend: (TaskEvent) -> Boolean = { false }

    override suspend fun append(conversationId: String, event: TaskEvent) {
        if (failAppend(event)) throw java.io.IOException("the store refused ${event.id}")
        if (!frozen) state.value += TaskEventJson.encode(event)
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> = state.map { all -> all.map(TaskEventJson::decode) }

    override suspend fun history(conversationId: String): List<TaskEvent> = events()

    override suspend fun unfinishedTasks(): List<UnfinishedTask> = rows.mapNotNull { (taskId, row) ->
        val last = events().lastOrNull { it.taskId == taskId }
        if (last != null && !last.needsRecovery) null
        else UnfinishedTask(taskId, row.request.conversationId, row.request.origin, row.workspaceId, row.maxLlmCalls, row.kind)
    }

    fun events(): List<TaskEvent> = state.value.map(TaskEventJson::decode)

    inline fun <reified T : TaskEvent> all(): List<T> = events().filterIsInstance<T>()

    fun seed(vararg events: TaskEvent) {
        state.value += events.map(TaskEventJson::encode)
    }
}

private fun LlmRequest.isSummaryRequest() = messages.last().content.contains("asks you to summarize")

/** A model with a 32,000-token window that answers summary requests and ordinary ones by two scripts. */
private class SummaryModel(var window: Int = 32_000) : LlmPort {
    val requests = mutableListOf<LlmRequest>()
    val summaries get() = requests.filter { it.isSummaryRequest() }
    val real get() = requests.filterNot { it.isSummaryRequest() }

    var summary: (LlmRequest) -> Flow<LlmChunk> = { flowOf(LlmChunk.TextDelta("SUMMARY TEXT"), LlmChunk.Done()) }
    var reply: (LlmRequest, Int) -> Flow<LlmChunk> = { _, _ -> flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done()) }

    private val ref = ModelRef("p", "m")

    override suspend fun limits() = ActiveLimits(ref, window)

    override fun stream(request: LlmRequest): Flow<LlmChunk> {
        requests += request
        return if (request.isSummaryRequest()) summary(request) else reply(request, real.size)
    }

    override fun stream(request: ContextRequest): Flow<LlmChunk> {
        val limit = request.taskLimits[ref]?.let { minOf(it, window) } ?: window
        return request.fit(limit)?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
    }
}

private class Lookup(
    private val output: String,
    private val risk: RiskAssessment = RiskAssessment.READ_ONLY,
    override val name: String = "web_fixture_lookup",
) : Tool {
    override val description = "Look something up"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.NONE
    override fun assess(args: JsonObject) = risk
    override fun describe(args: JsonObject) = UiText("card.fixture.lookup")
    override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome(output, succeeded = true)
}

private class Numbered(private val prefix: String = "id") : IdGenerator {
    private var n = 0
    override fun next() = "$prefix-${n++}"
}

@OptIn(ExperimentalCoroutinesApi::class)
class CompactionRunnerTest {
    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private fun runner(
        model: LlmPort,
        log: CompactionLog,
        scope: CoroutineScope,
        tools: List<Tool> = emptyList(),
        maxCalls: Int = 256,
        instructions: String? = null,
        ids: IdGenerator = Numbered(),
    ) = TaskRunner(
        model, log, scope, Clock { 5L }, ids, tools = ToolRegistry(listOf(ToolProvider { tools })),
        maxLlmCalls = { maxCalls },
        resolveWorkspace = { if (instructions == null) ConversationWorkspace.Plain else ConversationWorkspace.Project("ws-1", "proj-1") },
        instructionsForWorkspace = { instructions },
    )

    /** `count` ended turns of about 1,260 tokens each, `old1`, `old2` and so on. */
    private fun seedTurns(log: CompactionLog, count: Int, chars: Int = 5_000, from: Int = 1) {
        for (i in from until from + count) {
            log.seed(
                TaskEvent.UserMessage("old$i-u", "old$i", 0L, Origin.User, "q$i " + "x".repeat(chars)),
                TaskEvent.AssistantMessage("old$i-a", "old$i", 0L, "ok $i"),
                TaskEvent.TaskFinished("old$i-end", "old$i", 0L),
            )
        }
    }

    private fun users(request: LlmRequest) = request.messages.filter { it.role == Role.USER }.map { it.content }

    @Test
    fun aChatPastTheThresholdIsSummarizedBeforeTheNextRequestAndEveryEventStays() = runnerTest { scope ->
        val log = CompactionLog()
        seedTurns(log, 16)
        val before = log.events()
        val model = SummaryModel()
        val liveDuringSummary = mutableListOf<LiveAnswer?>()
        lateinit var runner: TaskRunner
        model.summary = {
            flow {
                emit(LlmChunk.TextDelta("SUMMARY TEXT"))
                liveDuringSummary += runner.live.value
                emit(LlmChunk.Done())
            }
        }
        runner = runner(model, log, scope)
        val id = runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals(2, model.requests.size)
        val summaryRequest = model.summaries.single()
        assertEquals(ToolChoice.NONE, summaryRequest.toolChoice)
        assertEquals(ContextBudget.summaryTokens(32_000), summaryRequest.maxOutputTokens)
        assertNull(model.real.single().maxOutputTokens)
        assertTrue("go" !in users(summaryRequest))
        // The newest turns up to 16 % stay: three of them. Everything older is sent to the summarizer.
        assertEquals((1..13).map { "q$it " + "x".repeat(5_000) }, users(summaryRequest).filter { it.startsWith("q") })

        val event = log.all<TaskEvent.ContextCompacted>().single()
        assertEquals(id, event.taskId)
        assertEquals((1..13).map { "old$it" }, event.coveredTaskIds)
        assertNull(event.partialTaskId)
        assertEquals("SUMMARY TEXT", event.summary)
        assertTrue(event.estimateBefore > 16_000 && event.estimateAfter < event.estimateBefore, "${event.estimateBefore} -> ${event.estimateAfter}")

        val request = model.real.single()
        val summary = request.messages[1]
        assertEquals(Role.USER, summary.role)
        assertTrue(summary.content.startsWith(APP_MESSAGE_LABEL) && summary.content.endsWith("SUMMARY TEXT"))
        assertEquals(listOf("q14", "q15", "q16", "go"), users(request).drop(1).map { it.take(3) })
        // The text of a summary reaches no one: not the chat, and no answer is made of it.
        assertEquals(listOf<LiveAnswer?>(null), liveDuringSummary)
        assertEquals("done", log.all<TaskEvent.AssistantMessage>().single { it.taskId == id }.text)
        // The summary calls count: two calls, both with a usage line, before the task's end.
        assertEquals(listOf(1, 2), log.all<TaskEvent.LlmUsage>().map { it.callNumber })
        // Every original event is still in the log.
        assertTrue(log.events().containsAll(before))
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun belowTheThresholdNoSummaryIsAsked() = runnerTest { scope ->
        val log = CompactionLog()
        seedTurns(log, 8)
        val model = SummaryModel()
        runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals(1, model.requests.size)
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
    }

    @Test
    fun aLaterTaskCarriesTheStoredSummaryAndNoneOfWhatItCoversThenTheNextOneCoversTheFirst() = runnerTest { scope ->
        val log = CompactionLog()
        seedTurns(log, 16)
        val model = SummaryModel()
        model.summary = { request ->
            flowOf(LlmChunk.TextDelta(if ("SUMMARY ONE" in request.messages.joinToString { it.content }) "SUMMARY TWO" else "SUMMARY ONE"), LlmChunk.Done())
        }
        val runner = runner(model, log, scope)
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        val first = log.all<TaskEvent.ContextCompacted>().single()

        // A small message does not grow the context by 10 % of the window, so nothing is summarized again, and the request has the summary.
        runner.submit(TaskRequest(Origin.User, CHAT, "and now"))
        advanceUntilIdle()
        assertEquals(1, model.summaries.size)
        val later = model.real.last()
        assertTrue(later.messages[1].content.endsWith("SUMMARY ONE"))
        assertTrue(users(later).none { it.startsWith("q1 ") || it.startsWith("q13 ") })
        assertTrue(users(later).any { it.startsWith("q14 ") })

        // A big message does: the second summary covers the first one and what it covered, and only it reaches the model.
        runner.submit(TaskRequest(Origin.User, CHAT, "w".repeat(60_000)))
        advanceUntilIdle()
        assertEquals(2, model.summaries.size)
        val second = log.all<TaskEvent.ContextCompacted>().last()
        assertEquals("SUMMARY TWO", second.summary)
        assertTrue(second.coveredTaskIds.containsAll(first.coveredTaskIds))
        assertTrue(second.coveredTaskIds.size > first.coveredTaskIds.size)
        assertTrue("SUMMARY ONE" in model.summaries.last().messages.joinToString { it.content })
        val last = model.real.last()
        assertEquals(1, last.messages.count { it.content.contains("SUMMARY") })
        assertTrue(last.messages[1].content.endsWith("SUMMARY TWO"))
    }

    @Test
    fun aFailedSummaryNeverFailsTheTaskAndIsNotTriedAgainUntilTheContextGrew() = runnerTest { scope ->
        val log = CompactionLog()
        seedTurns(log, 16)
        val model = SummaryModel()
        model.summary = { flowOf(LlmChunk.Failed(LlmError.Server)) }
        val runner = runner(model, log, scope)
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertIs<TaskEvent.TaskFinished>(log.events().last())
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertEquals(1, model.summaries.size)
        // The request that followed is the ordinary one, which still holds the whole chat in a window this size.
        assertEquals(1, model.real.size)

        runner.submit(TaskRequest(Origin.User, CHAT, "again"))
        advanceUntilIdle()
        assertEquals(1, model.summaries.size)

        runner.submit(TaskRequest(Origin.User, CHAT, "w".repeat(60_000)))
        advanceUntilIdle()
        assertEquals(2, model.summaries.size)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aBlankSummaryOrOneNotSmallerThanWhatItCoversIsRefusedAndNothingIsRecorded() = runnerTest { scope ->
        val blank = CompactionLog().also { seedTurns(it, 16) }
        val model = SummaryModel().apply { summary = { flowOf(LlmChunk.TextDelta("  \n"), LlmChunk.Done()) } }
        runner(model, blank, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertTrue(blank.all<TaskEvent.ContextCompacted>().isEmpty())
        assertIs<TaskEvent.TaskFinished>(blank.events().last())

        // A window of 2,048 tokens: the pinned rules push the chat over its threshold, and a few small turns are all there is to cover.
        val tiny = CompactionLog()
        seedTurns(tiny, 8, chars = 100)
        val small = SummaryModel(window = 2_048).apply { summary = { flowOf(LlmChunk.TextDelta("s".repeat(800)), LlmChunk.Done()) } }
        runner(small, tiny, scope, instructions = "r".repeat(2_400)).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertEquals(1, small.summaries.size)
        assertTrue(tiny.all<TaskEvent.ContextCompacted>().isEmpty())
        assertIs<TaskEvent.TaskFinished>(tiny.events().last())
    }

    @Test
    fun aSummaryOverItsLimitOrCutOffIsKeptUpToTheLimitWithANote() = runnerTest { scope ->
        // The limit is min(O, 10 % of W) = 3,200 tokens for a window of 32,000.
        for ((reply, truncated) in listOf("s".repeat(40_000) to false, "short summary" to true)) {
            val log = CompactionLog().also { seedTurns(it, 16) }
            val model = SummaryModel().apply { summary = { flowOf(LlmChunk.TextDelta(reply), LlmChunk.Done(truncated)) } }
            runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
            advanceUntilIdle()

            val summary = log.all<TaskEvent.ContextCompacted>().single().summary
            assertTrue(summary.endsWith(Compaction.CUT_NOTE), summary.takeLast(80))
            assertTrue(summary.length <= 3_200 * 4 + Compaction.CUT_NOTE.length)
            assertEquals(1, summary.windowed(Compaction.CUT_NOTE.length).count { it == Compaction.CUT_NOTE })
        }
    }

    @Test
    fun noSummaryIsAskedWithOneCallLeftAndOneIsAskedWithTwo() = runnerTest { scope ->
        val one = CompactionLog().also { seedTurns(it, 16) }
        val oneModel = SummaryModel()
        runner(oneModel, one, scope, maxCalls = 1).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertTrue(oneModel.summaries.isEmpty())
        assertIs<TaskEvent.TaskFinished>(one.events().last())

        val two = CompactionLog().also { seedTurns(it, 16) }
        val twoModel = SummaryModel()
        runner(twoModel, two, scope, maxCalls = 2).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertEquals(1, twoModel.summaries.size)
        assertEquals(1, twoModel.real.size)
        assertIs<TaskEvent.TaskFinished>(two.events().last())
        assertEquals(2, two.all<TaskEvent.LlmUsage>().size)
    }

    @Test
    fun aRefusalAsTooLongGetsOneCompactionAndOneMoreRequest() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 6) }
        val model = SummaryModel()
        model.reply = { _, count ->
            if (count == 1) flowOf(LlmChunk.Failed(LlmError.ContextOverflow(null))) else flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        }
        runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        // Under the threshold, so only the refusal asks for a summary; the request is then sent once more with it.
        assertEquals(listOf(false, true, false), model.requests.map { it.isSummaryRequest() })
        assertTrue(model.real.last().messages[1].content.endsWith("SUMMARY TEXT"))
        assertIs<TaskEvent.TaskFinished>(log.events().last())

        // Refused again: the task fails, and no second summary is asked.
        val again = CompactionLog().also { seedTurns(it, 6) }
        val refusing = SummaryModel().apply { reply = { _, _ -> flowOf(LlmChunk.Failed(LlmError.ContextOverflow(null))) } }
        runner(refusing, again, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertEquals(1, refusing.summaries.size)
        assertEquals(2, refusing.real.size)
        assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, assertIs<TaskEvent.TaskFailed>(again.events().last()).reason)
    }

    @Test
    fun aRefusalWithNothingToCoverFailsTheTaskWithoutASummary() = runnerTest { scope ->
        for (error in listOf(LlmError.ContextOverflow(null), LlmError.ContextLimitExceeded)) {
            val log = CompactionLog().also { seedTurns(it, 1) }
            val model = SummaryModel().apply { reply = { _, _ -> flowOf(LlmChunk.Failed(error)) } }
            runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
            advanceUntilIdle()

            assertEquals(1, model.requests.size)
            assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, assertIs<TaskEvent.TaskFailed>(log.events().last()).reason)
        }
    }

    @Test
    fun aLongRunningTaskCoversItsOlderRoundsAndGoesOnToAnAnswer() = runnerTest { scope ->
        val log = CompactionLog()
        val model = SummaryModel()
        model.reply = { _, count ->
            if (count <= 12) flowOf(LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("all done"), LlmChunk.Done())
        }
        val runner = runner(model, log, scope, tools = listOf(Lookup("r".repeat(12_000))))
        val id = runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertIs<TaskEvent.TaskFinished>(log.events().last())
        assertEquals("all done", log.all<TaskEvent.AssistantMessage>().single().text)
        val events = log.all<TaskEvent.ContextCompacted>()
        assertTrue(events.isNotEmpty())
        val first = events.first()
        assertEquals(id, first.taskId)
        assertEquals(id, first.partialTaskId)
        assertTrue(first.coveredTaskIds.isEmpty())
        // The running task's own message and its newest round stay word for word in the request that follows.
        val after = model.real[model.requests.indexOfFirst { it.isSummaryRequest() }]
        assertTrue("go" in users(after))
        assertEquals(after.messages.flatMap { it.toolCalls }.map { it.id }, after.messages.mapNotNull { it.toolCallId })
        assertTrue(after.messages.count { it.role == Role.TOOL } in 1..3, "${after.messages.count { it.role == Role.TOOL }}")
        assertTrue(model.real.last().messages.count { it.role == Role.TOOL } < 12)
        // All 12 rounds are still in the log.
        assertEquals(12, log.all<TaskEvent.ToolResult>().size)
    }

    @Test
    fun aStopDuringASummaryEndsTheTaskCancelledAndRecordsNoSummary() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 16) }
        val model = SummaryModel()
        val waiting = CompletableDeferred<Unit>()
        model.summary = { flow { waiting.await(); emit(LlmChunk.TextDelta("SUMMARY TEXT")); emit(LlmChunk.Done()) } }
        val runner = runner(model, log, scope)
        val id = runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        runCurrent()
        assertEquals(1, model.summaries.size)
        runner.cancel(id)
        advanceUntilIdle()

        assertIs<TaskEvent.TaskCancelled>(log.events().last())
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertTrue(model.real.isEmpty())
    }

    @Test
    fun aTaskThatWaitsForACardIsNotCoveredWhenAnotherTaskOfTheChatCompacts() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 16) }
        val model = SummaryModel()
        model.reply = { request, _ ->
            if (users(request).last() == "needs card" && request.messages.last().role != Role.TOOL) {
                flowOf(LlmChunk.ToolCallDelta(0, "shell_fixture_change", "{}"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        val runner = runner(model, log, scope, tools = listOf(Lookup("changed", RiskAssessment.DESTRUCTIVE, "shell_fixture_change")))
        val waiting = runner.submit(TaskRequest(Origin.User, CHAT, "needs card"))
        runCurrent()
        val approval = log.all<TaskEvent.ApprovalRequested>().single().approval
        val first = log.all<TaskEvent.ContextCompacted>().single()
        assertFalse(waiting in first.coveredTaskIds)

        // The chat grows by turns that ended meanwhile.
        seedTurns(log, 12, from = 100)
        val other = runner.submit(TaskRequest(Origin.User, CHAT, "ping"))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(log.events().last { it.taskId == other })
        val second = log.all<TaskEvent.ContextCompacted>().single { it.taskId == other }
        assertFalse(waiting in second.coveredTaskIds)
        assertTrue(second.coveredTaskIds.containsAll(first.coveredTaskIds))

        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertIs<TaskEvent.TaskFinished>(log.events().last { it.taskId == waiting })

        // The task that waited is a turn of the chat like any other now, and no summary names it.
        runner.submit(TaskRequest(Origin.User, CHAT, "after"))
        advanceUntilIdle()
        assertTrue("needs card" in users(model.real.last()))
    }

    /**
     * A task of six rounds that compacts before its sixth request and then waits for a card. The request that follows the card, and
     * how many summaries were asked, with or without a restart between.
     */
    private suspend fun TestScope.cardAfterCompaction(restart: Boolean): Pair<List<LlmMessage>, Int> {
        val log = CompactionLog()
        val model = SummaryModel()
        model.reply = { _, count ->
            when {
                count <= 5 -> flowOf(LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
                count == 6 -> flowOf(LlmChunk.ToolCallDelta(0, "shell_fixture_change", "{}"), LlmChunk.Done())
                else -> flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        val tools = listOf(Lookup("r".repeat(14_000)), Lookup("changed", RiskAssessment.DESTRUCTIVE, "shell_fixture_change"))
        val first = Job()
        val runner = runner(model, log, CoroutineScope(StandardTestDispatcher(testScheduler) + first), tools, ids = Numbered("a"))
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        runCurrent()
        val event = log.all<TaskEvent.ContextCompacted>().single()
        assertEquals("go", log.all<TaskEvent.UserMessage>().single().text)
        assertNotNull(event.partialLastEventId)
        val approval = log.all<TaskEvent.ApprovalRequested>().single().approval
        assertEquals(1, model.summaries.size)
        if (!restart) {
            assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        } else {
            // A dead process writes nothing; a new one rebuilds the card from the log alone (AD-22).
            log.frozen = true
            first.cancel()
            runCurrent()
            log.frozen = false
            val second = Job()
            val restarted = runner(model, log, CoroutineScope(StandardTestDispatcher(testScheduler) + second), tools, ids = Numbered("b"))
            restarted.awaitRecovery()
            runCurrent()
            assertTrue(restarted.resolve(restarted.pendingApprovals.value.values.single().event.approval.id, ApprovalDecision.APPROVE))
            runCurrent()
            second.cancel()
        }
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(log.events().last())
        first.cancel()
        return model.real.last().messages to model.summaries.size
    }

    @Test
    fun aCardAnsweredAfterARestartGetsTheSameSummaryAndKeptUnitsAsWithoutOne() = runTest {
        val (plain, plainSummaries) = cardAfterCompaction(restart = false)
        val (restarted, restartedSummaries) = cardAfterCompaction(restart = true)

        assertEquals(1, plainSummaries)
        assertEquals(1, restartedSummaries)
        assertEquals(plain, restarted)
        assertTrue(plain[1].content.endsWith("SUMMARY TEXT"))
        // The kept units are the running message and the newest rounds, then the call of the card and its result.
        assertEquals(Role.TOOL, plain.last().role)
        assertTrue(plain.count { it.role == Role.TOOL } in 2..3)
    }

    @Test
    fun theToolCallsAndTheProviderSwitchOfASummaryReplyAreIgnored() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 16) }
        val model = SummaryModel()
        model.summary = {
            flowOf(
                LlmChunk.Routed("p2", "backup", ProviderSwitch("Primary", "Backup", ProviderSwitchReason.RATE_LIMITED)),
                LlmChunk.TextDelta("SUMMARY TEXT"),
                LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"),
                LlmChunk.Done(),
            )
        }
        val runner = runner(model, log, scope, tools = listOf(Lookup("never run")))
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals("SUMMARY TEXT", log.all<TaskEvent.ContextCompacted>().single().summary)
        assertTrue(log.all<TaskEvent.ProviderSwitched>().isEmpty())
        assertTrue(log.all<TaskEvent.ToolCallRequested>().isEmpty())
        assertTrue(log.all<TaskEvent.ToolResult>().isEmpty())
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun noSummaryIsAskedForTheReplyAfterADeclinedCardWhateverTheContextSize() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 14) }
        // A window big enough that the chat is under its threshold when the card is asked; it shrinks while the card waits.
        val model = SummaryModel(window = 200_000)
        model.reply = { _, count ->
            if (count == 1) flowOf(LlmChunk.ToolCallDelta(0, "shell_fixture_change", "{}"), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("understood"), LlmChunk.Done())
        }
        val runner = runner(model, log, scope, tools = listOf(Lookup("changed", RiskAssessment.DESTRUCTIVE, "shell_fixture_change")))
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        runCurrent()
        val approval = log.all<TaskEvent.ApprovalRequested>().single().approval
        model.window = 32_000

        assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()

        assertTrue(model.summaries.isEmpty())
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertEquals(2, model.real.size)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    private fun covered(request: LlmRequest) = users(request).filter { it.startsWith("q") }.map { "old" + it.substringBefore(' ').drop(1) }

    @Test
    fun anOlderPartLargerThanTheRequestTakesTwoSummariesAtOneCrossingAndNeverAThird() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 40) }
        val model = SummaryModel()
        model.summary = { request ->
            val second = request.messages.any { it.content.endsWith("SUMMARY ONE") }
            flowOf(LlmChunk.TextDelta(if (second) "SUMMARY TWO" else "SUMMARY ONE"), LlmChunk.Done())
        }
        runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals(2, model.summaries.size)
        val (first, second) = log.all<TaskEvent.ContextCompacted>()
        assertEquals(covered(model.summaries[0]), first.coveredTaskIds)
        assertTrue(first.coveredTaskIds.size in 10..39)
        // The second one is for the rest: it holds the first summary and only turns the first did not cover.
        assertTrue(model.summaries[1].messages.any { it.content.endsWith("SUMMARY ONE") })
        assertTrue(covered(model.summaries[1]).none { it in first.coveredTaskIds })
        assertEquals(first.coveredTaskIds + covered(model.summaries[1]), second.coveredTaskIds)
        // No third request, though the context may still be over the threshold: the task goes on to its answer.
        assertEquals(1, model.real.size)
        assertTrue(model.real.single().messages[1].content.endsWith("SUMMARY TWO"))
        assertEquals("done", log.all<TaskEvent.AssistantMessage>().last().text)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aSummaryRefusedAsTooLongLowersTheLimitAndTheSecondRequestCoversOnlyWhatItHolds() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 30) }
        val model = SummaryModel()
        var asked = 0
        model.summary = {
            if (asked++ == 0) {
                flowOf(LlmChunk.LimitLearned("p", "m", 16_000, saved = false), LlmChunk.Failed(LlmError.ContextOverflow(16_000)))
            } else {
                flowOf(LlmChunk.TextDelta("SUMMARY TEXT"), LlmChunk.Done())
            }
        }
        runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals(2, model.summaries.size)
        val (refused, answered) = model.summaries.map { covered(it).size }
        assertTrue(answered in 1 until refused, "$refused then $answered")
        val event = log.all<TaskEvent.ContextCompacted>().single()
        // Only what the second request held is covered.
        assertEquals(covered(model.summaries[1]), event.coveredTaskIds)
        assertEquals(1, log.all<TaskEvent.ContextLimitAdjusted>().size)
        assertEquals(1, model.real.size)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aSwitchToAModelTheChatDoesNotFitIsSummarizedAtOnceAndNotAgainForASmallMessage() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 110) }
        val model = SummaryModel(window = 200_000)
        val runner = runner(model, log, scope)
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()
        assertEquals(1, model.summaries.size)
        val kept = log.all<TaskEvent.ContextCompacted>().single().estimateAfter
        assertTrue(kept > ContextBudget.requestTokens(32_000), "$kept")

        // The context grew by almost nothing since that summary, but it does not fit the model the user switched to.
        model.window = 32_000
        runner.submit(TaskRequest(Origin.User, CHAT, "after the switch"))
        advanceUntilIdle()
        val asked = model.summaries.size
        assertTrue(asked in 2..3, "$asked")
        // Every older turn is either covered by the summary or still there word for word: none was dropped.
        val covered = log.all<TaskEvent.ContextCompacted>().last().coveredTaskIds.toSet()
        val sent = users(model.real.last()).filter { it.startsWith("q") }.map { "old" + it.drop(1).substringBefore(' ') }
        assertEquals((1..110).map { "old$it" }.toSet(), covered + sent)

        runner.submit(TaskRequest(Origin.User, CHAT, "small"))
        advanceUntilIdle()
        assertEquals(asked, model.summaries.size)
    }

    @Test
    fun aFailedSummaryAfterASwitchStillWaitsAlthoughTheChatDoesNotFit() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 110) }
        val model = SummaryModel(window = 200_000)
        val runner = runner(model, log, scope)
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        model.window = 32_000
        model.summary = { flowOf(LlmChunk.Failed(LlmError.Server)) }
        runner.submit(TaskRequest(Origin.User, CHAT, "after the switch"))
        advanceUntilIdle()
        runner.submit(TaskRequest(Origin.User, CHAT, "small"))
        advanceUntilIdle()

        // One that worked, one that failed, and none for the small message.
        assertEquals(2, model.summaries.size)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun twoSummariesRefusedAsTooLongAreNotTriedAgainUntilTheContextGrew() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 30) }
        val model = SummaryModel()
        var size = 32_000
        model.summary = {
            size -= 4_000
            flowOf(LlmChunk.LimitLearned("p", "m", size, saved = false), LlmChunk.Failed(LlmError.ContextOverflow(size)))
        }
        model.reply = { _, count ->
            if (count <= 3) flowOf(LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        }
        runner(model, log, scope, tools = listOf(Lookup("found"))).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        // Two at the first crossing, and none before the three small rounds that follow.
        assertEquals(2, model.summaries.size)
        assertEquals(4, model.real.size)
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aTaskAtItsCallLimitGetsItsBestAnswerWithoutASummaryRequest() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 14) }
        val model = SummaryModel(window = 200_000)
        model.reply = { _, count ->
            if (count == 1) {
                // The window shrinks after the first reply, so the chat is over the threshold at the call limit.
                model.window = 32_000
                flowOf(LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.TextDelta("best answer"), LlmChunk.Done())
            }
        }
        runner(model, log, scope, tools = listOf(Lookup("found")), maxCalls = 1).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertTrue(model.summaries.isEmpty())
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertEquals(2, model.real.size)
        assertEquals(1, log.all<TaskEvent.BudgetReached>().size)
        assertEquals("best answer", log.all<TaskEvent.AssistantMessage>().last().text)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aLearnedSizeLowerThanTheModelsLimitStartsASummaryAtTheLowerWindowsThreshold() = runnerTest { scope ->
        // 14 turns are about 17,600 tokens: under the threshold of a 200,000 window (126,272), over that of 32,000 (16,000).
        val log = CompactionLog().also { seedTurns(it, 14) }
        val model = SummaryModel(window = 200_000)
        model.reply = { _, count ->
            if (count == 1) {
                flowOf(LlmChunk.LimitLearned("p", "m", 32_000, saved = false), LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        runner(model, log, scope, tools = listOf(Lookup("found"))).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        // The first request is not preceded by a summary; the second is, because the task now knows the model takes 32,000.
        assertEquals(listOf(false, true, false), model.requests.map { it.isSummaryRequest() })
        assertEquals(1, log.all<TaskEvent.ContextCompacted>().size)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    /** A turn of `rounds` rounds after a user message of `userTokens` tokens, ended with an answer. */
    private fun seedBigTurn(log: CompactionLog, userTokens: Int, rounds: Int, roundChars: Int) {
        log.seed(TaskEvent.UserMessage("big-u", "big", 0L, Origin.User, "u".repeat(userTokens * 4)))
        for (i in 1..rounds) {
            val call = ToolCall("big-c$i", "web_fixture_lookup", "{}")
            log.seed(
                TaskEvent.ToolCallRequested("big-req-$i", "big", 0L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup")))),
                TaskEvent.ToolResult("big-res-$i", "big", 0L, call.id, ToolOutcome("d".repeat(roundChars))),
            )
        }
        log.seed(TaskEvent.AssistantMessage("big-a", "big", 0L, "finally"), TaskEvent.TaskFinished("big-end", "big", 0L))
    }

    @Test
    fun aSummaryThatMakesTheContextGrowIsRefusedEvenWhenItIsSmallerThanWhatItCoversInRounds() = runnerTest { scope ->
        // One turn is over the whole request: its message is 22,000 tokens and it stays, so a cut covers only a round or two.
        val log = CompactionLog().also { seedBigTurn(it, userTokens = 22_000, rounds = 12, roundChars = 2_400) }
        val model = SummaryModel()
        model.summary = { flowOf(LlmChunk.TextDelta("s".repeat(12_400)), LlmChunk.Done()) }
        runner(model, log, scope).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertEquals(1, model.summaries.size)
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }

    @Test
    fun aSummaryThatFailsByAnExceptionStartsTheSameWaitAsAFailedOne() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 16) }
        var refused = false
        log.failAppend = { event -> (event is TaskEvent.ContextCompacted && !refused).also { if (it) refused = true } }
        val model = SummaryModel()
        val runner = runner(model, log, scope)
        runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        assertTrue(refused)
        assertEquals(1, model.summaries.size)
        assertTrue(log.all<TaskEvent.ContextCompacted>().isEmpty())
        assertEquals("done", log.all<TaskEvent.AssistantMessage>().last().text)
        assertIs<TaskEvent.TaskFinished>(log.events().last())

        // A small round after it does not ask again; the context has not grown by 10 % of the window.
        runner.submit(TaskRequest(Origin.User, CHAT, "and again"))
        advanceUntilIdle()
        assertEquals(1, model.summaries.size)
        assertEquals(2, model.real.size)
    }

    @Test
    fun aStopDuringASummaryStartsNoWait() = runnerTest { scope ->
        val log = CompactionLog().also { seedTurns(it, 16) }
        val model = SummaryModel()
        val never = CompletableDeferred<Unit>()
        var asked = 0
        model.summary = {
            if (asked++ == 0) flow { never.await(); emit(LlmChunk.Done()) }
            else flowOf(LlmChunk.TextDelta("SUMMARY TEXT"), LlmChunk.Done())
        }
        val runner = runner(model, log, scope)
        val first = runner.submit(TaskRequest(Origin.User, CHAT, "go"))
        runCurrent()
        runner.cancel(first)
        advanceUntilIdle()

        runner.submit(TaskRequest(Origin.User, CHAT, "again"))
        advanceUntilIdle()
        assertEquals(2, model.summaries.size)
        assertEquals(1, log.all<TaskEvent.ContextCompacted>().size)
    }

    @Test
    fun aRequestNoModelFitsGetsOneForcedSummaryAndIsSentOnceMore() = runnerTest { scope ->
        val log = CompactionLog()
        // The window is large for the first seven rounds, then 32,000: seven results of 15,000 characters are over what one request holds.
        val model = SummaryModel(window = 200_000)
        model.reply = { _, count ->
            if (count <= 7) {
                if (count == 7) model.window = 32_000
                flowOf(LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.TextDelta("all done"), LlmChunk.Done())
            }
        }
        var asked = 0
        model.summary = {
            if (asked++ == 0) flowOf(LlmChunk.Failed(LlmError.Server)) else flowOf(LlmChunk.TextDelta("SUMMARY TEXT"), LlmChunk.Done())
        }
        runner(model, log, scope, tools = listOf(Lookup("r".repeat(15_000)))).submit(TaskRequest(Origin.User, CHAT, "go"))
        advanceUntilIdle()

        // The summary at the threshold failed, the request did not fit anywhere, the forced one worked, and the request went out once more.
        assertEquals(listOf(false, true, true, false), model.requests.drop(6).map { it.isSummaryRequest() })
        assertEquals(1, log.all<TaskEvent.ContextCompacted>().size)
        assertTrue(model.real.last().messages.any { it.content.endsWith("SUMMARY TEXT") })
        assertEquals("all done", log.all<TaskEvent.AssistantMessage>().last().text)
        assertIs<TaskEvent.TaskFinished>(log.events().last())
    }
}
