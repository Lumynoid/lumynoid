package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.AttachmentLimits
import dev.lusalhi.lumynoid.core.StagedAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Picked files wait in the cache with the limits of AD-33 counted while copying. */
class AttachmentStagingTest {
    @get:Rule val folder = TemporaryFolder()

    private val cache get() = folder.root
    private fun staging(run: String = "run-1") = AttachmentStaging(cache, run)
    private fun stagedFiles(run: String = "run-1") = File(cache, "attachments/$run").listFiles().orEmpty().toList()

    /** A stream of [size] bytes that never says how long it is, like a provider with a missing or false size. */
    private fun stream(size: Long) = object : InputStream() {
        private var left = size
        override fun read(): Int = if (left-- > 0) 7 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = minOf(len.toLong(), left).toInt()
            b.fill(7, off, off + n)
            left -= n
            return n
        }
    }

    @Test
    fun aFileIsKeptUnderAnOpaqueNameWithItsRealSizeAndATypeFromItsName() {
        val staged = staging().copy(ByteArrayInputStream("a,b\n".toByteArray()), "../../etc/data.csv", "application/vnd.ms-excel")

        assertEquals(StagedAttachment("../../etc/data.csv", "text/csv", 4, staged.location), staged)
        // The picker's name never becomes part of the path.
        assertEquals(File(cache, "attachments/run-1"), File(staged.location).parentFile)
        assertFalse("data" in File(staged.location).name)
        assertEquals("a,b\n", File(staged.location).readText())
    }

    @Test
    fun aTypeThatTheNameDoesNotGiveComesFromTheProviderOnlyWhenItIsPlain() {
        assertEquals("image/heif", staging().copy(ByteArrayInputStream(ByteArray(1)), "photo.unknown", "image/heif").mediaType)
        assertEquals("application/octet-stream", staging().copy(ByteArrayInputStream(ByteArray(1)), "x", "evil\ntype").mediaType)
        assertEquals("application/octet-stream", staging().copy(ByteArrayInputStream(ByteArray(1)), "x", null).mediaType)
    }

    @Test
    fun theLimitIsCountedWhileCopyingSoAFalseOrMissingSizeChangesNothing() {
        val exact = staging().copy(stream(AttachmentLimits.MAX_FILE_BYTES), "big.bin", null)
        assertEquals(AttachmentLimits.MAX_FILE_BYTES, exact.size)

        val refused = assertThrows(StagingRefused::class.java) { staging().copy(stream(AttachmentLimits.MAX_FILE_BYTES + 1), "big.bin", null) }
        assertTrue(refused.tooBig)
        // The refused file left no partial copy; only the accepted one is there.
        assertEquals(listOf(File(exact.location)), stagedFiles())
    }

    @Test
    fun aProviderThatFailsHalfwayLeavesNothing() {
        val failing = object : InputStream() {
            var sent = false
            override fun read(): Int = throw IOException("provider died")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("provider died")
                sent = true
                b.fill(1, off, off + 100)
                return 100
            }
        }
        assertThrows(IOException::class.java) { staging().copy(failing, "a.txt", null) }
        assertTrue(stagedFiles().isEmpty())
    }

    @Test
    fun removingAChipDeletesOnlyAFileOfThisRunsFolder() {
        val mine = staging().copy(ByteArrayInputStream(ByteArray(3)), "a.txt", null)
        val other = File(cache, "attachments/run-0/keep").apply { parentFile.mkdirs(); writeText("x") }
        val elsewhere = folder.newFile("elsewhere.txt")

        staging().delete(mine)
        staging().delete(StagedAttachment("x", "text/plain", 1, other.path))
        staging().delete(StagedAttachment("x", "text/plain", 1, elsewhere.path))
        // Deleting what is already gone is fine.
        staging().delete(mine)

        assertFalse(File(mine.location).exists())
        assertTrue(other.exists())
        assertTrue(elsewhere.exists())
    }

    @Test
    fun theStartSweepDeletesEarlierRunsAndNeverThisOnes() {
        File(cache, "attachments/run-0").apply { mkdirs() }.resolve("old").writeText("old")
        val current = staging("run-2")
        val kept = current.copy(ByteArrayInputStream(ByteArray(2)), "a.txt", null)

        current.sweepEarlierRuns()

        assertFalse(File(cache, "attachments/run-0").exists())
        assertTrue(File(kept.location).exists())
    }

    @Test
    fun theExportSweepKeepsWhatThisRunMade() {
        val export = File(cache, "export")
        val old = File(export, "old-share/a.pdf").apply { parentFile.mkdirs(); writeText("x"); parentFile.setLastModified(1_000L) }
        val crash = File(export, "crash.txt").apply { writeText("x"); setLastModified(1_000L) }
        val current = File(export, "new-share/b.pdf").apply { parentFile.mkdirs(); writeText("x") }

        sweepExports(export, runStartedAtMillis = System.currentTimeMillis() - 60_000)

        assertFalse(old.exists())
        assertFalse(crash.exists())
        assertTrue(current.exists())
        // A folder that was never made is fine.
        sweepExports(File(cache, "none"), 0L)
    }

    @Test
    fun tenFilesIncludeTheOnesAlreadyWaitingAndTheFirstOnesAreKept() {
        assertEquals(10, attachmentRoom(waiting = 0, picked = 12))
        assertEquals(3, attachmentRoom(waiting = 7, picked = 12))
        assertEquals(0, attachmentRoom(waiting = 10, picked = 1))
        assertEquals(0, attachmentRoom(waiting = 12, picked = 1))
        assertEquals(2, attachmentRoom(waiting = 0, picked = 2))
    }

    @Test
    fun eachChatKeepsItsOwnFilesAndASentMessageForgetsOnlyWhatItCarried() {
        val a1 = StagedAttachment("a1", "text/plain", 1, "/c/1")
        val a2 = StagedAttachment("a2", "text/plain", 1, "/c/2")
        val b1 = StagedAttachment("b1", "text/plain", 1, "/c/3")
        var files: ComposerFiles = emptyMap()
        files = files.with("chat-a", a1).with("chat-b", b1).with("chat-a", a2)

        assertEquals(listOf(a1, a2), files["chat-a"])
        assertEquals(listOf(b1), files["chat-b"])
        assertEquals(null, files["chat-c"])

        // A file picked while the message was being accepted stays; the empty composer has no entry.
        val a3 = StagedAttachment("a3", "text/plain", 1, "/c/4")
        val after = files.with("chat-a", a3).without("chat-a", listOf(a1, a2))
        assertEquals(listOf(a3), after["chat-a"])
        assertEquals(listOf(b1), after["chat-b"])
        assertEquals(setOf("chat-b"), after.without("chat-a", listOf(a3)).keys)
    }
}
