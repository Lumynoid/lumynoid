package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.GoalCreated
import dev.lusalhi.lumynoid.core.GoalReport
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoals
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolEffect
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the rounds of a goal read in the chat: the goal once, then the work, then one card at the end (AD-35). */
class GoalRowsTest {
    private var n = 0
    private var at = 0L
    private fun id() = "e${n++}"

    /** The message of a round as 0.7.2 and later write it: the goal between two lines, app text around it. */
    private fun start(round: Int, text: String = "Build it", goal: String = "g", time: Long = at) =
        TaskEvent.UserMessage(id(), "t$round", time, Origin.Goal(goal, round), "[app] This is round $round.\n-----\n$text\n-----\nCarry on.")

    private fun call(task: String, name: String, callId: String = "c", args: Map<String, String> = emptyMap()) = TaskEvent.ToolCallRequested(
        id(), task, at, "", listOf(TaskEvent.RequestedToolCall(ToolCall(callId, name, "{}"), UiText(name, args.mapValues { JsonPrimitive(it.value) }))),
    )

    private fun result(task: String, effect: ToolEffect? = null, callId: String = "c", ok: Boolean = true) =
        TaskEvent.ToolResult(id(), task, at, callId, ToolOutcome("o", succeeded = ok, effect = effect))

    private fun answer(task: String, text: String = "answer of $task") = TaskEvent.AssistantMessage(id(), task, at, text)
    private fun usage(task: String, input: Int?, output: Int?) = TaskEvent.LlmUsage(id(), task, at, 1, inputTokens = input, outputTokens = output)
    private fun finished(task: String, time: Long = at) = TaskEvent.TaskFinished(id(), task, time)
    private fun report(task: String, status: GoalStatus, reason: String = "why", ok: Boolean = true) =
        listOf(call(task, "goal_update"), result(task, GoalReport(status, reason).takeIf { ok }, ok = ok))

    private fun round(round: Int, text: String = "Build it") = listOf(start(round, text), answer("t$round"), finished("t$round"))
    private fun List<ChatRow>.goals() = filterIsInstance<ChatRow.Goal>().map { it.text }
    private fun List<ChatRow>.ends() = filterIsInstance<ChatRow.GoalEnd>()

    @Test
    fun theGoalShowsOnceAndTheRoundsAfterItLeaveOnlyTheirWork() {
        val events = round(1) + listOf(start(2), usage("t2", 100, 20), call("t2", "shell"), result("t2"), answer("t2"), finished("t2"))
        val rows = chatRows(events, goalActive = true)
        assertEquals(
            listOf(ChatRow.Goal::class, ChatRow.Event::class, ChatRow.Activity::class, ChatRow.Event::class),
            rows.map { it::class },
        )
        assertEquals(listOf("Build it"), rows.goals())
        // Neither a round note nor a token line of a round.
        assertTrue(rows.none { it is ChatRow.Usage || (it is ChatRow.Event && it.event is TaskEvent.UserMessage) })
        assertTrue((rows[2] as ChatRow.Activity).inGoalRound)
    }

    @Test
    fun aChangedTextShowsAgainWhereItTookEffect() {
        val rows = chatRows(round(1) + round(2) + round(3, "Build it smaller") + round(4, "Build it smaller"))
        assertEquals(listOf("Build it", "Build it smaller"), rows.goals())
        assertEquals("answer of t2", ((rows[rows.indexOfLast { it is ChatRow.Goal } - 1] as ChatRow.Event).event as TaskEvent.AssistantMessage).text)
    }

    @Test
    fun aGoalTheAgentProposedIsNotRepeatedAsWordsOfTheUser() {
        val proposal = listOf(
            TaskEvent.UserMessage("u", "t0", 0L, Origin.User, "please"),
            call("t0", "goal_propose", args = mapOf("goal" to "Build it")), result("t0", GoalCreated("g")), finished("t0"),
        )
        assertEquals(emptyList<String>(), chatRows(proposal + round(1)).goals())
        // The user's own change of it does show.
        assertEquals(listOf("Smaller"), chatRows(proposal + round(1) + round(2, "Smaller")).goals())
    }

