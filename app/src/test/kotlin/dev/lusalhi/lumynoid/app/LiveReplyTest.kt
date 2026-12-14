package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.LiveAnswer
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveReplyTest {
    private fun answer(text: String) = LiveAnswer("t1", "c1", text)

    private suspend fun TestScope.seen(live: Flow<LiveAnswer?>): List<Pair<Long, LiveReply?>> = buildList {
        live.keepingEnded().collect { add(currentTime to it) }
    }

    @Test
    fun `an ended reply stays for a moment and then goes`() = runTest {
        val reply = answer("Let me check")
        val live = flow {
            emit(null)
            emit(reply)
            delay(100)
            emit(null)
            delay(5_000)
        }
        assertEquals(
            listOf(0L to null, 0L to LiveReply(reply, ended = false), 100L to LiveReply(reply, ended = true), 600L to null),
            seen(live),
        )
    }

    @Test
    fun `the next reply takes the place of an ended one at once`() = runTest {
        val live = flow {
            emit(answer("First"))
            emit(null)
            delay(50)
            emit(answer("Second"))
        }
        assertEquals(
            listOf(
                0L to LiveReply(answer("First"), ended = false),
                0L to LiveReply(answer("First"), ended = true),
                50L to LiveReply(answer("Second"), ended = false),
            ),
            seen(live),
        )
    }

    @Test
    fun `the saved answer and the end of the task take the place of the live copy`() {
        val live = LiveReply(answer("Done"), ended = false)
        assertFalse(live.isIn(listOf(TaskEvent.AssistantMessage("e1", "t0", 1, "Done"), TaskEvent.TaskFinished("e2", "t0", 2))))
        assertTrue(live.isIn(listOf(TaskEvent.AssistantMessage("e1", "t1", 1, "Done"))))
        assertTrue(live.isIn(listOf(TaskEvent.TaskCancelled("e1", "t1", 1))))
    }

    @Test
    fun `the text before a tool call is compared only once it is whole`() {
        val saved = listOf(TaskEvent.ToolCallRequested("e1", "t1", 1, "Let me check", emptyList()))
        assertFalse(LiveReply(answer("Let me check"), ended = false).isIn(saved))
        assertTrue(LiveReply(answer("Let me check"), ended = true).isIn(saved))
        assertFalse(LiveReply(answer("Now the second file"), ended = true).isIn(saved))
    }
}
