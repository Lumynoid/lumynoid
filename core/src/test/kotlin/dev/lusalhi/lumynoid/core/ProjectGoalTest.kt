package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// ---- The pure decision (AD-35) ----

class GoalDecisionTest {
    private val goal = ProjectGoal("g1", "p1", "Build it", "chat", GoalStatus.ACTIVE, round = 2)
    private var n = 0

    private fun id() = "e${n++}"
    private fun message(task: String, round: Int) =
        TaskEvent.UserMessage(id(), task, 1L, Origin.Goal("g1", round), "round $round")
    private fun calls(task: String, audit: Boolean = false) = TaskEvent.ToolCallRequested(
        id(), task, 2L, "", listOf(TaskEvent.RequestedToolCall(ToolCall("c-${n}", "shell_work", "{}"), UiText("shell_work"))), auditOnly = audit,
    )
    private fun result(task: String, outcome: ToolOutcome) = TaskEvent.ToolResult(id(), task, 3L, "c", outcome)
    private fun finished(task: String) = TaskEvent.TaskFinished(id(), task, 4L)
    private fun failed(task: String) = TaskEvent.TaskFailed(id(), task, 4L, FailureReason.NETWORK)
    private fun cancelled(task: String) = TaskEvent.TaskCancelled(id(), task, 4L)
    private fun resolved(task: String, decision: ApprovalResolution, rule: ProjectRuleEffect? = null) =
        TaskEvent.ApprovalResolved(id(), task, 3L, "ap", "c", decision, projectRule = rule)

    private fun decide(log: List<TaskEvent>, goal: ProjectGoal = this.goal, task: String = "t${goal.round}") =
        GoalDecision.after(log, goal, task)

    @Test
    fun aRoundThatEndedNormallyGoesOnWithTheNextRound() {
        assertEquals(GoalStep.Next, decide(listOf(message("t2", 2), calls("t2"), finished("t2"))))
    }

    @Test
    fun aCancelledRoundPausesBeforeAnythingElseIsLookedAt() {
        val log = listOf(
            message("t2", 2), calls("t2"),
            result("t2", ToolOutcome("ok", succeeded = true, effect = GoalReport(GoalStatus.DONE, "all done"))),
            resolved("t2", ApprovalResolution.DENIED), cancelled("t2"),
        )
        assertEquals(GoalStep.End(GoalStatus.PAUSED, GoalCause.CANCELLED), decide(log))
    }

    @Test
    fun aDeclinedApprovalPausesButABlockOnTheCardDoesNot() {
        val declined = listOf(message("t2", 2), calls("t2"), resolved("t2", ApprovalResolution.DENIED), finished("t2"))
        assertEquals(GoalStep.End(GoalStatus.PAUSED, GoalCause.APPROVAL_DECLINED), decide(declined))
        val blocked = listOf(message("t2", 2), calls("t2"), resolved("t2", ApprovalResolution.DENIED, ProjectRuleEffect.BLOCK), finished("t2"))
        assertEquals(GoalStep.Next, decide(blocked))
    }

    @Test
    fun anExpiredApprovalPausesAndWinsOverAFailureAndAReport() {
        val log = listOf(
            message("t2", 2), calls("t2"), resolved("t2", ApprovalResolution.EXPIRED),
            result("t2", ToolOutcome("ok", succeeded = true, effect = GoalReport(GoalStatus.DONE, "all done"))), failed("t2"),
        )
        assertEquals(GoalStep.End(GoalStatus.PAUSED, GoalCause.APPROVAL_EXPIRED), decide(log))
    }

    @Test
    fun aFailedTaskAndATaskWithNoEndInTheLogBothPauseEvenWithAReport() {
        val report = result("t2", ToolOutcome("ok", succeeded = true, effect = GoalReport(GoalStatus.DONE, "all done")))
        assertEquals(GoalStep.End(GoalStatus.PAUSED, GoalCause.TASK_FAILED), decide(listOf(message("t2", 2), report, failed("t2"))))
        assertEquals(GoalStep.End(GoalStatus.PAUSED, GoalCause.TASK_FAILED), decide(listOf(message("t2", 2), report)))
    }

    @Test
    fun aReportEndsTheGoalWithItsStatusAndReasonAndTheLastOneWins() {
        fun report(status: GoalStatus, reason: String, ok: Boolean = true) =
            result("t2", ToolOutcome("r", succeeded = ok, effect = GoalReport(status, reason)))
        val done = listOf(message("t2", 2), calls("t2"), report(GoalStatus.DONE, "shipped"), finished("t2"))
        assertEquals(GoalStep.End(GoalStatus.DONE, GoalCause.AGENT_REPORT, "shipped"), decide(done))
        val changedMind = listOf(message("t2", 2), report(GoalStatus.DONE, "shipped"), report(GoalStatus.BLOCKED, "needs a key"), finished("t2"))
        assertEquals(GoalStep.End(GoalStatus.BLOCKED, GoalCause.AGENT_REPORT, "needs a key"), decide(changedMind))
        // A report that did not succeed, and one with a status that is no report, are no report.
        val notRecorded = listOf(message("t2", 2), calls("t2"), report(GoalStatus.DONE, "x", ok = false), finished("t2"))
        assertEquals(GoalStep.Next, decide(notRecorded))
        val odd = listOf(message("t2", 2), calls("t2"), report(GoalStatus.ACTIVE, "x"), finished("t2"))
        assertEquals(GoalStep.Next, decide(odd))
    }

    @Test
    fun aReportWinsOverThreeRoundsWithoutAToolAndOverTheLastRound() {
        val atLimit = goal.copy(round = ProjectGoals.MAX_ROUNDS)
        val log = listOf(
            message("t256", ProjectGoals.MAX_ROUNDS),
            result("t256", ToolOutcome("r", succeeded = true, effect = GoalReport(GoalStatus.DONE, "done"))), finished("t256"),
        )
        assertEquals(GoalStep.End(GoalStatus.DONE, GoalCause.AGENT_REPORT, "done"), decide(log, atLimit))
    }

    @Test
    fun threeRoundsInARowWithoutAToolCallBlockTheGoal() {
        val log = buildList {
            for (round in 1..3) { add(message("t$round", round)); add(finished("t$round")) }
        }
        assertEquals(GoalStep.End(GoalStatus.BLOCKED, GoalCause.NO_TOOL_CALLS), decide(log, goal.copy(round = 3)))
        // Two rounds are not three.
        assertEquals(GoalStep.Next, decide(log.take(4), goal.copy(round = 2)))
    }

    @Test
    fun aToolCallInAnyOfTheLastThreeRoundsKeepsTheGoalGoingButAnAuditOnlyOneDoesNot() {
        fun log(withCalls: Int, audit: Boolean = false) = buildList {
            for (round in 1..3) {
                add(message("t$round", round))
                if (round == withCalls) add(calls("t$round", audit))
                add(finished("t$round"))
            }
        }
        for (round in 1..3) assertEquals(GoalStep.Next, decide(log(round), goal.copy(round = 3)), "round $round")
        assertEquals(GoalStep.End(GoalStatus.BLOCKED, GoalCause.NO_TOOL_CALLS), decide(log(2, audit = true), goal.copy(round = 3)))
    }

    @Test
    fun aResumedGoalCountsRoundsWithoutAToolOnlyFromTheRoundItResumedAt() {
        val log = buildList {
            for (round in 1..5) { add(message("t$round", round)); add(finished("t$round")) }
        }
        // Resumed at round 4: round 5 is the second round of the run, not the third.
        assertEquals(GoalStep.Next, decide(log, goal.copy(round = 5, countFromRound = 4)))
        assertEquals(GoalStep.End(GoalStatus.BLOCKED, GoalCause.NO_TOOL_CALLS), decide(log, goal.copy(round = 5, countFromRound = 3)))
    }

    @Test
    fun aRoundNumberThatWasSkippedIsNotAnIdleRound() {
        val log = listOf(message("t1", 1), finished("t1"), message("t3", 3), finished("t3"), message("t4", 4), finished("t4"))
        assertEquals(GoalStep.Next, decide(log, goal.copy(round = 4)))
    }

    @Test
    fun theLastRoundEndsTheGoalAtItsLimitAndRoundZeroNeverCountsAsIdle() {
        val last = goal.copy(round = ProjectGoals.MAX_ROUNDS)
        val log = listOf(message("t256", ProjectGoals.MAX_ROUNDS), calls("t256"), finished("t256"))
        assertEquals(GoalStep.End(GoalStatus.LIMIT_REACHED, GoalCause.ROUND_LIMIT), decide(log, last))
        val before = goal.copy(round = ProjectGoals.MAX_ROUNDS - 1)
        assertEquals(GoalStep.Next, decide(listOf(message("t255", 255), calls("t255"), finished("t255")), before))
        // The task that proposed the goal is round 0.
        val proposal = listOf(TaskEvent.UserMessage(id(), "tp", 1L, Origin.User, "go"), finished("tp"))
        assertEquals(GoalStep.Next, decide(proposal, goal.copy(round = 0), task = "tp"))
    }

