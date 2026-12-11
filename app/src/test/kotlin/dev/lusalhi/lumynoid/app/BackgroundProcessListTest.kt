package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.ProcessStatus
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.WorkspaceScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundProcessListTest {
    private fun process(status: ProcessStatus, id: String = "p") =
        BackgroundProcess(id, "chat", WorkspaceScope.ChatScratch("chat"), "npm run dev", "/workspace", null, 1L, status)

    @Test
    fun aChatListsOnlyItsOwnProcessesInStartOrder() {
        val a1 = process(ProcessStatus.Running, "a1")
        val b = process(ProcessStatus.Running, "b").copy(conversationId = "other")
        val a2 = process(ProcessStatus.Exited(1), "a2")
        assertEquals(listOf(a1, a2), processesOf(listOf(a1, b, a2), "chat"))
        assertEquals(listOf(b), processesOf(listOf(a1, b, a2), "other"))
        assertEquals(emptyList<BackgroundProcess>(), processesOf(listOf(a1, b, a2), null))
    }

    @Test
    fun noProcessesMeansNoStrip() {
        assertNull(processStrip(emptyList()))
    }

    @Test
    fun theStripCountsRunningProcessesAndOtherwiseTheEndedOnes() {
        val running = process(ProcessStatus.Running, "a")
        val exited = process(ProcessStatus.Exited(1), "b")
        val stopped = process(ProcessStatus.Stopped(StopReason.USER), "c")
        assertEquals(ProcessStrip.Running(1), processStrip(listOf(running, exited, stopped)))
        assertEquals(ProcessStrip.Running(2), processStrip(listOf(running, running, exited)))
        assertEquals(ProcessStrip.Ended(2), processStrip(listOf(exited, stopped)))
        assertEquals(ProcessStrip.Ended(1), processStrip(listOf(exited)))
    }

    @Test
    fun eachStatusHasItsOwnWordingAndOnlyExitNamesACode() {
        val labels = listOf(
            processStatusLabel(ProcessStatus.Running),
            processStatusLabel(ProcessStatus.Exited(3)),
        ) + StopReason.entries.map { processStatusLabel(ProcessStatus.Stopped(it)) }
        assertEquals(labels.size, labels.map { it.res }.toSet().size)
        assertEquals(3, processStatusLabel(ProcessStatus.Exited(3)).code)
        assertNull(processStatusLabel(ProcessStatus.Running).code)
        assertNull(processStatusLabel(ProcessStatus.Stopped(StopReason.USER)).code)
    }

    @Test
    fun stopIsOfferedOnlyWhileRunning() {
        assertTrue(canStopProcess(process(ProcessStatus.Running)))
        assertFalse(canStopProcess(process(ProcessStatus.Exited(0))))
        assertFalse(canStopProcess(process(ProcessStatus.Stopped(StopReason.AGENT))))
    }
}
