package dev.lusalhi.lumynoid.app

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.cancellation.CancellationException

/** True when opening the preview of [processId] must first remove the web data of the server that was previewed before. */
internal fun previewNeedsWipe(lastId: String?, processId: String): Boolean = lastId != processId

/**
 * The web data of the local server preview, kept and removed by the main process only. Every preview shares one WebView data
 * folder and the origin `http://localhost:<port>`, so the data of an earlier server must not reach another one's page. An
 * in-process clear is not enough: a service worker survives it. While no process uses the folders, deleting them is.
 *
 * The WebView of `:serverpreview` holds `webview_data.lock` while that process runs. This class stops the process, waits to
 * take the same lock, and deletes only while it holds it. It never opens that file inside `:serverpreview`: Java file locks are
 * per process, and closing any channel on the file there would drop the lock Chromium itself holds.
 */
internal class ServerPreviewData(
    context: Context,
    private val stop: (Context) -> Unit = ::stopServerPreviewProcess,
    private val lockWaitMillis: Long = LOCK_WAIT_MILLIS,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Gets ready to open the preview of [processId]: when another server was previewed last, wipes and records the new one.
     * Returns true when the page must clear its web data itself, because the wipe could not run; the open then goes on
     * with that in-process clear. Reopening the same server changes nothing.
     */
    suspend fun prepareOpen(processId: String): Boolean = withContext(io) {
        mutex.withLock {
            if (!previewNeedsWipe(prefs.getString(LAST_PROCESS_ID, null), processId)) return@withLock false
            val wiped = wipeLocked()
            prefs.edit(commit = true) { putString(LAST_PROCESS_ID, processId) }
            !wiped
        }
    }

    /** After a chat or project is deleted: wipes and forgets the last id. A failed wipe is not an error; the next open wipes again. */
    suspend fun afterDelete(): Boolean = withContext(io) {
        mutex.withLock {
            val wiped = wipeLocked()
            prefs.edit(commit = true) { remove(LAST_PROCESS_ID) }
            wiped
        }
    }

    /** Stops `:serverpreview`, then removes its two WebView folders once its data lock is ours. Returns whether it wiped. */
    suspend fun wipe(): Boolean = withContext(io) { mutex.withLock { wipeLocked() } }

    // Never throws but a cancellation: a failed wipe is a false, and the callers go on.
    private suspend fun wipeLocked(): Boolean = try {
        stopAndDelete()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun stopAndDelete(): Boolean {
        val folders = serverPreviewFolders(context)
        stop(context)
        val data = folders.first
        if (!data.exists()) return deleteTree(folders.second)
        val deadline = System.nanoTime() + lockWaitMillis * 1_000_000
        while (true) {
            when (deleteWhileLocked(folders)) {
                true -> return true
                false -> if (System.nanoTime() >= deadline) return false
            }
            delay(POLL_MILLIS)
        }
    }

    // True when it held the lock and deleted both folders; false when the lock was busy or the delete did not finish.
    private fun deleteWhileLocked(folders: Pair<File, File>): Boolean {
        return try {
            RandomAccessFile(File(folders.first, LOCK_FILE), "rw").use { file ->
                val lock = file.channel.tryLock() ?: return false
                try {
                    // The cache first and the data folder, which holds the lock file, last: a new WebView cannot lock a fresh
                    // file while the cache is still going. Deleting the held lock file is fine on Linux.
                    val cache = deleteTree(folders.second)
                    val data = deleteTree(folders.first)
                    data && cache
                } finally {
                    try {
                        lock.release()
                    } catch (_: IOException) {
                        // The channel closes right after, which frees it anyway.
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            false
        } catch (_: OverlappingFileLockException) {
            false
        }
    }

    companion object {
        private const val PREFS = "server_preview_last"
        private const val LAST_PROCESS_ID = "last_process_id"
        private const val LOCK_FILE = "webview_data.lock"
        private const val LOCK_WAIT_MILLIS = 2_000L
        private const val POLL_MILLIS = 50L

        // One wipe at a time, across every instance: an open and a delete must not stop and delete under each other.
        private val mutex = Mutex()
    }
}

/** Deletes [folder] and everything below it, without following links: a link is removed as a link. A missing tree is success; an I/O failure is false. */
private fun deleteTree(folder: File): Boolean {
    val root = folder.toPath()
    if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return true
    return try {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        true
    } catch (_: IOException) {
        false
    }
}

/** The WebView data folder and the WebView cache folder of `:serverpreview`, as WebView names them for its data suffix. */
internal fun serverPreviewFolders(context: Context): Pair<File, File> {
    val suffix = checkNotNull(webViewDataSuffixFor(serverPreviewProcessName(context), context.packageName))
    return File(context.dataDir, "app_webview_${suffix.lowercase()}") to File(context.cacheDir, "webview_${suffix.lowercase()}")
}

private fun serverPreviewProcessName(context: Context) = context.packageName + ":serverpreview"

/** Kills the `:serverpreview` process, if one runs. Same uid, so the main process may. */
internal fun stopServerPreviewProcess(context: Context) {
    val name = serverPreviewProcessName(context)
    val manager = context.getSystemService(ActivityManager::class.java) ?: return
    manager.runningAppProcesses?.filter { it.processName == name }?.forEach { Process.killProcess(it.pid) }
}
