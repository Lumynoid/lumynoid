package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.UiText
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreensDesignTest {
    private val zone = ZoneId.of("UTC")
    private val now = at(2026, 12, 7, 15, 0)

    private fun at(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun chat(id: String, activity: Long, projectId: String? = null) =
        Conversation(id, "Chat $id", createdAt = 0, lastActivityAt = activity, projectId = projectId)

    private fun pending(conversationId: String, deadline: Long): PendingApproval {
        val description = UiText("shell_run")
        val call = TaskEvent.RequestedToolCall(ToolCall("call-$conversationId", "tool", "{}"), description)
        val approval = ToolApproval("approval-$conversationId", call, RiskAssessment.DESTRUCTIVE, 10_000L)
        return PendingApproval(conversationId, TaskEvent.ApprovalRequested("event-$conversationId", "task", 1L, approval), deadline)
    }

    @Test fun waitingIdsIncludeOnlyApprovalsThatCanStillBeDecided() {
        val ids = waitingConversationIds(listOf(pending("open", 500), pending("expired", 100)), elapsedNow = 200)
        assertEquals(setOf("open"), ids)
    }

    @Test fun groupsPutWaitingChatsFirstThenTodayThenEarlierNewestFirst() {
        val waiting = chat("waiting", at(2026, 12, 1))
        val morning = chat("morning", at(2026, 12, 7, 8))
        val noon = chat("noon", at(2026, 12, 7, 12))
        val old = chat("old", at(2026, 12, 6, 23))
        val groups = groupConversations(listOf(old, morning, waiting, noon), setOf("waiting"), now, zone)
        assertEquals(listOf("waiting"), groups.needsYou.map { it.id })
        assertEquals(listOf("noon", "morning"), groups.today.map { it.id })
        assertEquals(listOf("old"), groups.earlier.map { it.id })
    }

    @Test fun projectChatsStayOutOfThePlainGroupsButWaitingOnesStillSurface() {
        val inProject = chat("inProject", at(2026, 12, 7, 9), projectId = "p")
        val waitingInProject = chat("waitingInProject", at(2026, 12, 7, 10), projectId = "p")
        val groups = groupConversations(listOf(inProject, waitingInProject), setOf("waitingInProject"), now, zone)
        assertEquals(listOf("waitingInProject"), groups.needsYou.map { it.id })
        assertTrue(groups.today.isEmpty() && groups.earlier.isEmpty())
    }

    @Test fun timeLabelFollowsTheClockThenYesterdayThenWeekdayThenDate() {
        assertEquals(TimeLabel.Clock(LocalTime.of(9, 30)), timeLabel(at(2026, 12, 7, 9, 30), now, zone))
        assertEquals(TimeLabel.Yesterday, timeLabel(at(2026, 12, 6, 23, 59), now, zone))
        assertEquals(TimeLabel.Weekday(DayOfWeek.FRIDAY), timeLabel(at(2026, 12, 4), now, zone))
        assertEquals(TimeLabel.Date(LocalDate.of(2026, 11, 30)), timeLabel(at(2026, 11, 30), now, zone))
        // A clock that moved backwards never produces a negative age.
        assertEquals(TimeLabel.Clock(LocalTime.of(18, 0)), timeLabel(at(2026, 12, 7, 18), now, zone))
    }

    @Test fun projectsCountTheirChatsFromProjectIdAndSortByNewestActivity() {
        val quiet = Project("quiet", "Quiet", "w1", "")
        val busy = Project("busy", "Busy", "w2", "")
        val empty = Project("empty", "Empty", "w3", "")
        val summaries = summarizeProjects(
            listOf(quiet, empty, busy),
            listOf(
                chat("a", at(2026, 12, 1), "quiet"),
                chat("b", at(2026, 12, 6), "busy"),
                chat("c", at(2026, 12, 7), "busy"),
                chat("plain", at(2026, 12, 7)),
            ),
        )
        assertEquals(listOf("busy", "quiet", "empty"), summaries.map { it.project.id })
        assertEquals(listOf(2, 1, 0), summaries.map { it.chatCount })
        assertEquals(at(2026, 12, 7), summaries.first().lastActivityAt)
        assertNull(summaries.last().lastActivityAt)
    }

    @Test fun conversationDeleteIsBlockedWhileRunningScheduledOrUnknown() {
        assertTrue(canDeleteConversation("c", emptySet(), emptySet()))
        assertFalse(canDeleteConversation("c", null, emptySet()))
        assertFalse(canDeleteConversation("c", setOf("c"), emptySet()))
        assertFalse(canDeleteConversation("c", emptySet(), setOf("c")))
        assertTrue(canDeleteConversation("c", setOf("other"), setOf("other")))
    }

    @Test fun projectDeleteIsBlockedByMemberWorkOrAnUnfinishedDelete() {
        val chats = listOf(chat("a", 1, "p1"), chat("b", 2, "p2"), chat("plain", 3))
        assertNull(pendingProjectIds(chats, null))
        val pendingProjects = pendingProjectIds(chats, setOf("a", "plain"))
        assertEquals(setOf("p1"), pendingProjects)
        assertFalse(canDeleteProject("p1", pendingProjects, emptySet()))
        assertTrue(canDeleteProject("p2", pendingProjects, emptySet()))
        assertFalse(canDeleteProject("p2", pendingProjects, setOf("p2")))
        assertFalse(canDeleteProject("p2", null, emptySet()))
    }
}