    @Test
    fun theReportBecomesOneCardAfterTheLastAnswerWithTheTimeAndTokensOfAllRounds() {
        val events = listOf(start(1, time = 0), usage("t1", 1_000, 200), finished("t1", 60_000)) +
            // The user's own message between two rounds is no work of the goal.
            listOf(
                TaskEvent.UserMessage("u", "mine", 60_000, Origin.User, "hi"), usage("mine", 7, 7), finished("mine", 90_000),
                start(2, time = 90_000), usage("t2", 2_000, 300),
            ) + report("t2", GoalStatus.DONE, "All tests pass.") + listOf(answer("t2"), usage("t2", null, 5), finished("t2", 210_000))
        val rows = chatRows(events)
        assertEquals(ChatRow.GoalEnd("g", "t2", GoalStatus.DONE, "All tests pass.", 180_000, 3_505), rows.last())
        assertTrue(rows.none { it is ChatRow.Activity })
        assertEquals("usage-mine", rows.filterIsInstance<ChatRow.Usage>().single().key)
    }

    @Test
    fun onlyAReportThatCountedShowsACard() {
        fun ends(vararg events: List<TaskEvent>) = chatRows(events.toList().flatten()).ends().map { it.status }
        val done = report("t1", GoalStatus.DONE)
        assertEquals(listOf(GoalStatus.DONE), ends(listOf(start(1)), done, listOf(finished("t1"))))
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), report("t1", GoalStatus.DONE, ok = false), listOf(finished("t1"))))
        // Still running, stopped, failed or declined: the goal is paused or not over yet.
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), done))
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), done, listOf(TaskEvent.TaskCancelled(id(), "t1", at))))
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), done, listOf(TaskEvent.TaskFailed(id(), "t1", at, FailureReason.NETWORK))))
        val declined = TaskEvent.ApprovalResolved(id(), "t1", at, "ap", "x", ApprovalResolution.DENIED)
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), listOf(declined), done, listOf(finished("t1"))))
        // The goal went on: one that was blocked and resumed keeps its card, a report on a text that was changed meanwhile has none.
        val blocked = report("t1", GoalStatus.BLOCKED)
        assertEquals(listOf(GoalStatus.BLOCKED), ends(listOf(start(1)), blocked, listOf(finished("t1")), round(2)))
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), blocked, listOf(finished("t1")), round(2, "More")))
        assertEquals(emptyList<GoalStatus>(), ends(listOf(start(1)), done, listOf(finished("t1")), round(2, "More")))
    }

    @Test
    fun aGoalOutOfRoundsGetsItsCardWithoutWordsOfTheAgent() {
        val last = ProjectGoals.MAX_ROUNDS
        val end = chatRows(round(last)).ends().single()
        assertEquals(GoalStatus.LIMIT_REACHED, end.status)
        assertNull(end.reason)
        assertNull(end.tokens)
        assertTrue(chatRows(round(last - 1)).ends().isEmpty())
    }

    @Test
    fun twoGoalsOfOneChatKeepTheirOwnTimeAndCard() {
        fun goal(goal: String, round: Int, from: Long, to: Long) = listOf(
            start(round, goal, goal, from).copy(taskId = "$goal$round"),
        ) + report("$goal$round", GoalStatus.DONE, goal) + finished("$goal$round", to)
        val ends = chatRows(goal("a", 1, 0, 60_000) + goal("b", 1, 100_000, 400_000)).ends()
        assertEquals(listOf("a" to 60_000L, "b" to 300_000L), ends.map { it.goalId to it.workedMillis })
    }

    @Test
    fun theClockCountsTheRunningRoundAndNotTheTimeTheAppWasClosed() {
        val running = listOf(start(1, time = 0), finished("t1", 60_000), start(2, time = 60_000))
        assertEquals(100_000, GoalClock.of("g", running).workedMillis(100_000))
        assertEquals(0, GoalClock.of("other", running).workedMillis(100_000))
        // The app died in round 2 after a minute and came back a day later.
        val day = 86_400_000L
        val closed = running + answer("t2").copy(at = 120_000) + TaskEvent.TaskFailed(id(), "t2", day, FailureReason.INTERRUPTED)
        assertEquals(120_000, GoalClock.of("g", closed).workedMillis(2 * day))
    }
}
