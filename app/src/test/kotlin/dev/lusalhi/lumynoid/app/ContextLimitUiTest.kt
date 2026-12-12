package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the chat, the Action log and the limit sheet make of the context limit (AD-30). */
class ContextLimitUiTest {
    private fun adjusted(id: String, userLimit: Int?, saved: Boolean = userLimit == null) =
        TaskEvent.ContextLimitAdjusted(id, "t1", 2L, "p", "model-x", 20_000, saved, userLimit)

    private val user = TaskEvent.UserMessage("u", "t1", 1L, Origin.User, "go")

    @Test
    fun theChatOnlyTellsAboutTheUsersOwnLimit() {
        val own = adjusted("own", userLimit = 500_000)
        val rows = chatRows(listOf(user, adjusted("learned", userLimit = null), own))

        assertEquals(ChatRow.UserLimitNote(own), rows.filterIsInstance<ChatRow.UserLimitNote>().single())
        assertEquals(1, rows.count { it is ChatRow.UserLimitNote })
    }

    @Test
    fun theActionLogShowsEveryAdjustment() {
        val first = adjusted("a", userLimit = null)
        val second = adjusted("b", userLimit = 500_000)

        assertEquals(
            listOf<ActionLogRow>(ActionLogRow.Notice(first, "a"), ActionLogRow.Notice(second, "b")),
            actionLogRows(listOf(user, first, second)),
        )
    }

    @Test
    fun theLimitFieldTakesAWholeNumberFrom1024Or_nothingForAutomatic() {
        fun edit(input: String) = ContextLimitEdit("p", "m", input)

        assertTrue(edit("").valid)
        assertNull(edit("").limit)
        assertTrue(edit("   ").valid)
        assertTrue(edit("1024").canSave)
        assertEquals(1_024, edit("1024").limit)
        assertTrue(edit(" 500000 ").valid)
        assertFalse(edit("1023").valid)
        assertFalse(edit("1023").canSave)
        assertFalse(edit("0").valid)
        assertFalse(edit("-5").valid)
        assertFalse(edit("12.5").valid)
        assertFalse(edit("12k").valid)
        assertFalse(edit("99999999999").valid)
        assertFalse(edit("2048").copy(saving = true).canSave)
    }
}
