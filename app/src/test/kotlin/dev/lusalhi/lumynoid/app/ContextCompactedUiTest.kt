package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the chat and the Action log make of a summary of the older conversation (AD-31). */
class ContextCompactedUiTest {
    private fun compacted(id: String, summary: String = "S") =
        TaskEvent.ContextCompacted(id, "t2", 5L, summary, listOf("t1"), null, null, 90_000, 12_000)

    private val events = listOf(
        TaskEvent.UserMessage("u1", "t1", 1L, Origin.User, "first"),
        TaskEvent.AssistantMessage("a1", "t1", 2L, "one"),
        TaskEvent.TaskFinished("end1", "t1", 3L),
        TaskEvent.UserMessage("u2", "t2", 4L, Origin.User, "second"),
        compacted("c1", "# Summary\n\n- item"),
        TaskEvent.AssistantMessage("a2", "t2", 6L, "two"),
        compacted("c2"),
    )

    @Test
    fun theChatShowsEveryMessageAndOneMarkerPerSummaryWhereItHappened() {
        val rows = chatRows(events)

        // Nothing the summary covers is hidden: the first task is all still there.
        assertTrue(rows.any { it is ChatRow.Event && (it.event as? TaskEvent.UserMessage)?.text == "first" })
        assertTrue(rows.any { it is ChatRow.Event && (it.event as? TaskEvent.AssistantMessage)?.text == "one" })
        assertEquals(listOf("c1", "c2"), rows.filterIsInstance<ChatRow.Summary>().map { it.event.id })
        val keys = rows.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        // The first marker stands between the running task's message and its answer.
        val kinds = rows.map { row -> (row as? ChatRow.Event)?.event?.id ?: (row as? ChatRow.Summary)?.event?.id }
        assertTrue(kinds.indexOf("u2") < kinds.indexOf("c1") && kinds.indexOf("c1") < kinds.indexOf("a2"))
        assertEquals("# Summary\n\n- item", (rows.filterIsInstance<ChatRow.Summary>().first()).event.summary)
    }

    @Test
    fun theActionLogShowsANoticeWithBothEstimatesPerSummary() {
        val notices = actionLogRows(events).filterIsInstance<ActionLogRow.Notice>().map { it.event }.filterIsInstance<TaskEvent.ContextCompacted>()

        assertEquals(listOf("c1", "c2"), notices.map { it.id })
        assertEquals(90_000 to 12_000, notices.first().estimateBefore to notices.first().estimateAfter)
    }
}