    @Test
    fun aBudgetReachedTaskThatEndedWithItsAnswerGoesOn() {
        val log = listOf(message("t2", 2), calls("t2"), TaskEvent.BudgetReached(id(), "t2", 3L, 256), finished("t2"))
        assertEquals(GoalStep.Next, decide(log))
    }

    @Test
    fun theTextOfARoundCarriesTheGoalAsAppTextAndAsksForProgress() {
        val text = GoalRound.text("Ship the app", 7, hasNotes = true)
        assertTrue(text.startsWith(APP_MESSAGE_LABEL))
        assertTrue("Ship the app" in text && "round 7" in text && "PROGRESS.md" in text && "memory_update" in text && "goal_update" in text)
        // A plain chat has no notes, so the text never names them.
        val plain = GoalRound.text("Ship the app", 7, hasNotes = false)
        assertTrue("Ship the app" in plain && "round 7" in plain && "goal_update" in plain)
        assertFalse("PROGRESS.md" in plain || "memory_update" in plain || "project" in plain)
        assertEquals("goal:g1:7", GoalRound.runKey("g1", 7))
    }

    @Test
    fun theGoalTextComesBackOutOfARoundsMessage() {
        for (goal in listOf("Ship it", "two\nlines", "first\n-----\nsecond", "-----", "a\n-----\n\n-----\nb")) {
            for (hasNotes in listOf(true, false)) assertEquals(goal, GoalRound.goalText(GoalRound.text(goal, 3, hasNotes)))
        }
        assertNull(GoalRound.goalText("hello"))
        assertNull(GoalRound.goalText("one\n-----\nline"))
    }

    @Test
    fun aReportAboutATextTheUserChangedMeanwhileDoesNotEndTheGoal() {
        fun log(text: String) = listOf(
            TaskEvent.UserMessage("u", "t2", 1L, Origin.Goal("g1", 2), GoalRound.text(text, 2, hasNotes = true)), calls("t2"),
            result("t2", ToolOutcome("r", succeeded = true, effect = GoalReport(GoalStatus.DONE, "done"))), finished("t2"),
        )
        assertEquals(GoalStep.End(GoalStatus.DONE, GoalCause.AGENT_REPORT, "done"), decide(log(goal.text)))
        assertEquals(GoalStep.Next, decide(log("The text before the edit")))
    }

    @Test
    fun theNewEffectsAndTheOriginSurviveTheLogAndAnOldReaderIgnoresThem() {
        val message = TaskEvent.UserMessage("u", "t", 1L, Origin.Goal("g1", 4), "text")
        assertEquals(message, TaskEventJson.decode(TaskEventJson.encode(message)))
        for (effect in listOf<ToolEffect>(GoalCreated("g1"), GoalReport(GoalStatus.BLOCKED, "why"))) {
            val event = TaskEvent.ToolResult("r", "t", 1L, "c", ToolOutcome("o", effect = effect))
            assertEquals(event, TaskEventJson.decode(TaskEventJson.encode(event)))
        }
        val encoded = TaskEventJson.encode(TaskEvent.ToolResult("r", "t", 1L, "c", ToolOutcome("o", effect = GoalCreated("g1"))))
        assertTrue("\"goal_created\"" in encoded && "\"goal\"" !in TaskEventJson.encode(TaskEvent.TaskQueued("q", "t", 1L)))
        assertTrue("\"blocked\"" in TaskEventJson.encode(
            TaskEvent.ToolResult("r", "t", 1L, "c", ToolOutcome("o", effect = GoalReport(GoalStatus.BLOCKED, "why"))),
        ))
    }
}

// ---- The tools ----

class GoalToolsTest {
    private fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
    private val context = ToolContext("t", "chat", WorkspaceScope.Project("ws", "p1"))

    @Test
    fun goalProposeIsPersistentAndItsCardHasTheWholeText() {
        val tool = GoalProposeTool(FakeProjectGoals(), "chat")
        val text = "Build the thing\n" + "x".repeat(1_900)
        assertEquals(RiskAssessment.PERSISTENT, tool.assess(args("text" to text)))
        assertEquals(text.trim(), tool.describe(args("text" to text)).args["goal"]?.content)
        assertEquals(GOAL_PROPOSE, tool.describe(args("text" to text)).key)
    }

    @Test
    fun goalProposeDeniesBlankLongOrExtraArguments() {
        val tool = GoalProposeTool(FakeProjectGoals(), "chat")
        val tooLong = "界".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS + 1)
        for (bad in listOf(args("text" to "  "), args("text" to tooLong), args(), args("text" to "x", "extra" to "y"), args("goal" to "x"))) {
            assertEquals(RiskAssessment.DENIED, tool.assess(bad), bad.toString())
            assertNotNull(tool.deniedText(bad))
        }
        // The limit counts code points: 2,000 of them, each of two UTF-16 units, are fine.
        assertEquals(RiskAssessment.PERSISTENT, tool.assess(args("text" to "😀".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS))))
        assertEquals(RiskAssessment.DENIED, tool.assess(args("text" to "bad \uD800 surrogate")))
    }

    @Test
    fun goalProposeStoresTheGoalInThisChatAndRecordsItsEffectOrSaysWhyNot() = runTest {
        val goals = FakeProjectGoals().also { it.chat("chat", "p1") }
        val tool = GoalProposeTool(goals, "chat")
        val created = tool.execute(args("text" to " Build it "), context)
        assertEquals(true, created.succeeded)
        val goal = goals.latest()
        assertEquals(GoalCreated(goal.id), created.effect)
        assertEquals(listOf("Build it", "chat", GoalStatus.ACTIVE, 0), listOf(goal.text, goal.conversationId, goal.status, goal.round))

        val second = tool.execute(args("text" to "Another"), context)
        assertEquals(false, second.succeeded)
        assertNull(second.effect)
        assertEquals(1, goals.goals.size)

        val missing = GoalProposeTool(goals, "nowhere").execute(args("text" to "x"), context)
        assertEquals(false, missing.succeeded)
        val broken = GoalProposeTool(object : ProjectGoalPort by goals {
            override suspend fun createGoal(conversationId: String, text: String): GoalCreation = throw IOException("down")
        }, "chat").execute(args("text" to "x"), context)
        assertEquals(false, broken.succeeded)
    }

    @Test
    fun goalUpdateRecordsTheReportWithoutChangingAnything() = runTest {
        val tool = GoalUpdateTool()
        val ok = args("status" to "done", "reason" to "All tests pass.")
        assertEquals(RiskAssessment.LOCAL_WRITE, tool.assess(ok))
        val outcome = tool.execute(ok, context)
        assertEquals(true, outcome.succeeded)
        assertEquals(GoalReport(GoalStatus.DONE, "All tests pass."), outcome.effect)
        assertEquals(GoalReport(GoalStatus.BLOCKED, "Need a key."), tool.execute(args("status" to "blocked", "reason" to "Need a key."), context).effect)
    }

    @Test
    fun goalUpdateDeniesAnythingElseAndAReasonOverTheLimit() {
        val tool = GoalUpdateTool()
        val long = "x".repeat(ProjectGoals.MAX_REASON_CHARS + 1)
        for (bad in listOf(
            args("status" to "paused", "reason" to "x"), args("status" to "done", "reason" to ""), args("status" to "done", "reason" to long),
            args("status" to "done"), args("reason" to "x"), args("status" to "done", "reason" to "x", "more" to "y"),
        )) {
            assertEquals(RiskAssessment.DENIED, tool.assess(bad), bad.toString())
            assertNotNull(tool.deniedText(bad))
        }
        assertEquals(RiskAssessment.LOCAL_WRITE, tool.assess(args("status" to "done", "reason" to "x".repeat(ProjectGoals.MAX_REASON_CHARS))))
    }
}

// ---- The runner (AD-35) ----

private class GoalLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    class Row(val conversationId: String, val origin: Origin, val workspaceId: String?, val maxLlmCalls: Int?, val kind: TaskKind?)
    val rows = linkedMapOf<String, Row>()

    /** Terminal events of these types are refused, as a store that broke would. */
    var refuse: (TaskEvent) -> Boolean = { false }

    /** A dead process writes nothing: what its coroutines do while they are cancelled never reaches the log. */
    var frozen = false

    /** Runs right before an event is stored, as a user's tap landing at that very moment would. */
    var beforeAppend: (TaskEvent) -> Unit = {}

    /** Runs when the runner reports a task as completed, after its goal step. */
    var afterCompleted: (CompletedTask) -> Unit = {}

    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
        rows[taskId] = Row(request.conversationId, request.origin, workspaceId, maxLlmCalls, kind)
        return true
    }

    override suspend fun append(conversationId: String, event: TaskEvent) {
        beforeAppend(event)
        if (refuse(event)) throw IOException("write failed")
        if (frozen) return
        state.value += event
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> =
        state.map { all -> all.filter { rows[it.taskId]?.conversationId == conversationId } }

    override suspend fun history(conversationId: String): List<TaskEvent> = state.value.filter { rows[it.taskId]?.conversationId == conversationId }

    override suspend fun unfinishedTasks(): List<UnfinishedTask> = rows.mapNotNull { (taskId, row) ->
        val last = state.value.lastOrNull { it.taskId == taskId }
        if (last != null && !last.needsRecovery) null
        else UnfinishedTask(taskId, row.conversationId, row.origin, row.workspaceId, row.maxLlmCalls, row.kind)
    }

    /** The tasks of goal rounds, in the order they were created. */
    fun rounds(): List<Origin.Goal> = rows.values.mapNotNull { it.origin as? Origin.Goal }

    fun taskIdOf(round: Int) = rows.entries.first { (it.value.origin as? Origin.Goal)?.round == round }.key

    fun eventsOf(taskId: String) = state.value.filter { it.taskId == taskId }

    inline fun <reified T : TaskEvent> all() = state.value.filterIsInstance<T>()
}

