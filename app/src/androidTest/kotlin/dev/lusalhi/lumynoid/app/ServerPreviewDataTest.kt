package dev.lusalhi.lumynoid.app

import android.app.ActivityManager
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Runs in the main process and starts a real `:serverpreview` process that holds a WebView, so it takes WebView's data lock.
 * The real preview screen creates its WebView only once a server answers, so a debug-only host stands in for it.
 */
class ServerPreviewDataTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val processName = context.packageName + ":serverpreview"

    @Before
    fun cleanStart() {
        assertTrue(runBlocking { ServerPreviewData(context).wipe() })
    }

    @After
    fun cleanEnd() {
        runBlocking { ServerPreviewData(context).wipe() }
    }

    @Test
    fun lockNeverFreeingLeavesBothFoldersAndReturnsFalse() {
        openPreview()
        val (data, cache) = serverPreviewFolders(context)
        assertFalse(runBlocking { ServerPreviewData(context, stop = {}, lockWaitMillis = 400).wipe() })
        assertTrue(data.exists())
        assertTrue(cache.exists())
        assertTrue(previewProcessRuns())
    }

    @Test
    fun stoppingThePreviewWipesBothFoldersAndTheProcessIsGone() {
        openPreview()
        val (data, cache) = serverPreviewFolders(context)
        val before = previewPids()
        assertTrue(before.isNotEmpty())
        assertTrue(runBlocking { ServerPreviewData(context).wipe() })
        assertFalse(data.exists())
        assertFalse(cache.exists())
        // ActivityManager may start a new process for the visible test host at once; the one that held the lock must be gone.
        eventually("the preview process did not end") { previewPids().none { it in before } }
    }

    @Test
    fun noFoldersWipesWithoutError() {
        val (data, cache) = serverPreviewFolders(context)
        assertFalse(data.exists())
        assertFalse(cache.exists())
        assertTrue(runBlocking { ServerPreviewData(context, stop = {}).wipe() })
    }

    @Test
    fun afterDeleteForgetsTheLastServerSoTheNextOpenWipes() {
        runBlocking {
            val data = ServerPreviewData(context, stop = {})
            val folder = serverPreviewFolders(context).first
            data.prepareOpen("process-a")
            folder.mkdirs()
            assertFalse(data.prepareOpen("process-a"))
            assertTrue("the same server's data was wiped", folder.exists())
            data.afterDelete()
            assertFalse("afterDelete did not wipe", folder.exists())
            folder.mkdirs()
            assertFalse(data.prepareOpen("process-a"))
            assertFalse("the next open did not wipe", folder.exists())
        }
    }

    private fun openPreview() {
        context.startActivity(Intent(context, ServerPreviewLockTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val (data, _) = serverPreviewFolders(context)
        eventually("the preview process did not take its data lock") {
            previewProcessRuns() && lockHeldElsewhere(File(data, "webview_data.lock"))
        }
    }

    private fun previewPids(): Set<Int> =
        context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .filter { it.processName == processName }.mapTo(HashSet()) { it.pid }

    private fun previewProcessRuns(): Boolean = previewPids().isNotEmpty()

    // True when another process holds the lock; takes and frees it otherwise.
    private fun lockHeldElsewhere(lock: File): Boolean {
        if (!lock.exists()) return false
        return RandomAccessFile(lock, "rw").use { file ->
            val taken = file.channel.tryLock()
            taken?.release()
            taken == null
        }
    }

    private fun eventually(message: String, check: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!check()) {
            check(System.nanoTime() < end) { message }
            Thread.sleep(100)
        }
    }
}
