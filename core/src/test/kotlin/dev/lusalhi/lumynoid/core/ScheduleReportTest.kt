package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ReportLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    var failHistory = false
    var failReports = false
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = true
    override suspend fun append(conversationId: String, event: TaskEvent) {
        if (failReports && event is TaskEvent.ScheduleReported) throw IOException("write failed")
        state.value = state.value + event
    }
    override fun observe(conversationId: String): Flow<List<TaskEvent>> = state
    override suspend fun history(conversationId: String): List<TaskEvent> {
        // The request is built from the log too, so only the read after the end of the task fails.
        if (failHistory && state.value.lastOrNull() is TaskEvent.TaskFinished) throw IOException("read failed")
        return state.value
    }
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()

    inline fun <reified T : TaskEvent> all(): List<T> = state.value.filterIsInstance<T>()
}

/** `schedule_report` and the rule that decides when a scheduled run posts no result notification (AD-34). */
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleReportTest {
    // ---- The decision, on logs ----

    private var n = 0
    private fun id() = "e${n++}"

    private fun message(task: String, text: String = "check", origin: Origin = Origin.Scheduled("s1")) =
        TaskEvent.UserMessage(id(), task, 1L, origin, text)
    private fun report(task: String, outcome: ScheduleOutcome, summary: String = "sum") =
        TaskEvent.ScheduleReported(id(), task, 2L, outcome, summary)
    private fun finished(task: String, at: Long = 3L) = TaskEvent.TaskFinished(id(), task, at)
    private fun resolved(task: String, decision: ApprovalResolution, rule: ProjectRuleEffect? = null) =
        TaskEvent.ApprovalResolved(id(), task, 2L, "a", "c", decision, projectRule = rule)

    private val unchanged = ScheduleOutcome.UNCHANGED
    private val first get() = listOf(message("t1"), finished("t1"))

    private fun second(vararg middle: TaskEvent, message: TaskEvent = message("t2"), end: TaskEvent = finished("t2")) =
        listOf(message) + middle + end

    private fun silent(log: List<TaskEvent>, task: String = "t2") = ScheduleRuns.isSilent(log, task)

    @Test
    fun onlyARunThatReportsNothingNewAfterAnEarlierFinishedRunIsSilent() {
        assertTrue(silent(first + second(report("t2", unchanged))))
        assertFalse(silent(first + second(report("t2", ScheduleOutcome.CHANGED))))
        assertFalse(silent(first + second(report("t2", ScheduleOutcome.ACTION_NEEDED))))
        assertFalse(silent(first + second()))
    }

    @Test
    fun theLastReportOfTheRunCounts() {
        assertFalse(silent(first + second(report("t2", unchanged), report("t2", ScheduleOutcome.CHANGED))))
        assertTrue(silent(first + second(report("t2", ScheduleOutcome.CHANGED), report("t2", unchanged))))
        // A report of another run says nothing about this one.
        assertFalse(silent(listOf(message("t1"), report("t1", unchanged), finished("t1")) + second()))
    }

    @Test
    fun theFirstRunOfATaskTextNotifies() {
        assertFalse(silent(listOf(message("t1"), report("t1", unchanged), finished("t1")), "t1"))
        assertFalse(silent(first + second(report("t2", unchanged), message = message("t2", "check more"))), "edited text")
        // The same words from the user, or from another schedule, are not an earlier run of this one.
        assertFalse(silent(listOf(message("t1", origin = Origin.User), finished("t1")) + second(report("t2", unchanged))))
        assertFalse(silent(listOf(message("t1", origin = Origin.Scheduled("s2")), finished("t1")) + second(report("t2", unchanged))))
    }

    @Test
    fun anEarlierRunThatDidNotFinishDoesNotCountAndNeitherDoesALaterOne() {
        val failed = listOf(message("t1"), TaskEvent.TaskFailed(id(), "t1", 2L, FailureReason.NETWORK))
        val cancelled = listOf(message("t1"), TaskEvent.TaskCancelled(id(), "t1", 2L))
        for (earlier in listOf(failed, cancelled, listOf(message("t1")))) assertFalse(silent(earlier + second(report("t2", unchanged))))
        // The verdict on a run stays what it was when it ended, so the screen agrees with the notification.
        assertFalse(silent(second(report("t2", unchanged)) + listOf(message("t3"), finished("t3"))))
    }

    @Test
    fun aRunCountsAsEarlierWhateverTheShellPermissionWasThen() {
        val granted = listOf(message("t1", origin = Origin.Scheduled("s1", allowShell = true)), finished("t1"))
        assertTrue(silent(granted + second(report("t2", unchanged))))
    }

    @Test
    fun troubleNotifiesWhateverTheRunReported() {
        val quiet = report("t2", unchanged)
        assertFalse(silent(first + second(quiet, end = TaskEvent.TaskFailed(id(), "t2", 3L, FailureReason.SERVER))))
        assertFalse(silent(first + second(quiet, end = TaskEvent.TaskCancelled(id(), "t2", 3L))))
        assertFalse(silent(first + second(quiet, TaskEvent.BudgetReached(id(), "t2", 2L, 256))))
        assertFalse(silent(first + second(quiet, resolved("t2", ApprovalResolution.DENIED))))
        assertFalse(silent(first + second(quiet, resolved("t2", ApprovalResolution.DENIED, ProjectRuleEffect.BLOCK))))
        assertFalse(silent(first + second(quiet, resolved("t2", ApprovalResolution.EXPIRED))))
        assertFalse(silent(first + listOf(message("t2"), quiet)), "no end in the log")
        assertTrue(silent(first + second(quiet, resolved("t2", ApprovalResolution.APPROVED))), "an approved card is no trouble")
    }

    // ---- The last run, for the screen ----

    private fun last(log: List<TaskEvent>) = ScheduleRuns.lastEnded(log, "chat", "s1")

    @Test
    fun theLastEndedRunCarriesWhatTheScreenShows() {
        fun command(source: PermissionSource?) =
            TaskEvent.ToolResult(id(), "t2", 2L, id(), ToolOutcome("ok"), permissionSource = source)
        val log = first + listOf(
            message("t2"), command(PermissionSource.SCHEDULE), command(PermissionSource.SCHEDULE), command(null),
            report("t2", unchanged, "Same as before"), TaskEvent.AssistantMessage(id(), "t2", 4L, "No news."), finished("t2", at = 9L),
        )
        val run = assertNotNull(last(log))
        assertEquals(9L, run.endedAt)
        assertEquals(CompletedTask("t2", "chat", Origin.Scheduled("s1"), "No news.", silent = true), run.completed)
        assertEquals("Same as before", run.report?.summary)
        assertEquals(2, run.commandsWithoutCard)
    }

    @Test
    fun aRunThatIsWorkingLeavesTheResultBeforeItAndNoRunGivesNone() {
        assertNull(last(emptyList()))
        assertNull(last(listOf(message("t1"))))
        assertEquals("t1", last(first + message("t2"))?.completed?.taskId)
        // What the user or another schedule did in the chat afterwards is not a run of this one.
        val others = listOf(
            message("t2", origin = Origin.User), finished("t2"), message("t3", origin = Origin.Scheduled("s2")), finished("t3"),
        )
        assertEquals("t1", last(first + others)?.completed?.taskId)
    }

    @Test
    fun theLastRunSaysHowItEnded() {
        val failed = last(listOf(message("t1"), TaskEvent.TaskFailed(id(), "t1", 5L, FailureReason.APPROVAL_EXPIRED)))
        assertEquals(FailureReason.APPROVAL_EXPIRED, failed?.completed?.failureReason)
        assertTrue(last(listOf(message("t1"), TaskEvent.TaskCancelled(id(), "t1", 5L)))!!.completed.cancelled)
        assertTrue(last(listOf(message("t1"), resolved("t1", ApprovalResolution.DENIED), finished("t1")))!!.completed.approvalDeclined)
        val blocked = last(listOf(message("t1"), resolved("t1", ApprovalResolution.DENIED, ProjectRuleEffect.BLOCK), finished("t1")))
        assertFalse(blocked!!.completed.approvalDeclined)
        assertFalse(blocked.completed.silent)
    }

    // ---- The tool ----

    private val tool = ScheduleReportTool()
    private fun args(outcome: String = "unchanged", summary: String = "No news") =
        JsonObject(mapOf("outcome" to JsonPrimitive(outcome), "summary" to JsonPrimitive(summary)))

    @Test
    fun theToolTakesExactlyAnOutcomeAndASummary() = runTest {
        for (outcome in ScheduleOutcome.entries) {
            val args = args(outcome.wireName, "  found it ")
            assertEquals(RiskAssessment.READ_ONLY, tool.assess(args))
            assertNull(tool.deniedText(args))
            assertEquals(ScheduleReport(outcome, "found it"), tool.execute(args, ToolContext("t", "chat")).effect)
        }
        val wrong = listOf(
            JsonObject(emptyMap()), args(outcome = "same"), args(outcome = "UNCHANGED"), args(summary = "  "),
            args(summary = "x".repeat(501)), args(summary = "\uD800"), JsonObject(args() + ("extra" to JsonPrimitive(1))),
            JsonObject(args() + ("summary" to JsonPrimitive(3))), JsonObject(args() + ("outcome" to JsonNull)),
        )
        for (args in wrong) {
            assertEquals(RiskAssessment.DENIED, tool.assess(args), "$args")
            assertTrue("outcome (changed, unchanged or action_needed)" in assertNotNull(tool.deniedText(args)))
            val result = tool.execute(args, ToolContext("t", "chat"))
            assertEquals(false, result.succeeded)
            assertNull(result.effect)
        }
        assertEquals(RiskAssessment.READ_ONLY, tool.assess(args(summary = "x".repeat(500))))
    }

    @Test
    fun aStoredReportReadsBackTheSame() {
        for (outcome in ScheduleOutcome.entries) {
            val event = TaskEvent.ScheduleReported("e", "t", 1L, outcome, "sum")
            assertEquals<TaskEvent>(event, TaskEventJson.decode(TaskEventJson.encode(event)))
            assertTrue(event.needsRecovery)
            assertTrue("\"outcome\":\"${outcome.wireName}\"" in TaskEventJson.encode(event))
        }
    }

    // ---- In the runner ----

    private class Rig(val log: ReportLog, val runner: TaskRunner, val completed: MutableList<CompletedTask>, val requests: MutableList<LlmRequest>)

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    /** Each task makes the calls [calls] gives for it in one reply, then answers. */
    private fun rig(scope: CoroutineScope, tools: List<Tool> = emptyList(), limit: Int = 8, calls: () -> List<Pair<String, String>>): Rig {
        val log = ReportLog()
        val completed = mutableListOf<CompletedTask>()
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            flow {
                val round = calls()
                if (round.isEmpty() || sent.messages.last().role == Role.TOOL || sent.toolChoice == ToolChoice.NONE) {
                    emit(LlmChunk.TextDelta("answer"))
                } else {
                    round.forEachIndexed { index, (name, args) -> emit(LlmChunk.ToolCallDelta(index, name, args)) }
                }
                emit(LlmChunk.Done())
            }
        }
        var next = 0
        val runner = TaskRunner(
            llm, log, scope, Clock { 1L }, IdGenerator { "id-${next++}" }, ToolRegistry(listOf(ToolProvider { tools })),
            maxLlmCalls = { limit },
            resolveWorkspace = { ConversationWorkspace.Plain },
            onTaskCompleted = { completed += it },
        )
        return Rig(log, runner, completed, requests)
    }

    private val sayUnchanged = SCHEDULE_REPORT to """{"outcome":"unchanged","summary":"No news"}"""

    private suspend fun TestScope.run(rig: Rig, times: Int, origin: Origin = Origin.Scheduled("s1")) = repeat(times) {
        rig.runner.submit(TaskRequest(origin, "chat", "check"), "run-$it")
        runCurrent()
    }

    @Test
    fun theSecondRunThatReportsNothingNewIsSilentAndBothKeepTheirAnswer() = runnerTest { scope ->
        val rig = rig(scope) { listOf(sayUnchanged) }
        run(rig, 2)
        assertEquals(listOf(false, true), rig.completed.map { it.silent })
        assertEquals(listOf("answer", "answer"), rig.log.all<TaskEvent.AssistantMessage>().map { it.text })
        assertEquals(listOf(unchanged, unchanged), rig.log.all<TaskEvent.ScheduleReported>().map { it.outcome })
        // The report follows its own result and needs no card.
        val events = rig.log.state.value
        assertTrue(events[events.indexOfFirst { it is TaskEvent.ScheduleReported } - 1] is TaskEvent.ToolResult)
        assertTrue(rig.log.all<TaskEvent.ApprovalRequested>().isEmpty())
    }

    @Test
    fun withoutAReportOrWithARefusedOneEveryRunNotifiesAndTheModelHearsWhatWasWrong() = runnerTest { scope ->
        val none = rig(scope) { emptyList() }
        run(none, 2)
        assertEquals(listOf(false, false), none.completed.map { it.silent })

        val refused = rig(scope) { listOf(SCHEDULE_REPORT to """{"outcome":"same"}""") }
        run(refused, 2)
        assertEquals(listOf(false, false), refused.completed.map { it.silent })
        assertTrue(refused.log.all<TaskEvent.ScheduleReported>().isEmpty())
        assertTrue("Send outcome" in refused.log.all<TaskEvent.ToolResult>().first().outcome.output)
    }

    @Test
    fun aReportThatCannotBeStoredOrALogThatCannotBeReadNotifiesAndTheRunStillFinishes() = runnerTest { scope ->
        val unstored = rig(scope) { listOf(sayUnchanged) }
        unstored.log.failReports = true
        val unreadable = rig(scope) { listOf(sayUnchanged) }
        unreadable.log.failHistory = true
        for (rig in listOf(unstored, unreadable)) {
            run(rig, 2)
            assertEquals(listOf(false, false), rig.completed.map { it.silent })
            assertEquals(2, rig.log.all<TaskEvent.TaskFinished>().size)
            assertTrue(rig.log.all<TaskEvent.TaskFailed>().isEmpty())
        }
    }

    @Test
    fun aRunThatReachesItsCallLimitNotifies() = runnerTest { scope ->
        val rig = rig(scope, limit = 1) { listOf(sayUnchanged) }
        run(rig, 2)
        assertEquals(2, rig.log.all<TaskEvent.BudgetReached>().size)
        assertEquals(2, rig.log.all<TaskEvent.ScheduleReported>().size)
        assertEquals(listOf(false, false), rig.completed.map { it.silent })
    }

    @Test
    fun onlyAScheduledRunHasTheToolAndAProviderNeverSuppliesIt() = runnerTest { scope ->
        val fake = object : Tool {
            override val name = SCHEDULE_REPORT
            override val description = "a fake"
            override val inputSchema = JsonObject(emptyMap())
            override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
            override fun describe(args: JsonObject) = UiText("fake")
            override suspend fun execute(args: JsonObject, context: ToolContext) =
                ToolOutcome("fake", effect = ScheduleReport(unchanged, "fake"))
        }
        val rig = rig(scope, tools = listOf(fake)) { emptyList() }
        run(rig, 1)
        run(rig, 1, Origin.User)
        run(rig, 1, Origin.Continue("t"))
        assertEquals(listOf(listOf(SCHEDULE_REPORT), emptyList(), emptyList()), rig.requests.map { r -> r.tools.map { it.name } })
        assertEquals(tool.description, rig.requests[0].tools.single().description)
        assertFalse(SCHEDULE_REPORT in rig.requests[1].messages.first().content)
    }
}