private class GoalIds(private val prefix: String = "id") : IdGenerator {
    private var n = 0
    override fun next() = "$prefix-${n++}"
}

/** A tool that changes something local; it can be held back to stop a round at a known place. */
private class WorkTool(private val ran: MutableList<String>) : Tool {
    override val name = "shell_work"
    override val description = "Work"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.ANY
    var gate: CompletableDeferred<Unit>? = null
    var onRun: () -> Unit = {}
    override fun assess(args: JsonObject) = RiskAssessment.LOCAL_WRITE
    override fun describe(args: JsonObject) = UiText("shell_work")
    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        ran += context.conversationId
        onRun()
        gate?.await()
        return ToolOutcome("worked", succeeded = true)
    }
}

/** A tool that needs a card. */
private class CardedTool(private val ran: MutableList<String>) : Tool {
    override val name = "web_post"
    override val description = "Post"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.ANY
    override fun assess(args: JsonObject) = RiskAssessment.DESTRUCTIVE
    override fun describe(args: JsonObject) = UiText("card.post")
    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        ran += "post@${context.conversationId}"
        return ToolOutcome("posted", succeeded = true)
    }
}

/** Places every file, or refuses all of them. */
private class FakeAttachments : AttachmentPort {
    var refuse: AttachmentFailure? = null
    override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): AttachmentPlacement =
        refuse?.let { AttachmentPlacement.Refused(it) }
            ?: AttachmentPlacement.Placed(files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) })
    override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) = Unit
}

private fun roundOf(request: LlmRequest): Int? =
    Regex("This is round (\\d+) of").find(request.messages.last { it.role == Role.USER }.content)?.groupValues?.get(1)?.toInt()

private val WORK = "shell_work" to "{}"
private fun update(file: String, content: String) =
    "memory_update" to JsonObject(mapOf("file" to JsonPrimitive(file), "content" to JsonPrimitive(content))).toString()
private fun report(status: String, reason: String) =
    "goal_update" to JsonObject(mapOf("status" to JsonPrimitive(status), "reason" to JsonPrimitive(reason))).toString()
