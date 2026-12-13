package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.AttachmentFailure
import dev.lusalhi.lumynoid.core.AttachmentLimits
import dev.lusalhi.lumynoid.core.AttachmentPlacement
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Attachments enter a workspace by moving a staged file, never replacing or following anything (AD-33). */
class AttachmentsTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val port get() = UserlandRuntime.attachments(workspaces)
    private val project = WorkspaceScope.Project("ws-1", "proj-1")
    private val scratch = WorkspaceScope.ChatScratch("chat-1")
    private val projectFiles: Path get() = workspaces.resolve("ws-1")
    private val staging: Path get() = base.resolve("cache").resolve("attachments").resolve("run").also { Files.createDirectories(it) }
    private var counter = 0

    private fun stage(name: String, content: String = "content of $name", type: String = "text/plain"): StagedAttachment {
        val file = staging.resolve("staged-${counter++}")
        Files.write(file, content.toByteArray())
        return StagedAttachment(name, type, content.length.toLong(), file.toString())
    }

    private fun place(scope: WorkspaceScope, vararg staged: StagedAttachment) =
        (runBlocking { port.place(scope, staged.toList()) } as AttachmentPlacement.Placed).files

    private fun refusal(scope: WorkspaceScope, vararg staged: StagedAttachment) =
        (runBlocking { port.place(scope, staged.toList()) } as AttachmentPlacement.Refused).failure

    private fun attachments(): Path = projectFiles.resolve("attachments")

    @Test
    fun aFileIsMovedIntoAttachmentsAndRecordedWithItsTypeAndSize() {
        val csv = stage("data.csv", "a,b\n1,2\n", type = "application/octet-stream")
        val placed = place(project, csv)

        val attachment = placed.single().attachment
        assertEquals("attachments/data.csv", attachment.path)
        assertEquals("text/csv", attachment.mediaType)
        assertEquals(8L, attachment.size)
        assertEquals("a,b\n1,2\n", Files.readString(attachments().resolve("data.csv")))
        assertFalse(Files.exists(Path.of(csv.location)))
    }

    @Test
    fun theWorkRunsOnTheDispatcherThatWasPassedIn() {
        val dispatcher = object : CoroutineDispatcher() {
            val dispatched = AtomicInteger()
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatched.incrementAndGet()
                block.run()
            }
        }
        val own = UserlandRuntime.attachments(workspaces, dispatcher)

        val placed = (runBlocking { own.place(project, listOf(stage("a.txt"))) } as AttachmentPlacement.Placed).files
        assertEquals(1, dispatcher.dispatched.get())
        runBlocking { own.giveBack(project, placed) }
        assertEquals(2, dispatcher.dispatched.get())
    }

    @Test
    fun aPlainChatsFilesGoToItsOwnScratchWorkspace() {
        place(scratch, stage("a.txt"))
        assertTrue(Files.isRegularFile(base.resolve("chat-workspaces/chat-1/workspace/attachments/a.txt")))
    }

    @Test
    fun aNameThatExistsOrIsPickedTwiceGetsASuffixAndTheExistingFileIsUnchanged() {
        place(project, stage("data.csv", "first"))
        val placed = place(project, stage("data.csv", "second"), stage("data.csv", "third"))

        assertEquals(listOf("attachments/data-2.csv", "attachments/data-3.csv"), placed.map { it.attachment.path })
        assertEquals("first", Files.readString(attachments().resolve("data.csv")))
        assertEquals("second", Files.readString(attachments().resolve("data-2.csv")))
        assertEquals("third", Files.readString(attachments().resolve("data-3.csv")))
    }

    @Test
    fun aPlantedLinkIsNeverWrittenThroughAndTheFileGoesToTheNextName() {
        val outside = base.resolve("outside.txt").also { Files.writeString(it, "secret") }
        Files.createDirectories(attachments())
        Files.createSymbolicLink(attachments().resolve("data.csv"), outside)
        // A link that points nowhere takes the name as well.
        Files.createSymbolicLink(attachments().resolve("data-2.csv"), base.resolve("missing"))

        val placed = place(project, stage("data.csv", "mine"))

        assertEquals("attachments/data-3.csv", placed.single().attachment.path)
        assertEquals("secret", Files.readString(outside))
        assertFalse(Files.exists(base.resolve("missing")))
    }

    @Test
    fun anAttachmentsLinkOrFileWritesNothingAndLeavesTheStagedFiles() {
        for (plant in listOf<(Path) -> Unit>(
            { Files.createSymbolicLink(it, base.resolve("elsewhere").also(Files::createDirectories)) },
            { Files.writeString(it, "not a folder") },
        )) {
            Files.createDirectories(projectFiles)
            plant(attachments())
            val staged = stage("a.txt")

            val failure = refusal(project, staged)

            assertEquals(AttachmentFailure.NOT_A_FOLDER, failure)
            assertTrue(Files.exists(Path.of(staged.location)))
            assertEquals(0, Files.list(base.resolve("elsewhere")).use { it.count() }.let { if (Files.isDirectory(base.resolve("elsewhere"))) it else 0 })
            Files.delete(attachments())
        }
    }

    @Test
    fun aFileOverTheLimitIsRefusedWhateverThePickerSaidAndNothingElseMoves() {
        val fine = stage("fine.txt")
        val huge = staging.resolve("huge")
        RandomAccessFile(huge.toFile(), "rw").use { it.setLength(AttachmentLimits.MAX_FILE_BYTES + 1) }
        // The size the caller claims is false: the file itself is what counts.
        val claimed = StagedAttachment("huge.bin", "application/octet-stream", 5, huge.toString())

        val failure = refusal(project, fine, claimed)

        assertEquals(AttachmentFailure.TOO_BIG, failure)
        assertTrue(Files.exists(Path.of(fine.location)))
        assertTrue(Files.exists(huge))
        assertFalse(Files.exists(attachments().resolve("fine.txt")))
    }

    @Test
    fun aFileOfExactlyTheLimitIsAccepted() {
        val limit = staging.resolve("limit")
        RandomAccessFile(limit.toFile(), "rw").use { it.setLength(AttachmentLimits.MAX_FILE_BYTES) }
        val placed = place(project, StagedAttachment("limit.bin", "application/octet-stream", 1, limit.toString()))
        assertEquals(AttachmentLimits.MAX_FILE_BYTES, placed.single().attachment.size)
    }

    @Test
    fun moreThanTenFilesAreRefusedAndTenAreFine() {
        val eleven = (1..11).map { stage("f$it.txt") }
        assertEquals(
            AttachmentFailure.TOO_MANY,
            refusal(project, *eleven.toTypedArray()),
        )
        assertTrue(eleven.all { Files.exists(Path.of(it.location)) })
        assertEquals(10, place(project, *eleven.take(10).toTypedArray()).size)
    }

    @Test
    fun aStagedFileThatCannotBeReadIsRefusedBeforeAnythingMoves() {
        val fine = stage("fine.txt")
        val gone = StagedAttachment("gone.txt", "text/plain", 1, staging.resolve("gone").toString())
        val folder = StagedAttachment("dir", "text/plain", 1, Files.createDirectory(staging.resolve("dir")).toString())
        for (bad in listOf(gone, folder)) {
            val failure = refusal(project, fine, bad)
            assertEquals(AttachmentFailure.UNREADABLE, failure)
            assertTrue(Files.exists(Path.of(fine.location)))
        }
        assertFalse(Files.exists(attachments().resolve("fine.txt")))
    }

    @Test
    fun givingBackMovesEveryPlacedFileToItsStagedLocation() {
        val first = stage("a.txt", "one")
        val second = stage("b.txt", "two")
        val placed = place(project, first, second)
        assertFalse(Files.exists(Path.of(first.location)))

        runBlocking { port.giveBack(project, placed) }

        assertEquals("one", Files.readString(Path.of(first.location)))
        assertEquals("two", Files.readString(Path.of(second.location)))
        assertEquals(0, Files.list(attachments()).use { it.count() })
    }

    @Test
    fun givingBackDeletesAFileThatCannotGoBackAndNeverFollowsALink() {
        val staged = stage("a.txt", "one")
        val placed = place(project, staged)
        // The staging folder is gone: the file is deleted rather than left in the workspace.
        Files.delete(staging)
        runBlocking { port.giveBack(project, placed) }
        assertFalse(Files.exists(attachments().resolve("a.txt")))

        // A link that took the placed file's place is left alone.
        val second = stage("b.txt")
        val placedSecond = place(project, second)
        val outside = base.resolve("outside.txt").also { Files.writeString(it, "secret") }
        Files.delete(attachments().resolve("b.txt"))
        Files.createSymbolicLink(attachments().resolve("b.txt"), outside)
        runBlocking { port.giveBack(project, placedSecond) }
        assertEquals("secret", Files.readString(outside))
        assertFalse(Files.exists(Path.of(second.location)))
    }

    @Test
    fun theNameOfAFileIsCleanedToOneSafeSegmentThatKeepsItsExtension() {
        fun name(raw: String?) = AttachmentName.of(raw).candidate(1)
        assertEquals("b.txt", name("../a/b.txt"))
        assertEquals("b.txt", name("..\\a\\b.txt"))
        assertEquals("report.pdf", name("re\u0000po\u0007rt\n.pdf"))
        assertEquals("bashrc", name(".bashrc"))
        assertEquals("hidden.txt", name("...hidden.txt"))
        assertEquals("attachment", name(""))
        assertEquals("attachment", name(".."))
        assertEquals("attachment", name(null))
        assertEquals("attachment", name("/"))
        assertEquals("a.txt", name("  a.txt  "))
        // A direction override must not hide what the extension is.
        assertEquals("photoexe.jpg", name("photo‮exe.jpg"))
        assertEquals("foo.", name("foo."))
    }

    @Test
    fun aLongNameIsCutToTheByteLimitWithItsExtensionAndItsSuffix() {
        val long = "a".repeat(300) + ".csv"
        for (attempt in listOf(1, 2, 3, 12)) {
            val candidate = AttachmentName.of(long).candidate(attempt)
            assertTrue(candidate, candidate.toByteArray().size <= 255)
            assertTrue(candidate, candidate.endsWith(".csv"))
            if (attempt > 1) assertTrue(candidate, candidate.endsWith("-$attempt.csv"))
        }
        assertEquals(255, AttachmentName.of(long).candidate(1).toByteArray().size)

        // Three-byte characters are cut between characters, never inside one.
        val wide = "日".repeat(200) + ".txt"
        val cut = AttachmentName.of(wide).candidate(2)
        assertTrue(cut.toByteArray().size <= 255)
        assertTrue(cut.endsWith("-2.txt"))
        assertTrue(cut.dropLast(6).all { it == '日' })

        // An extension too long to keep is part of the name and is cut with it.
        val odd = AttachmentName.of("x." + "e".repeat(300)).candidate(1)
        assertTrue(odd.toByteArray().size <= 255)

        // Surrogate pairs stay whole.
        val emoji = AttachmentName.of("😀".repeat(100) + ".md").candidate(3)
        assertTrue(emoji.toByteArray().size <= 255)
        assertTrue(emoji.removeSuffix("-3.md").all { it == '\uD83D' || it == '\uDE00' })
    }

    @Test
    fun aLongNameIsAcceptedOnDiskAndAnExistingOneStillGetsASuffix() {
        val long = "n".repeat(300) + ".csv"
        val first = place(project, stage(long)).single().attachment.path
        val second = place(project, stage(long)).single().attachment.path
        assertEquals(255, first.removePrefix("attachments/").toByteArray().size)
        assertTrue(second.endsWith("-2.csv"))
        assertArrayEquals(
            arrayOf(first.removePrefix("attachments/"), second.removePrefix("attachments/")).sortedArray(),
            Files.list(attachments()).use { list -> list.map { it.fileName.toString() }.toList() }.sorted().toTypedArray(),
        )
    }
}
