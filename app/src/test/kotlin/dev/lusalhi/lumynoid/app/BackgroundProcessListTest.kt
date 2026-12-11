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

    private fun serverProcess(status: ProcessStatus, port: Int? = 5173, chat: String = "chat", id: String = "p") =
        process(status, id).copy(conversationId = chat, port = port)

    @Test
    fun theOpenChatsRunningProcessWithAPortCanBePreviewed() {
        val all = listOf(serverProcess(ProcessStatus.Running))
        assertEquals(5173, serverPreviewPort(all, "chat", "p"))
        assertEquals(5173, runningServerPort(all, "p"))
    }

    @Test
    fun aProcessWithoutAPortHasNoPreview() {
        val all = listOf(serverProcess(ProcessStatus.Running, port = null))
        assertNull(serverPreviewPort(all, "chat", "p"))
        assertNull(runningServerPort(all, "p"))
    }

    @Test
    fun anEndedProcessHasNoPreview() {
        val exited = listOf(serverProcess(ProcessStatus.Exited(0)))
        val stopped = listOf(serverProcess(ProcessStatus.Stopped(StopReason.USER)))
        assertNull(serverPreviewPort(exited, "chat", "p"))
        assertNull(runningServerPort(exited, "p"))
        assertNull(serverPreviewPort(stopped, "chat", "p"))
        assertNull(runningServerPort(stopped, "p"))
    }

    @Test
    fun anotherChatsProcessIsRefusedAndNoOpenChatMeansNoPreview() {
        val all = listOf(serverProcess(ProcessStatus.Running, chat = "other"))
        assertNull(serverPreviewPort(all, "chat", "p"))
        assertNull(serverPreviewPort(all, null, "p"))
        // The main process's own answer does not look at chats: the activity only ever gets an id the launch check passed.
        assertEquals(5173, runningServerPort(all, "p"))
    }

    @Test
    fun anUnknownProcessHasNoPreview() {
        val all = listOf(serverProcess(ProcessStatus.Running))
        assertNull(serverPreviewPort(all, "chat", "missing"))
        assertNull(runningServerPort(all, "missing"))
    }

    @Test
    fun anOutOfRangePortHasNoPreview() {
        assertNull(runningServerPort(listOf(serverProcess(ProcessStatus.Running, port = 0)), "p"))
        assertNull(runningServerPort(listOf(serverProcess(ProcessStatus.Running, port = 70000)), "p"))
    }
}
