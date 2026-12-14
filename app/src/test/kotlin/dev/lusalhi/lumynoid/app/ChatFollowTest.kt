package dev.lusalhi.lumynoid.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatFollowTest {
    private val listEnd = 1000

    @Test
    fun `a short newest row is followed to its end`() {
        assertEquals(60, followDistance(ChatFollow.NEWEST, rowStart = 800, rowSize = 260, listEnd = listEnd))
    }

    @Test
    fun `a newest row taller than the screen stops at its start`() {
        assertEquals(300, followDistance(ChatFollow.NEWEST, rowStart = 300, rowSize = 5000, listEnd = listEnd))
        assertEquals(0, followDistance(ChatFollow.NEWEST, rowStart = 0, rowSize = 5000, listEnd = listEnd))
    }

    @Test
    fun `the end of a tall row is followed only after the user went there`() {
        assertEquals(4300, followDistance(ChatFollow.END, rowStart = 300, rowSize = 5000, listEnd = listEnd))
    }

    @Test
    fun `the list never moves back and never moves against the user`() {
        assertEquals(0, followDistance(ChatFollow.NEWEST, rowStart = -700, rowSize = 5000, listEnd = listEnd))
        assertEquals(0, followDistance(ChatFollow.END, rowStart = 200, rowSize = 300, listEnd = listEnd))
        assertEquals(0, followDistance(ChatFollow.OFF, rowStart = 800, rowSize = 5000, listEnd = listEnd))
    }
}
