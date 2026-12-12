package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.userland.ExportInterruptedException
import dev.lusalhi.lumynoid.userland.ExportRejectedException
import dev.lusalhi.lumynoid.userland.ExportRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Share copies a file into its own folder and Save writes it to a chosen document; both stop at what the workspace refuses (AD-33). */
class ArtifactExportTest {
    @get:Rule val folder = TemporaryFolder()

    private val export get() = File(folder.root, "export")

    private fun source(bytes: ByteArray, limitSeen: MutableList<Long> = mutableListOf()) = ExportSource { _, limit, out ->
        limitSeen += limit
        out.write(bytes)
        bytes.size.toLong()
    }

    @Test
    fun aShareIsACopyWithTheRightNameInAFolderOfItsOwn() {
        val limits = mutableListOf<Long>()
        val first = copyForShare(source(ByteArray(5) { 1 }, limits), "out/report.pdf", export, "share-1")
        val second = copyForShare(source(ByteArray(6) { 2 }), "out/report.pdf", export, "share-2")

        assertEquals(File(export, "share-1/report.pdf"), first)
        assertEquals(5L, first.length())
        // A second share never deletes the file another app may still be reading.
        assertTrue(first.exists())
        assertTrue(second.exists())
        assertEquals(listOf(SHARE_LIMIT_BYTES), limits)
        assertEquals(100L * 1024 * 1024, SHARE_LIMIT_BYTES)
    }

    @Test
    fun aRefusedOrFailedShareLeavesNoFolder() {
        val refused = ExportSource { _, _, _ -> throw ExportRejectedException(ExportRejection.TOO_BIG) }
        assertThrows(ExportRejectedException::class.java) { copyForShare(refused, "a.zip", export, "s1") }
        assertFalse(File(export, "s1").exists())

        val changed = ExportSource { _, _, out -> out.write(1); throw ExportInterruptedException("changed") }
        assertThrows(ExportInterruptedException::class.java) { copyForShare(changed, "a.zip", export, "s2") }
        assertFalse(File(export, "s2").exists())
    }

    @Test
    fun eachProblemHasItsOwnMessage() {
        assertEquals(ExportProblem.TOO_BIG, exportProblemOf(ExportRejectedException(ExportRejection.TOO_BIG)))
        assertEquals(ExportProblem.UNAVAILABLE, exportProblemOf(ExportRejectedException(ExportRejection.UNAVAILABLE)))
        assertEquals(ExportProblem.UNAVAILABLE, exportProblemOf(ExportInterruptedException("changed")))
        assertEquals(ExportProblem.FAILED, exportProblemOf(IOException("disk")))
    }

    @Test
    fun aSaveWritesTheWholeFileToTheChosenDocument() {
        val out = ByteArrayOutputStream()
        var discarded = false
        val outcome = saveToDocument(source(ByteArray(9) { 3 }), "a.bin", { true }, { out }, { discarded = true })
        assertEquals(SaveOutcome.SAVED, outcome)
        assertEquals(9, out.size())
        assertFalse(discarded)
    }

    @Test
    fun aFileThatIsGoneIsRefusedAndTheEmptyDocumentIsRemoved() {
        var discarded = false
        val gone = ExportSource { _, _, _ -> throw ExportRejectedException(ExportRejection.UNAVAILABLE) }
        assertEquals(SaveOutcome.UNAVAILABLE, saveToDocument(gone, "a.bin", { true }, { ByteArrayOutputStream() }, { discarded = true }))
        assertTrue(discarded)
    }

    @Test
    fun aWriteThatFailsSaysTheCopyMayBeIncompleteAndTriesToRemoveIt() {
        var discarded = false
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw IOException("no space")
        }
        assertEquals(SaveOutcome.INCOMPLETE, saveToDocument(source(ByteArray(3)), "a.bin", { true }, { broken }, { discarded = true }))
        assertTrue(discarded)

        val interrupted = ExportSource { _, _, _ -> throw ExportInterruptedException("changed") }
        assertEquals(SaveOutcome.INCOMPLETE, saveToDocument(interrupted, "a.bin", { true }, { ByteArrayOutputStream() }, {}))
    }

    @Test
    fun aDocumentThatCannotBeOpenedIsAFailureNotACrash() {
        assertEquals(SaveOutcome.FAILED, saveToDocument(source(ByteArray(1)), "a.bin", { true }, { null }, {}))
        assertEquals(SaveOutcome.FAILED, saveToDocument(source(ByteArray(1)), "a.bin", { true }, { throw IOException("gone") }, {}))
    }

    @Test
    fun aFileThatIsAlreadyGoneNeverOpensTheDocument() {
        var opened = false
        var discarded = false
        val outcome = saveToDocument(source(ByteArray(1)), "a.bin", { false }, { opened = true; ByteArrayOutputStream() }, { discarded = true })
        assertEquals(SaveOutcome.UNAVAILABLE, outcome)
        // Opening empties the document, and the user may have chosen a file that was already there.
        assertFalse(opened)
        assertTrue(discarded)
    }

    @Test
    fun anyExceptionOfTheOtherAppIsAFailedSaveNotACrash() {
        assertEquals(SaveOutcome.FAILED, saveToDocument(source(ByteArray(1)), "a.bin", { true }, { throw SecurityException("revoked") }, {}))
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw IllegalStateException("provider bug")
        }
        assertEquals(SaveOutcome.INCOMPLETE, saveToDocument(source(ByteArray(1)), "a.bin", { true }, { broken }, {}))
    }

    @Test
    fun textIsShownOnlyForTextTypesAndFilesOfNoKnownType() {
        assertTrue(mayShowAsText("text/plain"))
        assertTrue(mayShowAsText("text/csv"))
        assertTrue(mayShowAsText("application/json"))
        assertTrue(mayShowAsText("application/octet-stream"))
        assertFalse(mayShowAsText("application/pdf"))
        assertFalse(mayShowAsText("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        assertFalse(mayShowAsText("image/png"))
        assertEquals(256 * 1024, TEXT_PREVIEW_LIMIT)
    }
}
