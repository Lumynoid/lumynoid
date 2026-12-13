package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.StagedImage
import dev.lusalhi.lumynoid.core.TaskEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** The copy a model gets of a picture is made when the file is picked and kept or thrown away with it (AD-33). */
class PictureStagingTest {
    @get:Rule val folder = TemporaryFolder()

    private val cache get() = folder.root
    private val seen = mutableListOf<Pair<String, String>>()

    private fun staging(copier: PictureCopier) = AttachmentStaging(cache, "run-1", copier)

    private val works = PictureCopier { source, target ->
        seen += source.name to target.name
        target.writeBytes(ByteArray(12) { 5 })
        StagedImage(target.absolutePath, 12, 1_176, 1_568)
    }

    private fun jpeg() = ByteArrayInputStream(ByteArray(40) { 1 })

    @Test
    fun aPictureGetsItsCopyInTheSameFolderBesideTheOriginal() {
        val staged = staging(works).copy(jpeg(), "IMG_1.jpg", "image/jpeg")

        val image = staged.image!!
        assertEquals(StagedImage(image.location, 12, 1_176, 1_568), image)
        assertEquals(File(staged.location).parentFile, File(image.location).parentFile)
        assertTrue(File(image.location).isFile)
        assertEquals(40L, staged.size)
        assertEquals(1, seen.size)
    }

    @Test
    fun aFileThatIsNoPictureIsNeverOfferedToTheDecoder() {
        val staging = staging(works)
        for ((name, type) in listOf("data.csv" to "text/csv", "logo.svg" to "image/svg+xml", "a.pdf" to "application/pdf", "x" to null)) {
            assertNull(name, staging.copy(jpeg(), name, type).image)
        }
        assertTrue(seen.isEmpty())
    }

    @Test
    fun aPictureThatCannotBeDecodedIsAnOrdinaryFile() {
        val staged = staging { _, _ -> null }.copy(jpeg(), "broken.png", "image/png")
        assertNull(staged.image)
        assertTrue(File(staged.location).isFile)
        assertEquals(1, File(cache, "attachments/run-1").listFiles()!!.size)
    }

    @Test
    fun aDecoderThatFailsOrLeavesARubbishCopyDoesNotBlockTheFile() {
        val throwing = staging { _, target -> target.writeBytes(ByteArray(3)); throw IOException("disk") }
        val staged = throwing.copy(jpeg(), "a.jpg", null)
        assertNull(staged.image)
        assertEquals(listOf(File(staged.location)), File(cache, "attachments/run-1").listFiles()!!.toList())

        val empty = staging { _, target -> target.writeBytes(ByteArray(0)); StagedImage(target.absolutePath, 0, 10, 10) }
        assertNull(empty.copy(jpeg(), "b.jpg", null).image)
        val unsized = staging { _, target -> target.writeBytes(ByteArray(4)); StagedImage(target.absolutePath, 4, 0, 10) }
        assertNull(unsized.copy(jpeg(), "c.jpg", null).image)
        // Only the originals are left: no copy of a refused picture stays in the cache.
        assertEquals(3, File(cache, "attachments/run-1").listFiles()!!.size)
    }

    @Test
    fun removingAChipDeletesTheCopyToo() {
        val staging = staging(works)
        val staged = staging.copy(jpeg(), "a.jpg", null)
        staging.delete(staged)
        assertFalse(File(staged.location).exists())
        assertFalse(File(staged.image!!.location).exists())
        // Again is fine.
        staging.delete(staged)
    }

    @Test
    fun deletingTheCopyAloneKeepsTheOriginalForThePlacement() {
        val staging = staging(works)
        val staged = staging.copy(jpeg(), "a.jpg", null)
        staging.deleteImage(staged)
        assertTrue(File(staged.location).exists())
        assertFalse(File(staged.image!!.location).exists())
    }

    @Test
    fun aCopyOutsideThisRunsFolderIsNeverDeleted() {
        val elsewhere = folder.newFile("elsewhere.jpg")
        val staged = StagedAttachment("a.jpg", "image/jpeg", 1, "/nonexistent/x", StagedImage(elsewhere.path, 1, 1, 1))
        staging(works).delete(staged)
        staging(works).deleteImage(staged)
        assertTrue(elsewhere.exists())
    }

    @Test
    fun theCopyIsSizedToTheLongSideWithoutEverEnlarging() {
        assertEquals(1_176 to 1_568, ImageCopy.targetSize(3_000, 4_000))
        assertEquals(1_568 to 1_176, ImageCopy.targetSize(4_000, 3_000))
        assertEquals(1_568 to 1_568, ImageCopy.targetSize(1_568, 1_568))
        assertEquals(200 to 100, ImageCopy.targetSize(200, 100))
        assertEquals(1_568 to 1, ImageCopy.targetSize(100_000, 64))
        assertEquals(1_568 to 1_568, ImageCopy.targetSize(2_000, 2_000))
    }

    @Test
    fun onlyPictureTypesAMobileDecoderReadsAreCopied() {
        for (type in listOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "IMAGE/JPEG", "image/png; charset=x")) {
            assertTrue(type, ImageCopy.isPicture(type))
        }
        for (type in listOf("image/svg+xml", "application/pdf", "text/plain", "application/octet-stream", "image/")) {
            assertFalse(type, ImageCopy.isPicture(type))
        }
    }

    @Test
    fun theNoticeRowFollowsTheMessageItBelongsTo() {
        val plain = TaskEvent.AssistantMessage("a1", "t1", 1L, "ok")
        val left = TaskEvent.AssistantMessage("a2", "t2", 2L, "I could not see it", imagesLeftOut = true)
        assertEquals(listOf(ChatRow.Event(plain), ChatRow.ImagesLeftOut("a2"), ChatRow.Event(left)), chatRows(listOf(plain, left)))
    }
}
