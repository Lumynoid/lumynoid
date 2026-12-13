package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.AttachmentImage
import dev.lusalhi.lumynoid.core.ImageLimits
import dev.lusalhi.lumynoid.core.StagedImage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The copies of attached pictures (AD-19, AD-33): written like event blobs, read back whole or not at all. */
class AttachmentBlobStoreTest {
    private val root = Files.createTempDirectory("blobs").toFile()
    private val staging = Files.createTempDirectory("staging").toFile()
    private val blobs = AttachmentBlobStore(EventBlobStore(root))

    private fun staged(bytes: ByteArray, width: Int = 8, height: Int = 6): StagedImage {
        val file = File(staging, "copy-${System.nanoTime()}")
        file.writeBytes(bytes)
        return StagedImage(file.absolutePath, bytes.size.toLong(), width, height)
    }

    private val bytes = ByteArray(5_000) { (it * 31).toByte() }

    @Test
    fun aPutPictureReadsBackByteForByteWithItsSizesAndHash() = runTest {
        val stored = blobs.put("c1", staged(bytes, 40, 30))

        assertEquals(5_000L, stored.size)
        assertEquals(40, stored.width)
        assertEquals(30, stored.height)
        assertEquals(64, stored.sha256.length)
        assertContentEquals(bytes, blobs.read("c1", stored))
        // The copy is kept apart for each conversation.
        assertNull(blobs.read("c2", stored))
    }

    @Test
    fun theWorkRunsOnTheDispatcherThatWasPassedIn() = runTest {
        val dispatcher = object : CoroutineDispatcher() {
            val dispatched = AtomicInteger()
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatched.incrementAndGet()
                block.run()
            }
        }
        val own = AttachmentBlobStore(EventBlobStore(root), dispatcher)

        val stored = own.put("c1", staged(bytes))
        assertEquals(1, dispatcher.dispatched.get())
        assertContentEquals(bytes, own.read("c1", stored))
        assertEquals(2, dispatcher.dispatched.get())
        own.discard("c1", stored)
        assertEquals(3, dispatcher.dispatched.get())
    }

    @Test
    fun aMissingOrDamagedCopyReadsAsNullAndNeverThrows() = runTest {
        val stored = blobs.put("c1", staged(bytes))
        val file = root.walkTopDown().single { it.isFile && it.name == stored.blobId }

        file.writeBytes(bytes.copyOf().also { it[10] = (it[10] + 1).toByte() })
        assertNull(blobs.read("c1", stored), "same size, other content")
        file.writeBytes(bytes.copyOf(100))
        assertNull(blobs.read("c1", stored), "shorter")
        file.delete()
        assertNull(blobs.read("c1", stored), "gone")
        assertNull(blobs.read("c1", stored.copy(blobId = "not-an-id")))
        assertNull(blobs.read("c1", stored.copy(size = 0)))
    }

    @Test
    fun aCopyCutOffAfterItWasDescribedIsNotStored() = runTest {
        val described = staged(bytes)
        File(described.location).writeBytes(bytes.copyOf(1_000))
        assertFailsWith<IOException> { blobs.put("c1", described) }
        // A copy that grew is as wrong as one that shrank.
        File(described.location).writeBytes(bytes + 1)
        assertFailsWith<IOException> { blobs.put("c1", described) }
        assertTrue(root.walkTopDown().none { it.isFile })
    }

    @Test
    fun aPictureThatCannotBeReadOrIsTooBigIsNotStored() = runTest {
        assertFailsWith<IOException> { blobs.put("c1", StagedImage(File(staging, "nothing").absolutePath, 10, 1, 1)) }
        val big = File(staging, "big")
        java.io.RandomAccessFile(big, "rw").use { it.setLength(ImageLimits.MAX_BYTES + 1) }
        assertFailsWith<IOException> { blobs.put("c1", StagedImage(big.absolutePath, big.length(), 1, 1)) }
        assertTrue(root.walkTopDown().none { it.isFile })
    }

    @Test
    fun discardRemovesOnlyThatCopyAndAMissingOneIsFine() = runTest {
        val first = blobs.put("c1", staged(bytes))
        val second = blobs.put("c1", staged(bytes.reversedArray()))
        assertNotEquals(first.blobId, second.blobId)

        blobs.discard("c1", first)
        blobs.discard("c1", first)
        blobs.discard("never-existed", first)

        assertNull(blobs.read("c1", first))
        assertContentEquals(bytes.reversedArray(), blobs.read("c1", second))
    }

    @Test
    fun deletingTheConversationRemovesItsPicturesToo() = runTest {
        val kept = blobs.put("c2", staged(bytes))
        val gone = blobs.put("c1", staged(bytes))

        EventBlobStore(root).deleteConversation("c1")

        assertNull(blobs.read("c1", gone))
        assertContentEquals(bytes, blobs.read("c2", kept))
        assertFalse(root.walkTopDown().any { it.isFile && it.name == gone.blobId })
    }

    @Test
    fun theStoredFormIsPlainDataThatDoesNotHoldTheBytes() {
        val image = AttachmentImage("b", "h", 3, 1, 2)
        assertFalse(image.toString().contains("["))
    }
}
