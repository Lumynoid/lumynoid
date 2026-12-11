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

class ServerPreviewTest {
    @Test
    fun loopbackPagesOpen() {
        assertTrue(isLoopbackNavigation("http://localhost:5173/"))
        assertTrue(isLoopbackNavigation("http://127.0.0.1:5173/"))
        assertTrue(isLoopbackNavigation("https://localhost/"))
        assertTrue(isLoopbackNavigation("HTTP://LOCALHOST:5173/"))
        assertTrue(isLoopbackNavigation("http://localhost:5173/app/page?x=1#top"))
    }

    @Test
    fun outsidePagesAreRefused() {
        assertFalse(isLoopbackNavigation("https://example.com/"))
        assertFalse(isLoopbackNavigation("http://192.168.1.5:5173/"))
        assertFalse(isLoopbackNavigation("http://[::1]:5173/"))
    }

    @Test
    fun otherSchemesAreRefused() {
        assertFalse(isLoopbackNavigation("file:///sdcard/index.html"))
        assertFalse(isLoopbackNavigation("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(isLoopbackNavigation("javascript:alert(1)"))
        assertFalse(isLoopbackNavigation("content://dev.lusalhi.lumynoid.files/x"))
        assertFalse(isLoopbackNavigation("data:text/html,hi"))
        assertFalse(isLoopbackNavigation("about:blank"))
        assertFalse(isLoopbackNavigation("localhost:5173"))
    }

    @Test
    fun lookalikeHostsAreRefused() {
        assertFalse(isLoopbackNavigation("http://localhost.evil.com/"))
        assertFalse(isLoopbackNavigation("http://127.0.0.1.evil.com/"))
        assertFalse(isLoopbackNavigation("http://localhost@evil.com/"))
        assertFalse(isLoopbackNavigation("http://user:pw@localhost:5173/"))
        assertFalse(isLoopbackNavigation("http://localhost.:5173/"))
        assertFalse(isLoopbackNavigation("http://evil.com\\@localhost/"))
        assertFalse(isLoopbackNavigation("http://localhost%2eevil.com/"))
    }

    @Test
    fun anUnparsableUrlIsRefused() {
        assertFalse(isLoopbackNavigation(""))
        assertFalse(isLoopbackNavigation("http://"))
        assertFalse(isLoopbackNavigation("http://local host/"))
        assertFalse(isLoopbackNavigation("http://localhost:port/"))
    }

    private fun process(id: String, status: ProcessStatus) =
        BackgroundProcess(id, "chat", WorkspaceScope.ChatScratch("chat"), "npm run dev", "/workspace", 5173, 1L, status)

    @Test
    fun runningIdsAreOnlyTheRunningOnes() {
        val all = listOf(
            process("a", ProcessStatus.Running),
            process("b", ProcessStatus.Exited(0)),
            process("c", ProcessStatus.Stopped(StopReason.USER)),
        )
        assertEquals(setOf("a"), runningProcessIds(all))
    }

    @Test
    fun aProcessThatLeftRunningIsReported() {
        val now = listOf(
            process("exited", ProcessStatus.Exited(1)),
            process("stopped", ProcessStatus.Stopped(StopReason.AGENT)),
            process("killed", ProcessStatus.Stopped(StopReason.KILLED_BY_SYSTEM)),
        )
        assertEquals(setOf("exited", "stopped", "killed"), endedProcessIds(setOf("exited", "stopped", "killed"), now))
    }

    @Test
    fun aProcessThatVanishedIsReported() {
        assertEquals(setOf("gone"), endedProcessIds(setOf("gone", "kept"), listOf(process("kept", ProcessStatus.Running))))
    }

    @Test
    fun aStillRunningOrAlreadyEndedProcessIsNotReported() {
        val now = listOf(process("up", ProcessStatus.Running), process("old", ProcessStatus.Exited(0)))
        assertEquals(emptySet<String>(), endedProcessIds(setOf("up"), now))
        assertEquals(emptySet<String>(), endedProcessIds(emptySet(), now))
    }

    @Test
    fun eachWebViewProcessHasItsOwnDataFolder() {
        assertEquals("preview", webViewDataSuffixFor("dev.x:preview", "dev.x"))
        assertEquals("serverpreview", webViewDataSuffixFor("dev.x:serverpreview", "dev.x"))
        assertNull(webViewDataSuffixFor("dev.x", "dev.x"))
        assertNull(webViewDataSuffixFor(null, "dev.x"))
    }
}

class ServerPreviewDataDecisionTest {
    @Test
    fun theSameServerKeepsItsData() {
        assertFalse(previewNeedsWipe("process-a", "process-a"))
    }

    @Test
    fun anotherServerOrNoneBeforeWipes() {
        assertTrue(previewNeedsWipe("process-a", "process-b"))
        assertTrue(previewNeedsWipe(null, "process-a"))
    }
}