private fun propose(text: String) = "goal_propose" to JsonObject(mapOf("text" to JsonPrimitive(text))).toString()

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectGoalRunnerTest {
    private class Rig(
        val runner: TaskRunner,
        val log: GoalLog,
        val goals: FakeProjectGoals,
        val memory: FakeProjectMemory,
        val rules: FakeRules,
        val work: WorkTool,
        val requests: MutableList<LlmRequest>,
        val ran: MutableList<String>,
        val ended: MutableList<ProjectGoal>,
        val busyAtCompletion: MutableList<Boolean>,
        val busy: MutableList<Boolean>,
        val workspaces: MutableMap<String, ConversationWorkspace>,
    ) {
        fun goal() = goals.latest()
        fun cards() = log.all<TaskEvent.ApprovalRequested>()
    }

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    /**
     * [plan] gives the calls of a reply by the round of the goal (null outside a round), the number of replies with calls the task
     * has had, and the user's text; an empty list is a plain answer.
     */
    private fun TestScope.rig(
        scope: CoroutineScope,
        withGoals: Boolean = true,
        failUserMessages: Boolean = false,
        /** The phone of an earlier process: the same stores and files, a new runner (AD-22). */
        previous: Rig? = null,
        /** Goals a process before left behind, in the store when the runner starts. */
        seed: List<ProjectGoal> = emptyList(),
        attachments: FakeAttachments? = null,
        plan: (round: Int?, step: Int, input: String) -> List<Pair<String, String>> = { _, step, _ -> if (step == 0) listOf(WORK) else emptyList() },
    ): Rig {
        val ran = previous?.ran ?: mutableListOf()
        val requests = mutableListOf<LlmRequest>()
        val workspaces = previous?.workspaces ?: mutableMapOf<String, ConversationWorkspace>(
            "chat" to ConversationWorkspace.Project("ws-1", "p1"),
            "second" to ConversationWorkspace.Project("ws-1", "p1"),
            "plain" to ConversationWorkspace.Plain,
        )
        val goals = previous?.goals ?: FakeProjectGoals()
            .also { it.chat("chat", "p1"); it.chat("second", "p1"); it.chat("plain", null); seed.forEach(it::seed) }
        val memory = previous?.memory ?: FakeProjectMemory()
        val rules = previous?.rules ?: FakeRules()
        val work = WorkTool(ran)
        val log = previous?.log ?: GoalLog()
        val ended = previous?.ended ?: mutableListOf()
        val busyAtCompletion = mutableListOf<Boolean>()
        lateinit var runner: TaskRunner
        val llm = LlmPort { request ->
            requests += request
            val round = roundOf(request)
            val step = request.messages.takeLastWhile { it.role != Role.USER || it !== request.messages.last { m -> m.role == Role.USER } }
                .count { it.role == Role.ASSISTANT && it.toolCalls.isNotEmpty() }
            val input = request.messages.last { it.role == Role.USER }.content
            flow {
                if (failUserMessages && round == null && input.startsWith("fail")) {
                    emit(LlmChunk.Failed(LlmError.Network))
                    return@flow
                }
                val calls = if (request.toolChoice == ToolChoice.NONE || request.requireCompleteText) {
                    emptyList()
                } else {
                    plan(round, step, input)
                }
                if (calls.isEmpty()) {
                    emit(LlmChunk.TextDelta("answer"))
                } else {
                    calls.forEachIndexed { index, (name, args) -> emit(LlmChunk.ToolCallDelta(index, name, args)) }
                }
                emit(LlmChunk.Done())
            }
        }
        runner = TaskRunner(
            llm, log, scope, Clock { 5L }, GoalIds(if (previous == null) "id" else "again"),
            ToolRegistry(listOf(ToolProvider { listOf(work, CardedTool(ran)) })),
            resolveWorkspace = { workspaces[it] }, zoneId = { null },
            elapsedMillis = { testScheduler.currentTime },
            onTaskCompleted = { busyAtCompletion += runner.busy.value; log.afterCompleted(it) },
            projectRules = rules, projectMemory = memory,
            projectGoals = goals.takeIf { withGoals },
            onGoalEnded = { ended += it },
            attachmentPort = attachments,
        )
        // Every change of `busy` is seen: a collector that is not conflated by the test dispatcher.
        val busy = mutableListOf<Boolean>()
        CoroutineScope(UnconfinedTestDispatcher(testScheduler) + scope.coroutineContext[Job]!!).launch { runner.busy.collect { busy += it } }
        runCurrent()
        return Rig(runner, log, goals, memory, rules, work, requests, ran, ended, busyAtCompletion, busy, workspaces)
    }

    private suspend fun Rig.start(text: String = "Build the thing", chat: String = "chat"): ProjectGoal =
        assertIs<GoalStart.Started>(runner.startGoal(chat, text)).goal

    // ---- Rounds follow each other ----

    @Test
    fun roundsFollowEachOtherInTheSameChatUntilTheAgentReportsAndBusyNeverTurnsFalseBetweenThem() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 3 -> listOf(WORK, report("done", "Everything works."))
                else -> listOf(WORK)
            }
        })
        val started = rig.start()
        advanceUntilIdle()

        val goal = rig.goal()
        assertEquals(GoalStatus.DONE, goal.status)
        assertEquals(3, goal.round)
        assertEquals("Everything works.", goal.reason)
        assertEquals(GoalCause.AGENT_REPORT, goal.cause)
        assertEquals(listOf(1, 2, 3), rig.log.rounds().map { it.round })
        assertEquals(listOf(started.id), rig.log.rounds().map { it.goalId }.distinct())
        // One chat for the whole goal.
        assertEquals(setOf(started.conversationId), rig.log.rows.values.map { it.conversationId }.toSet())
        // False before the first task and after the last, and never in between.
        assertEquals(listOf(false, true, false), rig.busy)
        assertTrue(rig.busyAtCompletion.isNotEmpty() && rig.busyAtCompletion.all { it })
        assertEquals(listOf(GoalStatus.DONE), rig.ended.map { it.status })
        assertEquals(listOf("goal:${started.id}:1", "goal:${started.id}:2", "goal:${started.id}:3"), rig.log.rows.keys.map { id ->
            GoalRound.runKey(started.id, (rig.log.rows.getValue(id).origin as Origin.Goal).round)
        })
    }

    @Test
    fun theRoundMessageCarriesTheGoalTextAndProgressWrittenInOneRoundIsInTheFirstRequestOfTheNext() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 1 -> listOf(update("PROGRESS.md", "Step one is done; next the tests."), WORK)
                else -> listOf(report("done", "finished"))
            }
        })
        rig.start("Make the build green")
        advanceUntilIdle()

        val first = rig.requests.first { roundOf(it) == 1 }
        val message = first.messages.last { it.role == Role.USER }
        assertTrue(message.content.startsWith(APP_MESSAGE_LABEL))
        assertTrue("Make the build green" in message.content && "PROGRESS.md" in message.content)
        val userMessage = rig.log.all<TaskEvent.UserMessage>().first()
        assertIs<Origin.Goal>(userMessage.origin)
        assertTrue("Make the build green" in userMessage.text)
        // Round 1 started without notes; round 2 starts with what round 1 wrote (AD-35).
        assertFalse("Step one is done" in message.content)
        val second = rig.requests.first { roundOf(it) == 2 }
        assertTrue("Step one is done; next the tests." in second.messages.last { it.role == Role.USER }.content)
        assertEquals(GoalStatus.DONE, rig.goal().status)
    }

    @Test
    fun aMessageFromTheUserInTheGoalChatRunsBetweenRoundsAndItsResultDoesNotChangeTheGoal() = runnerTest { scope ->
        val rig = rig(scope, failUserMessages = true, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round != null && round >= 3 -> listOf(report("done", "ok"))
                else -> listOf(WORK)
            }
        })
        val gate = CompletableDeferred<Unit>()
        rig.work.gate = gate
        val goal = rig.start()
        runCurrent()
        // Round 1 is running. The user writes in the same chat; the message is queued before round 2 is.
        val userTask = rig.runner.submit(TaskRequest(Origin.User, goal.conversationId, "fail please"))
        rig.work.gate = null
        gate.complete(Unit)
        advanceUntilIdle()

        val order = rig.log.rows.entries.map { (id, row) -> if (id == userTask) "user" else "round ${(row.origin as Origin.Goal).round}" }
        assertEquals(listOf("round 1", "user", "round 2", "round 3"), order)
        assertIs<TaskEvent.TaskFailed>(rig.log.eventsOf(userTask).last())
        assertEquals(GoalStatus.DONE, rig.goal().status)
        assertEquals(3, rig.goal().round)
        assertEquals(1, rig.ended.size)
    }

    // ---- Stop goal ----

    @Test
    fun stopGoalEndsTheGoalCancelsTheRunningRoundAndNoLaterRoundRuns() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        assertEquals(1, rig.log.rounds().size)

        assertTrue(rig.runner.stopGoal(goal.id))
        advanceUntilIdle()

        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertEquals(GoalCause.USER_STOPPED, rig.goal().cause)
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(rig.log.taskIdOf(1)).last())
        assertEquals(1, rig.log.rounds().size)
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun stopGoalBetweenTheEndOfARoundAndTheAdmissionOfTheNextOneStillStopsEverything() = runnerTest { scope ->
        val rig = rig(scope)
        var stopped = false
        rig.goals.afterMove = { goal, move ->
            // The goal step has moved the goal to round 2 and has not queued the round yet: the user taps Stop goal right now.
            if (!stopped && move.status == GoalStatus.ACTIVE && move.round == 2) {
                stopped = true
                assertTrue(rig.runner.stopGoal(goal.id))
            }
        }
        rig.start()
        advanceUntilIdle()

        assertTrue(stopped)
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertEquals(listOf(1), rig.log.rounds().map { it.round })
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun theChatsStopAcceptedWhileTheRoundClosesPausesTheGoalAndNoNextRoundRuns() = runnerTest { scope ->
        val rig = rig(scope)
        var stopped = false
        // Past the last check of the task, in its closing: the end of the round is being stored when the user taps Stop.
        rig.log.beforeAppend = { event ->
            if (!stopped && event is TaskEvent.TaskFinished) {
                stopped = true
                rig.runner.cancel(event.taskId)
            }
        }
        rig.start()
        advanceUntilIdle()

        assertTrue(stopped)
        assertEquals(listOf(GoalStatus.PAUSED, GoalCause.CANCELLED, 1), rig.goal().let { listOf(it.status, it.cause, it.round) })
        assertEquals(1, rig.log.rounds().size)
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun theChatsStopThatLandsAfterTheNextRoundWasAdmittedPausesTheGoalAndCancelsThatRound() = runnerTest { scope ->
        val rig = rig(scope)
        var stopped = false
        // Round 2 is queued and the goal step is done; the round that ended is still in the runner's tasks.
        rig.log.afterCompleted = { completed ->
            if (!stopped && (completed.origin as? Origin.Goal)?.round == 1) {
                stopped = true
                rig.runner.cancel(completed.taskId)
            }
        }
        rig.start()
        advanceUntilIdle()

        assertTrue(stopped)
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.CANCELLED, rig.goal().cause)
        assertEquals(listOf(1, 2), rig.log.rounds().map { it.round })
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(rig.log.taskIdOf(2)).last())
        // Only round 1 did any work, and nobody was told.
        assertEquals(1, rig.ran.size)
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun aStopDuringTheNextRoundsQueueingIsSeenByTheGoalStepAfterwards() = runnerTest { scope ->
        val rig = rig(scope)
        var stopped = false
        // Between the goal's move to round 2 and the queueing of that round.
        rig.goals.afterMove = { _, move ->
            if (!stopped && move.status == GoalStatus.ACTIVE && move.round == 2) {
                stopped = true
                rig.runner.cancel(rig.log.taskIdOf(1))
            }
        }
        rig.start()
        advanceUntilIdle()

        assertTrue(stopped)
        assertEquals(listOf(GoalStatus.PAUSED, GoalCause.CANCELLED), rig.goal().let { listOf(it.status, it.cause) })
        assertEquals(1, rig.ran.size)
        assertTrue(rig.ended.isEmpty())
    }

    @Test
    fun aGoalTheRoundItselfEndedKeepsItsStatusWhenTheStopComesWhileItCloses() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, step, _ -> if (step == 0) listOf(report("done", "all done")) else emptyList() })
        var stopped = false
        rig.log.beforeAppend = { event ->
            if (!stopped && event is TaskEvent.TaskFinished) {
                stopped = true
                rig.runner.cancel(event.taskId)
            }
        }
        rig.start()
        advanceUntilIdle()

        assertTrue(stopped)
        assertEquals(listOf(GoalStatus.DONE, GoalCause.AGENT_REPORT), rig.goal().let { listOf(it.status, it.cause) })
        assertEquals(1, rig.log.rounds().size)
    }

    @Test
    fun stopGoalEndsTheGoalAlsoWhenItsRoundIsQueuedBehindAnotherTask() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && (round == null || round == 1)) listOf(WORK) else emptyList() })
        val first = CompletableDeferred<Unit>()
        rig.work.gate = first
        val goal = rig.start()
        runCurrent()
        // The user's own message waits behind round 1 and then holds the queue, so round 2 is queued behind it.
        val userTask = rig.runner.submit(TaskRequest(Origin.User, goal.conversationId, "hello"))
        val second = CompletableDeferred<Unit>()
        rig.work.gate = second
        first.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2), rig.log.rounds().map { it.round })
        assertEquals(2, rig.goal().round)

        assertTrue(rig.runner.stopGoal(goal.id))
        second.complete(Unit)
        advanceUntilIdle()

        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        val roundTwo = rig.log.rows.entries.first { (it.value.origin as? Origin.Goal)?.round == 2 }.key
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(roundTwo).last())
        assertIs<TaskEvent.TaskFinished>(rig.log.eventsOf(userTask).last())
        assertEquals(listOf(1, 2), rig.log.rounds().map { it.round })
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun stopGoalEndsTheGoalWhoseRoundWaitsOnAnOpenCardAndNoLaterRoundRuns() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round != null) listOf("web_post" to "{}") else emptyList() })
        val goal = rig.start()
        runCurrent()
        assertEquals(1, rig.cards().size)
        assertFalse(rig.runner.busy.value)

        assertTrue(rig.runner.stopGoal(goal.id))
        advanceUntilIdle()

        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(rig.log.taskIdOf(1)).last())
        assertTrue(rig.runner.pendingApprovals.value.isEmpty())
        assertTrue(rig.ran.isEmpty())
        assertEquals(1, rig.log.rounds().size)
        assertTrue(rig.ended.isEmpty())
    }

    @Test
    fun stopGoalOnAPausedOrBlockedGoalEndsItAndOnAFinishedGoalChangesNothing() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, _, _ -> emptyList() })
        val goal = rig.start()
        advanceUntilIdle()
        // Three rounds without a tool call: blocked.
        assertEquals(GoalStatus.BLOCKED, rig.goal().status)
        assertTrue(rig.runner.stopGoal(goal.id))
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertTrue(rig.runner.stopGoal(goal.id))
        rig.goals.seed(rig.goal().copy(status = GoalStatus.DONE))
        assertFalse(rig.runner.stopGoal(goal.id))
        assertEquals(GoalStatus.DONE, rig.goal().status)
        assertFalse(rig.runner.stopGoal("missing"))
    }

    @Test
    fun theChatsOwnStopCancelsTheRoundAndPausesTheGoalWithoutAnyNotification() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        rig.runner.cancel(rig.log.taskIdOf(1))
        advanceUntilIdle()

        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.CANCELLED, rig.goal().cause)
        assertEquals(1, rig.goal().round)
        assertEquals(1, rig.log.rounds().size)
        assertTrue(rig.ended.isEmpty())
        assertFalse(rig.runner.busy.value)

        // Resume takes the next number and goes on.
        rig.work.gate = null
        assertTrue(rig.runner.resumeGoal(goal.id))
        advanceUntilIdle()
        assertEquals(listOf(1, 2, 3), rig.log.rounds().map { it.round }.take(3))
    }

    @Test
    fun pauseCancelsTheRoundWithoutANotificationAndLeavesAQueuedMessageAlone() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round != null) listOf(WORK) else emptyList() })
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        val mine = rig.runner.submit(TaskRequest(Origin.User, "chat", "one more thing"))

        assertTrue(rig.runner.pauseGoal(goal.id))
        advanceUntilIdle()

        assertEquals(listOf<Any?>(GoalStatus.PAUSED, GoalCause.CANCELLED, 1), rig.goal().let { listOf(it.status, it.cause, it.round) })
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(rig.log.taskIdOf(1)).last())
        assertIs<TaskEvent.TaskFinished>(rig.log.eventsOf(mine).last())
        assertEquals(1, rig.log.rounds().size)
        assertTrue(rig.ended.isEmpty())
        // Pausing a paused goal is no change; one that is over cannot be paused.
        assertTrue(rig.runner.pauseGoal(goal.id))
        assertTrue(rig.runner.stopGoal(goal.id))
        assertFalse(rig.runner.pauseGoal(goal.id))
        assertFalse(rig.runner.pauseGoal("missing"))
    }

    @Test
    fun pauseAlsoStopsTheAnswerToAMessageBetweenTwoRounds() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, step, _ -> if (step == 0) listOf(WORK) else emptyList() })
        val firstRound = CompletableDeferred<Unit>()
        rig.work.gate = firstRound
        val goal = rig.start()
        runCurrent()
        val mine = rig.runner.submit(TaskRequest(Origin.User, "chat", "one more thing"))
        rig.work.gate = CompletableDeferred()
        firstRound.complete(Unit)
        runCurrent()

        assertTrue(rig.runner.pauseGoal(goal.id))
        advanceUntilIdle()

        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertIs<TaskEvent.TaskFinished>(rig.log.eventsOf(rig.log.taskIdOf(1)).last())
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(mine).last())
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun pauseStopsAMessageThatJustLeftTheQueue() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round != null) listOf(WORK) else emptyList() })
        val firstRound = CompletableDeferred<Unit>()
        rig.work.gate = firstRound
        val goal = rig.start()
        runCurrent()
        val mine = rig.runner.submit(TaskRequest(Origin.User, "chat", "one more thing"))
        // Runs inside the very step that takes the message from the queue, before it has a job.
        scope.launch(UnconfinedTestDispatcher(testScheduler)) {
            rig.runner.active.first { it?.taskId == mine }
            rig.runner.pauseGoal(goal.id)
        }
        firstRound.complete(Unit)
        advanceUntilIdle()

        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(mine).last())
    }

    @Test
    fun aTextChangedWhileTheReportIsBeingStoredKeepsTheGoalGoing() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, step, _ -> if (step == 0) listOf(report("done", "All done.")) else emptyList() })
        val goal = rig.start("Old text")
        rig.goals.beforeMove = { move ->
            if (move.status == GoalStatus.DONE && rig.goal().text == "Old text") rig.goals.setGoalText(goal.id, "New text")
        }
        advanceUntilIdle()
        assertEquals(listOf<String?>("Old text", "New text"), rig.log.all<TaskEvent.UserMessage>().map { GoalRound.goalText(it.text) })
        assertEquals(listOf(GoalStatus.DONE, 2), rig.goal().let { listOf(it.status, it.round) })
    }

    @Test
    fun anEditedTextReachesTheNextRoundAndAReportAboutTheOldOneDoesNotEndTheGoal() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, step, _ -> if (step == 0) listOf(WORK, report("done", "All done.")) else emptyList() })
        val gate = CompletableDeferred<Unit>()
        rig.work.gate = gate
        val goal = rig.start("Old text")
        runCurrent()
        assertFalse(rig.runner.editGoal(goal.id, "  "))
        assertFalse(rig.runner.editGoal(goal.id, "x".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS + 1)))
        assertTrue(rig.runner.editGoal(goal.id, " New text "))
        gate.complete(Unit)
        advanceUntilIdle()

        val texts = rig.log.all<TaskEvent.UserMessage>().map { GoalRound.goalText(it.text) }
        assertEquals(listOf<String?>("Old text", "New text"), texts)
        assertEquals(GoalStatus.DONE, rig.goal().status)
        assertEquals(2, rig.goal().round)
        // A goal that is over keeps its words.
        assertFalse(rig.runner.editGoal(goal.id, "Too late"))
        assertEquals("New text", rig.goal().text)
    }

    @Test
    fun aGoalInAPlainChatRunsWithoutProjectNotes() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 2 -> listOf(report("done", "ok"))
                else -> listOf(WORK)
            }
        })
        val goal = rig.start("Find the bug", chat = "plain")
        advanceUntilIdle()

        assertNull(goal.projectId)
        assertEquals("plain", goal.conversationId)
        assertEquals(GoalStatus.DONE, rig.goal().status)
        val round = rig.requests.first { roundOf(it) == 1 }
        assertTrue("goal_update" in round.tools.map { it.name } && "memory_update" !in round.tools.map { it.name })
        assertTrue(round.messages.none { "PROGRESS.md" in it.content })
    }

    @Test
    fun plainChatsHaveTheirOwnGoalsAndTheChatsOfAProjectShareOne() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        rig.start(chat = "chat")
        runCurrent()
        assertEquals(GoalStart.AlreadyActive, rig.runner.startGoal("second", "Another chat of the project"))
        val plain = rig.start(chat = "plain")
        assertEquals(GoalStart.AlreadyActive, rig.runner.startGoal("plain", "The same chat"))
        assertEquals(GoalStatus.ACTIVE, rig.goals.get(plain.id).status)
    }

    @Test
    fun theFilesOfAGoalComeWithItsFirstRoundOnlyAndARefusedFileLeavesNoGoalBehind() = runnerTest { scope ->
        val file = StagedAttachment("plan.pdf", "application/pdf", 3, "staged/plan.pdf")
        val files = FakeAttachments()
        val rig = rig(scope, attachments = files, plan = { round, step, _ ->
            if (step > 0) emptyList() else if (round == 2) listOf(report("done", "ok")) else listOf(WORK)
        })
        rig.runner.startGoal("plain", "Follow the plan", listOf(file))
        advanceUntilIdle()
        assertEquals(listOf(listOf("plan.pdf"), emptyList()), rig.log.all<TaskEvent.UserMessage>().map { m -> m.attachments.map { it.name } })
        assertEquals(GoalStatus.DONE, rig.goal().status)

        files.refuse = AttachmentFailure.TOO_BIG
        assertFailsWith<AttachmentException> { rig.runner.startGoal("plain", "Again", listOf(file)) }
        advanceUntilIdle()
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertEquals(2, rig.log.rounds().size)
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun filesOfAGoalThatCannotBeStoredAsStartedAreNotTakenAndTheGoalEnds() = runnerTest { scope ->
        val rig = rig(scope, attachments = FakeAttachments())
        rig.goals.beforeMove = { if (it.status == GoalStatus.ACTIVE) throw IOException("write failed") }
        val file = StagedAttachment("plan.pdf", "application/pdf", 3, "staged/plan.pdf")
        assertFailsWith<IOException> { rig.runner.startGoal("plain", "Follow the plan", listOf(file)) }
        advanceUntilIdle()
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertTrue(rig.log.rounds().isEmpty())
    }

    // ---- Resume, blocked, the limit ----

    @Test
    fun threeRoundsWithoutAToolCallBlockTheGoalAndAResumedGoalCountsThreeFreshRounds() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, _, _ -> emptyList() })
        val goal = rig.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.BLOCKED, rig.goal().status)
        assertEquals(GoalCause.NO_TOOL_CALLS, rig.goal().cause)
        assertEquals(3, rig.goal().round)
        assertEquals(1, rig.ended.size)

        // Resume at 4: it must not block again after one round, but after three.
        assertTrue(rig.runner.resumeGoal(goal.id))
        advanceUntilIdle()
        assertEquals(GoalStatus.BLOCKED, rig.goal().status)
        assertEquals(6, rig.goal().round)
        assertEquals(4, rig.goal().countFromRound)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), rig.log.rounds().map { it.round })
        assertEquals(2, rig.ended.size)
    }

    @Test
    fun aGoalAtItsLastRoundEndsWithTheLimitAndAResumeAtTheLimitUsesNoMoreRounds() = runnerTest { scope ->
        val rig = rig(scope)
        val seeded = ProjectGoal("g-old", "p1", "Long work", "chat", GoalStatus.PAUSED, round = 255, countFromRound = 200)
        rig.goals.seed(seeded)
        assertTrue(rig.runner.resumeGoal(seeded.id))
        advanceUntilIdle()

        assertEquals(GoalStatus.LIMIT_REACHED, rig.goals.get(seeded.id).status)
        assertEquals(GoalCause.ROUND_LIMIT, rig.goals.get(seeded.id).cause)
        assertEquals(256, rig.goals.get(seeded.id).round)
        assertEquals(listOf(256), rig.log.rounds().map { it.round })
        assertEquals(listOf(seeded.id), rig.ended.map { it.id })

        val used = ProjectGoal("g-used", "p2", "x", "chat", GoalStatus.BLOCKED, round = 256)
        rig.goals.seed(used)
        assertFalse(rig.runner.resumeGoal(used.id))
        assertEquals(GoalStatus.LIMIT_REACHED, rig.goals.get(used.id).status)
        assertEquals(1, rig.log.rounds().size)
    }

    @Test
    fun resumeOnlyWorksOnAPausedOrBlockedGoalAndNeverNextToAnActiveOne() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        assertFalse(rig.runner.resumeGoal(goal.id))
        assertFalse(rig.runner.resumeGoal("missing"))
        // A paused goal of the same project cannot be made active beside an active one.
        rig.goals.seed(ProjectGoal("g-old", "p1", "old", "second", GoalStatus.PAUSED, round = 2))
        assertFalse(rig.runner.resumeGoal("g-old"))
        assertEquals(GoalStatus.PAUSED, rig.goals.get("g-old").status)
        assertEquals(1, rig.log.rounds().size)
    }

    // ---- Starting a goal ----

    @Test
    fun startGoalRefusesWhenAGoalIsActiveTheTextDoesNotFitOrTheChatIsGone() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        rig.start()
        runCurrent()
        assertEquals(GoalStart.AlreadyActive, rig.runner.startGoal("chat", "Another goal"))
        assertEquals(GoalStart.Unavailable, rig.runner.startGoal("nowhere", "x"))
        assertEquals(GoalStart.Unavailable, rig.runner.startGoal("plain", "   "))
        assertEquals(GoalStart.Unavailable, rig.runner.startGoal("plain", "x".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS + 1)))
        rig.goals.deleting += "p1"
        assertEquals(GoalStart.Unavailable, rig.runner.startGoal("second", "x"))
        assertEquals(1, rig.goals.goals.size)
    }

    @Test
    fun aNewGoalStopsThePausedOrBlockedOneOfItsChatAndLeavesThoseOfOtherChats() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round == 1) listOf(report("done", "d")) else emptyList() })
        rig.goals.seed(ProjectGoal("g-old", "p1", "old", "chat", GoalStatus.BLOCKED, round = 3))
        rig.goals.seed(ProjectGoal("g-other", "p1", "other", "second", GoalStatus.PAUSED, round = 3))
        val fresh = rig.start("New goal")
        advanceUntilIdle()
        assertEquals(GoalStatus.STOPPED, rig.goals.get("g-old").status)
        assertEquals(GoalStatus.PAUSED, rig.goals.get("g-other").status)
        assertEquals(GoalStatus.DONE, rig.goals.get(fresh.id).status)
        assertEquals(listOf(1), rig.log.rounds().map { it.round })
    }

    @Test
    fun theFirstRoundThatCannotBeQueuedPausesTheGoalWithTheReasonAndNotifiesOnce() = runnerTest { scope ->
        val rig = rig(scope)
        // The chat has no usable workspace, as in a project that is being deleted.
        rig.goals.afterMove = { goal, move ->
            if (move.round == 1) rig.workspaces.remove(goal.conversationId)
        }
        val started = rig.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, rig.goals.get(started.id).status)
        assertEquals(GoalCause.NOT_STARTED, rig.goals.get(started.id).cause)
        assertEquals(1, rig.goals.get(started.id).round)
        assertTrue(rig.log.rounds().isEmpty())
        assertEquals(listOf(GoalStatus.PAUSED), rig.ended.map { it.status })
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun aRoundThatNeedsAStoreThatBrokeIsPausedAndNeverLeavesTheGoalActiveWithoutATask() = runnerTest { scope ->
        val rig = rig(scope)
        rig.goals.failReads = false
        rig.log.refuse = { it is TaskEvent.TaskFinished && rig.log.rows.size >= 1 }
        rig.start()
        advanceUntilIdle()
        // The end of round 1 could not be stored: the task is closed as failed if that works, otherwise the goal is paused directly.
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(1, rig.log.rounds().size)
        assertEquals(1, rig.ended.size)

        val second = rig(scope)
        second.log.refuse = { it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed }
        second.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, second.goal().status)
        assertEquals(1, second.log.rounds().size)
        assertEquals(1, second.ended.size)
        assertFalse(second.runner.busy.value)
    }

    @Test
    fun aGoalThatCannotBeReadAtTheEndOfARoundIsPausedAndNothingRunsOn() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.onRun = { rig.goals.failReads = true }
        rig.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.TASK_FAILED, rig.goal().cause)
        assertEquals(1, rig.log.rounds().size)
        // The goal cannot be read, so there is nothing to tell the user about; the page shows the paused goal.
        assertEquals(0, rig.ended.size)
        assertFalse(rig.runner.busy.value)
    }

    @Test
    fun aNextRoundThatCannotBeCheckedForAdmissionPausesTheGoalAsNotStarted() = runnerTest { scope ->
        val rig = rig(scope)
        rig.goals.afterMove = { _, move -> if (move.round == 2) rig.goals.failReads = true }
        rig.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.NOT_STARTED, rig.goal().cause)
        assertEquals(2, rig.goal().round)
        assertEquals(1, rig.log.rounds().size)
        // The goal cannot be read, so there is nothing to tell the user about; the page shows the paused goal.
        assertEquals(0, rig.ended.size)
        assertFalse(rig.runner.busy.value)
    }

    // ---- Approvals ----

    @Test
    fun noRoundStartsWhileACardIsOpenAndAnApprovalGoesOn() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 1 -> listOf("web_post" to "{}")
                else -> listOf(report("done", "d"))
            }
        })
        rig.start()
        runCurrent()
        assertEquals(1, rig.cards().size)
        assertEquals(1, rig.log.rounds().size)
        assertFalse(rig.runner.busy.value)
        advanceTimeBy(60_000)
        assertEquals(1, rig.log.rounds().size)
        assertEquals(GoalStatus.ACTIVE, rig.goal().status)

        assertTrue(rig.runner.resolve(rig.cards().single().approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertEquals(listOf("post@${rig.goal().conversationId}"), rig.ran)
        assertEquals(GoalStatus.DONE, rig.goal().status)
        assertEquals(listOf(1, 2), rig.log.rounds().map { it.round })
    }

    @Test
    fun blockingTheToolInTheProjectOnTheCardGoesOnAndADeclinePausesWithANotification() = runnerTest { scope ->
        val posting: (Int?, Int, String) -> List<Pair<String, String>> = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 1 -> listOf("web_post" to "{}")
                else -> listOf(report("done", "d"))
            }
        }
        val blocked = rig(scope, plan = posting)
        blocked.start()
        runCurrent()
        assertTrue(blocked.runner.resolve(blocked.cards().single().approval.id, ApprovalDecision.BLOCK_FOR_PROJECT))
        advanceUntilIdle()
        assertTrue(blocked.ran.isEmpty())
        assertEquals(GoalStatus.DONE, blocked.goal().status)
        assertEquals(2, blocked.log.rounds().size)

        val declined = rig(scope, plan = posting)
        declined.start()
        runCurrent()
        assertTrue(declined.runner.resolve(declined.cards().single().approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, declined.goal().status)
        assertEquals(GoalCause.APPROVAL_DECLINED, declined.goal().cause)
        assertEquals(1, declined.log.rounds().size)
        assertEquals(1, declined.ended.size)
        assertFalse(declined.runner.busy.value)
    }

    @Test
    fun anExpiredCardPausesTheGoalWithOneNotification() = runnerTest { scope ->
        val rig = rig(scope, plan = { _, step, _ -> if (step == 0) listOf("web_post" to "{}") else emptyList() })
        rig.start()
        runCurrent()
        advanceTimeBy(12 * 60 * 60 * 1_000L + 1)
        runCurrent()
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.APPROVAL_EXPIRED, rig.goal().cause)
        assertEquals(1, rig.ended.size)
        assertEquals(1, rig.log.rounds().size)
    }

    @Test
    fun aFailedRoundPausesTheGoalAndNotifiesOnce() = runnerTest { scope ->
        val rig = rigWithFailingModel(scope)
        rig.start()
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.TASK_FAILED, rig.goal().cause)
        assertEquals(1, rig.ended.size)
        assertEquals(1, rig.log.rounds().size)
    }

    private fun TestScope.rigWithFailingModel(scope: CoroutineScope): Rig {
        val workspaces = mutableMapOf<String, ConversationWorkspace>("chat" to ConversationWorkspace.Project("ws-1", "p1"))
        val goals = FakeProjectGoals().also { it.chat("chat", "p1") }
        val log = GoalLog()
        val ended = mutableListOf<ProjectGoal>()
        val work = WorkTool(mutableListOf())
        val runner = TaskRunner(
            LlmPort { flow { emit(LlmChunk.Failed(LlmError.Network)) } }, log, scope, Clock { 5L }, GoalIds(),
            ToolRegistry(listOf(ToolProvider { listOf(work) })),
            resolveWorkspace = { workspaces[it] }, zoneId = { null }, projectGoals = goals, onGoalEnded = { ended += it },
        )
        runCurrent()
        return Rig(runner, log, goals, FakeProjectMemory(), FakeRules(), work, mutableListOf(), mutableListOf(), ended, mutableListOf(), mutableListOf(), workspaces)
    }

    // ---- A restart (AD-22, AD-35) ----

    /** Ends the process: nothing it still does reaches the stores, and a new runner takes over their content. */
    private fun TestScope.killed(process: Job, rig: Rig) {
        rig.log.frozen = true
        rig.goals.frozen = true
        process.cancel()
        runCurrent()
        rig.log.frozen = false
        rig.goals.frozen = false
    }

    private fun TestScope.process(scope: CoroutineScope): Pair<Job, CoroutineScope> {
        val job = Job(scope.coroutineContext[Job])
        return job to CoroutineScope(scope.coroutineContext + job)
    }

    @Test
    fun aGoalWhoseRoundWasRunningWhenTheAppDiedIsPausedAtTheNextStartAndTheTaskIsClosed() = runnerTest { scope ->
        val (job, first) = process(scope)
        val before = rig(first)
        before.work.gate = CompletableDeferred()
        val goal = before.start()
        runCurrent()
        assertEquals(1, before.log.rounds().size)
        killed(job, before)

        val after = rig(scope, previous = before)
        advanceUntilIdle()

        assertEquals(GoalStatus.PAUSED, after.goals.get(goal.id).status)
        assertEquals(GoalCause.APP_RESTARTED, after.goals.get(goal.id).cause)
        assertEquals(1, after.goals.get(goal.id).round)
        assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(after.log.eventsOf(after.log.taskIdOf(1)).last()).reason)
        assertEquals(1, after.log.rounds().size)
        assertFalse(after.runner.busy.value)
        // Resume goes on with round 2 in the same chat.
        after.work.gate = null
        assertTrue(after.runner.resumeGoal(goal.id))
        advanceUntilIdle()
        assertEquals(2, after.log.rounds().first { it.round == 2 }.round)
    }

    @Test
    fun aGoalThatWasActiveBetweenTwoRoundsWithNoTaskIsPausedAtTheNextStart() = runnerTest { scope ->
        // The process died after the goal moved to round 2 and before round 2 was queued: no task of the goal exists.
        val rig = rig(scope, seed = listOf(ProjectGoal("g-between", "p1", "Long work", "chat", GoalStatus.ACTIVE, round = 2, countFromRound = 1)))
        advanceUntilIdle()

        val goal = rig.goals.get("g-between")
        assertEquals(listOf(GoalStatus.PAUSED, GoalCause.APP_RESTARTED, 2), listOf(goal.status, goal.cause, goal.round))
        assertTrue(rig.log.rounds().isEmpty())
        assertEquals(listOf("g-between"), rig.ended.map { it.id })
    }

    @Test
    fun aRoundWaitingOnACardSurvivesARestartAsActiveAndRoundTwoFollowsTheAnswer() = runnerTest { scope ->
        val plan: (Int?, Int, String) -> List<Pair<String, String>> = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == 1 -> listOf("web_post" to "{}")
                else -> listOf(report("done", "d"))
            }
        }
        val (job, first) = process(scope)
        val before = rig(first, plan = plan)
        val goal = before.start()
        runCurrent()
        assertEquals(1, before.cards().size)
        killed(job, before)

        val after = rig(scope, previous = before, plan = plan)
        runCurrent()
        assertEquals(GoalStatus.ACTIVE, after.goal().status)
        assertEquals(1, after.runner.pendingApprovals.value.size)
        assertEquals(1, after.log.rounds().size)

        assertTrue(after.runner.resolve(after.runner.pendingApprovals.value.values.single().event.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertEquals(listOf("post@${goal.conversationId}"), after.ran)
        assertEquals(GoalStatus.DONE, after.goal().status)
        assertEquals(listOf(1, 2), after.log.rounds().map { it.round })
    }

    @Test
    fun aProposingTaskThatCameBackOnALaterCardKeepsItsGoalActiveAndRoundOneFollowsItsEnd() = runnerTest { scope ->
        val plan: (Int?, Int, String) -> List<Pair<String, String>> = { round, step, _ ->
            when {
                round != null -> listOf(report("done", "d")).takeIf { step == 0 }.orEmpty()
                step == 0 -> listOf(propose("Do it"))
                step == 1 -> listOf("web_post" to "{}")
                else -> emptyList()
            }
        }
        val (job, first) = process(scope)
        val before = rig(first, plan = plan)
        before.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(before.runner.resolve(before.cards().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(2, before.cards().size)
        assertEquals(GoalStatus.ACTIVE, before.goal().status)
        killed(job, before)

        val after = rig(scope, previous = before, plan = plan)
        runCurrent()
        assertEquals(GoalStatus.ACTIVE, after.goal().status)
        assertEquals(0, after.goal().round)
        assertTrue(after.log.rounds().isEmpty())

        assertTrue(after.runner.resolve(after.runner.pendingApprovals.value.values.single().event.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertEquals(GoalStatus.DONE, after.goal().status)
        assertEquals(listOf(1), after.log.rounds().map { it.round })
    }

    @Test
    fun aProposingTaskThatDidNotComeBackLeavesItsGoalPausedAtTheNextStart() = runnerTest { scope ->
        val plan: (Int?, Int, String) -> List<Pair<String, String>> = { round, step, _ ->
            when {
                round != null -> emptyList()
                step == 0 -> listOf(propose("Do it"))
                step == 1 -> listOf(WORK)
                else -> emptyList()
            }
        }
        val (job, first) = process(scope)
        val before = rig(first, plan = plan)
        before.work.gate = CompletableDeferred()
        before.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(before.runner.resolve(before.cards().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(GoalStatus.ACTIVE, before.goal().status)
        killed(job, before)

        val after = rig(scope, previous = before, plan = plan)
        advanceUntilIdle()
        assertEquals(GoalStatus.PAUSED, after.goal().status)
        assertEquals(GoalCause.APP_RESTARTED, after.goal().cause)
        assertTrue(after.log.rounds().isEmpty())
    }

    // ---- goal_propose ----

    @Test
    fun anApprovedProposalMakesTheGoalActiveInTheSameChatAndRoundOneFollowsWhenThatTaskEnds() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                step > 0 -> emptyList()
                round == null -> listOf(propose("Port the app to the new API"))
                else -> listOf(report("done", "ported"))
            }
        })
        val task = rig.runner.submit(TaskRequest(Origin.User, "chat", "please do it over many rounds"))
        runCurrent()
        val card = rig.cards().single()
        assertEquals("Port the app to the new API", (card.approval.call.description.args["goal"] as JsonPrimitive).content)
        assertEquals(RiskAssessment.PERSISTENT, card.approval.risk)
        assertTrue(rig.goals.goals.isEmpty())
        val busyAtCard = rig.busy.size

        assertTrue(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        val goal = rig.goal()
        assertEquals("chat", goal.conversationId)
        assertEquals(GoalStatus.DONE, goal.status)
        assertEquals(1, goal.round)
        assertEquals(listOf(1), rig.log.rounds().map { it.round })
        assertEquals(GoalCreated(goal.id), rig.log.all<TaskEvent.ToolResult>().first().outcome.effect)
        assertIs<TaskEvent.TaskFinished>(rig.log.eventsOf(task).last())
        assertEquals(listOf(true, false), rig.busy.drop(busyAtCard))
    }

    @Test
    fun theProposalCardAlwaysShowsAndNeverOffersAlwaysAllowWhateverTheProjectsRulesSay() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round == null) listOf(propose("Do it")) else emptyList() })
        rig.rules.put("p1", "goal_propose", ProjectRuleEffect.ALLOW)
        rig.rules.put("p1", "shell", ProjectRuleEffect.ALLOW)
        rig.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        val card = rig.cards().single()
        assertEquals(listOf(ApprovalDecision.APPROVE, ApprovalDecision.DENY, ApprovalDecision.BLOCK_FOR_PROJECT), card.offered)
        assertTrue(rig.goals.goals.isEmpty())
        assertFalse(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_PROJECT))
    }

    @Test
    fun aDeclinedProposalSetsNoGoalAndABlockedOneRefusesTheCallAndTheTaskGoesOn() = runnerTest { scope ->
        val proposing: (Int?, Int, String) -> List<Pair<String, String>> = { round, step, _ ->
            if (step == 0 && round == null) listOf(propose("Do it")) else emptyList()
        }
        val declined = rig(scope, plan = proposing)
        declined.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(declined.runner.resolve(declined.cards().single().approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()
        assertTrue(declined.goals.goals.isEmpty())
        assertTrue(declined.log.rounds().isEmpty())

        val blocked = rig(scope, plan = proposing)
        blocked.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(blocked.runner.resolve(blocked.cards().single().approval.id, ApprovalDecision.BLOCK_FOR_PROJECT))
        advanceUntilIdle()
        assertTrue(blocked.goals.goals.isEmpty())
        assertEquals(ProjectRuleEffect.BLOCK, blocked.rules.effect("p1", "goal_propose"))
        // With the rule in place the next proposal is refused without a card.
        blocked.runner.submit(TaskRequest(Origin.User, "chat", "again"))
        advanceUntilIdle()
        assertEquals(1, blocked.cards().size)
        assertTrue(blocked.goals.goals.isEmpty())
    }

    @Test
    fun aProposalWhileAGoalIsActiveGivesAnErrorResultAndNoSecondGoal() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                round != null && round >= 3 -> listOf(report("done", "d")).takeIf { step == 0 }.orEmpty()
                round != null -> listOf(WORK).takeIf { step == 0 }.orEmpty()
                step == 0 -> listOf(propose("Second goal"))
                else -> emptyList()
            }
        })
        val gate = CompletableDeferred<Unit>()
        rig.work.gate = gate
        rig.start("First goal")
        runCurrent()
        // The user's message waits behind round 1 and runs before round 2; it proposes another goal while the first one is active.
        rig.runner.submit(TaskRequest(Origin.User, "chat", "propose another"))
        // Round 2 holds on its own gate, so the goal is still active when the user answers the card.
        val second = CompletableDeferred<Unit>()
        rig.work.gate = second
        gate.complete(Unit)
        runCurrent()
        val card = rig.cards().single()
        // The approved call resumes behind round 2, which is running; round 3 is queued after it.
        assertTrue(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
        rig.work.gate = null
        second.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, rig.goals.goals.size)
        val result = rig.log.all<TaskEvent.ToolResult>().first { it.outcome.effect == null && it.callId == card.approval.call.call.id }
        assertEquals(false, result.outcome.succeeded)
        assertEquals(GoalStatus.DONE, rig.goal().status)
    }

    @Test
    fun aLaterDeclinedCardInTheTaskThatProposedTheGoalPausesTheGoal() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                round != null -> listOf(report("done", "d")).takeIf { step == 0 }.orEmpty()
                step == 0 -> listOf(propose("Do it"))
                step == 1 -> listOf("web_post" to "{}")
                else -> emptyList()
            }
        })
        rig.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(rig.runner.resolve(rig.cards().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(2, rig.cards().size)
        assertTrue(rig.runner.resolve(rig.cards().last().approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()

        assertEquals(GoalStatus.PAUSED, rig.goal().status)
        assertEquals(GoalCause.APPROVAL_DECLINED, rig.goal().cause)
        assertEquals(0, rig.goal().round)
        assertTrue(rig.log.rounds().isEmpty())
        assertEquals(1, rig.ended.size)
    }

    @Test
    fun stopGoalAlsoCancelsTheTaskThatProposedItWhileItIsStillRunning() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ ->
            when {
                round != null -> emptyList()
                step == 0 -> listOf(propose("Do it"))
                step == 1 -> listOf(WORK)
                else -> emptyList()
            }
        })
        rig.work.gate = CompletableDeferred()
        val task = rig.runner.submit(TaskRequest(Origin.User, "chat", "go"))
        runCurrent()
        assertTrue(rig.runner.resolve(rig.cards().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        val goal = rig.goal()
        assertEquals(0, goal.round)
        assertTrue(rig.runner.stopGoal(goal.id))
        advanceUntilIdle()
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertIs<TaskEvent.TaskCancelled>(rig.log.eventsOf(task).last())
        assertTrue(rig.log.rounds().isEmpty())
    }

    @Test
    fun theToolsAreOfferedOnlyWhereTheyBelong() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (step == 0 && round == 1) listOf(report("done", "d")) else emptyList() })
        rig.runner.submit(TaskRequest(Origin.User, "chat", "in a project"))
        rig.runner.submit(TaskRequest(Origin.Continue("old"), "chat", "continue"), "continue:old")
        rig.runner.submit(TaskRequest(Origin.User, "plain", "plain chat"))
        rig.runner.submit(TaskRequest(Origin.Scheduled("s1"), "chat", "scheduled"), "run-1")
        advanceUntilIdle()
        rig.start()
        advanceUntilIdle()

        fun names(request: LlmRequest) = request.tools.map { it.name }
        val project = rig.requests.first { it.messages.last { m -> m.role == Role.USER }.content == "in a project" }
        assertTrue("goal_propose" in names(project) && "goal_update" !in names(project))
        val continued = rig.requests.first { it.messages.last { m -> m.role == Role.USER }.content == "continue" }
        assertTrue("goal_propose" in names(continued))
        val plain = rig.requests.first { it.messages.last { m -> m.role == Role.USER }.content == "plain chat" }
        assertTrue("goal_propose" in names(plain) && "goal_update" !in names(plain) && "memory_update" !in names(plain))
        val scheduled = rig.requests.first { it.messages.last { m -> m.role == Role.USER }.content == "scheduled" }
        assertTrue(names(scheduled).none { it.startsWith("goal_") })
        val round = rig.requests.first { roundOf(it) == 1 }
        assertTrue("goal_update" in names(round) && "goal_propose" !in names(round))
        assertTrue(round.messages.first().content.contains("goal_update"))
        assertFalse(project.messages.first().content.contains("one round of this chat's goal"))
    }

    @Test
    fun withoutAGoalPortThereAreNoGoalToolsAndNoGoalStart() = runnerTest { scope ->
        val rig = rig(scope, withGoals = false)
        rig.runner.submit(TaskRequest(Origin.User, "chat", "hello"))
        advanceUntilIdle()
        assertTrue(rig.requests.all { r -> r.tools.none { it.name.startsWith("goal_") } })
        assertFailsWith<IllegalStateException> { rig.runner.startGoal("chat", "x") }
    }

    @Test
    fun noCallerCanSubmitARoundOfAGoalOnlyTheRunnerStartsThem() = runnerTest { scope ->
        val rig = rig(scope)
        val request = TaskRequest(Origin.Goal("g1", 1), "chat", "round")
        assertFailsWith<IllegalArgumentException> { rig.runner.submit(request) }
        assertFailsWith<IllegalArgumentException> { rig.runner.submit(request, "goal:g1:1") }
        assertTrue(rig.log.rows.isEmpty())
    }

    // ---- Deleting the chat or project of a goal ----

    @Test
    fun deletingTheChatOfARunningGoalStopsItAndWaitsForItsRoundOutsideTheGate() = runnerTest { scope ->
        val rig = rig(scope)
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        assertTrue(goal.conversationId in rig.runner.goalOnlyConversations.value)
        assertTrue(goal.conversationId in rig.runner.pendingConversations.value.orEmpty())

        val ended = rig.runner.endGoalsForDeletion(setOf(goal.conversationId))
        assertTrue(ended)
        assertEquals(GoalStatus.STOPPED, rig.goal().status)
        assertTrue(rig.runner.pendingConversations.value.orEmpty().isEmpty())
        assertTrue(rig.ended.isEmpty())
        // The normal deletion can follow at once.
        assertTrue(rig.runner.deleteWhenIdle(goal.conversationId) {})
        // The gate was free while the round was awaited: another chat could still be handled.
        assertEquals(1, rig.log.rounds().size)
    }

    @Test
    fun deletionIsRefusedAndTheGoalUntouchedWhenAnotherKindOfTaskIsPending() = runnerTest { scope ->
        val rig = rig(scope, plan = { round, step, _ -> if (round == null && step == 0) listOf("web_post" to "{}") else listOf(WORK).takeIf { step == 0 }.orEmpty() })
        rig.work.gate = CompletableDeferred()
        val goal = rig.start()
        runCurrent()
        // The user's own message waits for its turn in the same chat.
        rig.runner.submit(TaskRequest(Origin.User, goal.conversationId, "hello"))
        runCurrent()
        assertFalse(goal.conversationId in rig.runner.goalOnlyConversations.value)

        assertFalse(rig.runner.endGoalsForDeletion(setOf(goal.conversationId)))
        assertEquals(GoalStatus.ACTIVE, rig.goal().status)
        assertEquals(1, rig.log.rounds().size)
        assertFalse(rig.runner.deleteWhenIdle(goal.conversationId) {})
    }

    @Test
    fun endingGoalsForAChatWithNoGoalOrNoPendingTaskDoesNothing() = runnerTest { scope ->
        val rig = rig(scope)
        assertTrue(rig.runner.endGoalsForDeletion(setOf("chat")))
        assertTrue(rig.runner.endGoalsForDeletion(emptySet()))
        val goal = rig.start()
        advanceUntilIdle()
        rig.goals.seed(rig.goal().copy(status = GoalStatus.PAUSED))
        assertTrue(rig.runner.endGoalsForDeletion(setOf(goal.conversationId)))
        assertEquals(GoalStatus.PAUSED, rig.goal().status)
    }
}
