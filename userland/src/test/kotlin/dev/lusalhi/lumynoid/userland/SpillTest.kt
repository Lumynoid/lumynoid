package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Large outputs become files of the workspace, never through a link, and go with their chat (AD-31). */
class SpillTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val port get() = UserlandRuntime.spills(workspaces)
    private val project = WorkspaceScope.Project("ws-1", "proj-1")
    private val output: Path get() = workspaces.resolve("ws-1/.lumynoid/output")

    private fun write(scope: WorkspaceScope = project, chat: String = "chat-1", call: String = "call-1", text: String = "full text") =
        runBlocking { port.write(scope, chat, call, text) }

    private fun delete(scope: WorkspaceScope = project, chat: String = "chat-1") = runBlocking { port.delete(scope, chat) }

    private fun names(folder: Path): List<String> = Files.list(folder).use { entries -> entries.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun theWholeTextGoesToAFileUnderThePathTheToolsAndCommandsUse() {
        val text = "é😀\n".repeat(100_000)
        assertEquals("/workspace/.lumynoid/output/chat-1/call-1.txt", write(text = text))
        assertEquals(text, Files.readString(output.resolve("chat-1/call-1.txt")))
        // No temporary file stays behind.
        assertEquals(listOf("call-1.txt"), names(output.resolve("chat-1")))
    }

    @Test
    fun aPlainChatsFileIsInItsOwnScratchWorkspace() {
        assertEquals("/workspace/.lumynoid/output/chat-1/call-1.txt", write(WorkspaceScope.ChatScratch("chat-1")))
        assertTrue(Files.isRegularFile(base.resolve("chat-workspaces/chat-1/workspace/.lumynoid/output/chat-1/call-1.txt")))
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
        val own = UserlandRuntime.spills(workspaces, dispatcher)
        runBlocking { own.write(project, "chat-1", "call-1", "text") }
        assertEquals(1, dispatcher.dispatched.get())
        runBlocking { own.delete(project, "chat-1") }
        assertEquals(2, dispatcher.dispatched.get())
    }

    @Test
    fun aLinkAnywhereOnTheWayIsNeverWrittenOrDeletedThrough() {
        for (linked in listOf(".lumynoid", ".lumynoid/output", ".lumynoid/output/chat-1")) {
            val workspace = workspaces.resolve("ws-1")
            val outside = base.resolve("outside")
            for (kept in listOf("output/chat-1", "chat-1", "")) {
                Files.createDirectories(outside.resolve(kept))
                Files.writeString(outside.resolve(kept).resolve("keep.txt"), "mine")
            }
            val before = Files.walk(outside).use { it.count() }
            val link = workspace.resolve(linked)
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, outside)

            assertNull(linked, write())
            delete()

            assertEquals(linked, before, Files.walk(outside).use { it.count() })
            assertTrue(linked, Files.isSymbolicLink(link))
            forceDeleteTree(workspace)
            forceDeleteTree(outside)
        }
    }

    @Test
    fun aNameThatIsTakenAFileInTheWayOrAnUnsafeIdCountsAsAFailedWrite() {
        val outside = base.resolve("outside.txt").also { Files.writeString(it, "secret") }
        Files.createDirectories(output.resolve("chat-1"))
        Files.createSymbolicLink(output.resolve("chat-1/call-1.txt"), outside)
        assertNull(write())
        assertEquals("secret", Files.readString(outside))
        assertEquals(listOf("call-1.txt"), names(output.resolve("chat-1")))

        Files.writeString(output.resolve("chat-2"), "a file")
        assertNull(write(chat = "chat-2"))
        assertNull(write(call = "../../escape"))
        assertNull(write(chat = ".."))
        assertNull(write(WorkspaceScope.Project("../ws", "proj-1")))
    }

    @Test
    fun deletingTakesOneChatsFilesOnlyAndMakesNothing() {
        delete()
        assertFalse(Files.exists(workspaces))

        write()
        write(chat = "chat-2")
        Files.writeString(workspaces.resolve("ws-1/report.txt"), "project file")
        delete()
        assertEquals(listOf("chat-2"), names(output))
        assertTrue(Files.exists(workspaces.resolve("ws-1/report.txt")))
        delete()
    }

    @Test
    fun foldersAProgramClosedAreOpenedForTheDelete() {
        write()
        for (folder in listOf(output.resolve("chat-1"), output, output.parent)) {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"))
        }
        delete()
        assertFalse(Files.exists(output.resolve("chat-1")))
    }

    @Test
    fun aDeleteThatCannotLookIntoTheWorkspaceThrowsAndCanBeTriedAgain() {
        assumeFalse("file modes do not apply to root", System.getProperty("user.name") == "root")
        write()
        val workspace = workspaces.resolve("ws-1")
        val open = Files.getPosixFilePermissions(workspace)
        Files.setPosixFilePermissions(workspace, PosixFilePermissions.fromString("---------"))
        try {
            assertThrows(IOException::class.java) { delete() }
        } finally {
            Files.setPosixFilePermissions(workspace, open)
        }
        assertTrue(Files.exists(output.resolve("chat-1/call-1.txt")))
        delete()
        assertFalse(Files.exists(output.resolve("chat-1")))
    }
}
