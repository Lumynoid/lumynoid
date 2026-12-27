package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.GoalCause
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectGoals
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalViewsTest {
    private fun goal(status: GoalStatus, round: Int = 3, cause: GoalCause? = null, reason: String? = null) =
        ProjectGoal("g1", "p1", "Build the thing", "chat", status, round, cause = cause, reason = reason)

    @Test
    fun onlyAGoalThatCanGoOnKeepsItsBar() {
        val open = GoalStatus.entries.filter { goal(it).isOpen }
        assertEquals(listOf(GoalStatus.ACTIVE, GoalStatus.PAUSED, GoalStatus.BLOCKED), open)
    }

    @Test
    fun everyStatusAndEveryCauseHasItsOwnWords() {
        val names = GoalStatus.entries.map { goalStatusRes(it) }
        assertEquals(names.size, names.toSet().size)
        // The agent's own words say it when it reported; every other cause has app text.
        assertNull(goalCauseRes(null))
        assertNull(goalCauseRes(GoalCause.AGENT_REPORT))
        val causes = GoalCause.entries.filter { it != GoalCause.AGENT_REPORT }.map { goalCauseRes(it) }
        assertTrue(causes.all { it != null })
        assertEquals(causes.size, causes.toSet().size)
    }

    @Test
    fun aDraftNeedsTextAndAtMostTheLimitCountedInCodePoints() {
        assertFalse(goalDraftValid(""))
        assertFalse(goalDraftValid("  \n "))
        assertTrue(goalDraftValid(" Build it "))
        assertTrue(goalDraftValid("😀".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS)))
        assertFalse(goalDraftValid("x".repeat(ProjectGoals.MAX_TEXT_CODE_POINTS + 1)))
    }

    @Test
    fun aTimeIsShownInHoursAndMinutesAndNotBelowAMinute() {
        assertNull(hoursAndMinutes(59_999))
        assertEquals(0L to 1L, hoursAndMinutes(60_000))
        assertEquals(0L to 59L, hoursAndMinutes(3_599_999))
        assertEquals(2L to 5L, hoursAndMinutes(7_500_000))
    }

    @Test
    fun theContinueOfferIsHeldBackWhileTheGoalWorks() {
        val events = listOf(
            TaskEvent.UserMessage("u", "t1", 1L, Origin.Goal("g1", 1), "round"),
            TaskEvent.BudgetReached("b", "t1", 2L, 256),
            TaskEvent.AssistantMessage("a", "t1", 3L, "best answer"),
            TaskEvent.TaskFinished("f", "t1", 4L),
        )
        assertTrue(chatRows(events).any { it is ChatRow.Continue })
        assertTrue(chatRows(events, goalActive = true).none { it is ChatRow.Continue })
    }

    @Test
    fun theGoalToolsHaveCardTitlesIconsAndTheProposalShowsItsWholeTextOnTheFace() {
        for (key in listOf("goal_propose", "goal_update")) {
            assertTrue(key, key in TOOL_CARD_KEYS)
            assertNotEquals(key, R.string.tool_unknown, toolTitle(UiText(key)))
            assertNotEquals(key, TOOL_ICON_DEFAULT, toolIcon(key))
        }
        val proposal = UiText("goal_propose", mapOf("goal" to JsonPrimitive("x".repeat(1_900))))
        assertEquals(setOf("goal"), approvalSummaryKeys(proposal, null).filter { it in proposal.args }.toSet())
        assertNull(callFieldScrollHeight("goal", JsonPrimitive("x".repeat(1_900))))
        assertEquals(R.string.tool_field_goal, fieldLabel("goal"))
        // Invisible characters in the goal are written out, as on a command card.
        assertEquals("a\\u{200B}b", escapeInvisibleCharacters("a​b"))
    }

    @Test
    fun aGoalNotificationNamesWhatHappenedAndNeverTheStoppedState() {
        assertEquals(R.string.notification_goal_done, goalNotificationTitleRes(GoalStatus.DONE))
        assertEquals(R.string.notification_goal_blocked, goalNotificationTitleRes(GoalStatus.BLOCKED))
        assertEquals(R.string.notification_goal_limit, goalNotificationTitleRes(GoalStatus.LIMIT_REACHED))
        assertEquals(R.string.notification_goal_paused, goalNotificationTitleRes(GoalStatus.PAUSED))
        // The body is the agent's reason, else a preview of the goal.
        assertEquals("All tests pass.", goalNotificationBody(goal(GoalStatus.DONE, reason = "All tests pass.")))
        assertEquals("Build the thing", goalNotificationBody(goal(GoalStatus.PAUSED)))
        assertNotNull(goalNotificationBody(goal(GoalStatus.PAUSED).copy(text = "x".repeat(500))))
        assertTrue(goalNotificationBody(goal(GoalStatus.PAUSED).copy(text = "x".repeat(500)))!!.length <= 201)
    }

    @Test
    fun anApprovalInAGoalRoundIsNotifiedLikeAnApprovalOfTheUser() {
        val content = approvalNotificationContent(
            origin = Origin.Goal("g1", 2), scheduleTitle = null, toolTitleText = "Run a command",
            userTitle = "User", scheduledTitle = "Scheduled", scheduledNamedTitle = { "Named $it" },
        )
        assertEquals(ApprovalNotificationContent("User", "Run a command"), content)
    }
}
