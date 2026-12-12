package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueOfferTest {
    private var n = 0
    private fun id() = "e${n++}"
    private fun user(task: String, origin: Origin = Origin.User) = TaskEvent.UserMessage(id(), task, 1L, origin, "go")
    private fun reached(task: String) = TaskEvent.BudgetReached(id(), task, 2L, 256)
    private fun answer(task: String) = TaskEvent.AssistantMessage(id(), task, 3L, "best answer")
    private fun finished(task: String) = TaskEvent.TaskFinished(id(), task, 4L)
    private fun failed(task: String) = TaskEvent.TaskFailed(id(), task, 4L, FailureReason.BUDGET_EXHAUSTED)

    @Test
    fun theLastTaskThatStoppedAtItsLimitAndEndedGetsTheOffer() {
        assertEquals("t1", continueOffer(listOf(user("t1"), reached("t1"), answer("t1"), finished("t1"))))
        assertEquals("t1", continueOffer(listOf(user("t1"), reached("t1"), failed("t1"))))
        assertEquals("t2", continueOffer(listOf(user("t1"), reached("t1"), finished("t1"), user("t2"), reached("t2"), finished("t2"))))
    }

    @Test
    fun noOfferWhileTheTaskRunsOrAfterAnyLaterMessageOrWithoutALimit() {
        assertNull(continueOffer(listOf(user("t1"), reached("t1"))))
        assertNull(continueOffer(listOf(user("t1"), reached("t1"), finished("t1"), user("t2"), finished("t2"))))
        assertNull(continueOffer(listOf(user("t1"), answer("t1"), finished("t1"))))
        assertNull(continueOffer(emptyList()))
    }

    @Test
    fun theOfferIsTheLastRowAndTheLimitNoticeSitsWhereItHappened() {
        val events = listOf(user("t1"), reached("t1"), answer("t1"), finished("t1"))
        val rows = chatRows(events)

        assertTrue(rows[1] is ChatRow.LimitNotice)
        assertEquals(ChatRow.Continue("t1"), rows.last())
        assertEquals(1, rows.count { it is ChatRow.Continue })
        // Once Continue was pressed the new message ends the offer.
        val continued = events + user("t2", Origin.Continue("t1")) + answer("t2") + finished("t2")
        assertTrue(chatRows(continued).none { it is ChatRow.Continue })
        assertTrue(chatRows(continued).any { it is ChatRow.LimitNotice })
    }

    @Test
    fun theLimitNoticeIsAnActionLogNotice() {
        val event = reached("t1")
        assertEquals(listOf<ActionLogRow>(ActionLogRow.Notice(event, event.id)), actionLogRows(listOf(event)))
    }
}
