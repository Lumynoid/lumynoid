package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.MemoryRefusal
import dev.lusalhi.lumynoid.core.MemoryWrite
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.core.memorySha256
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** `MEMORY.md` and `PROGRESS.md` of a project: read, written and refused on the phone's file system (AD-35). */
class ProjectMemoryFilesTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val active = mutableSetOf("proj-1")
    private val port get() = UserlandRuntime.projectMemory(workspaces, { id -> if (id in active) "ws-1" else null })
    private val workspace: Path get() = workspaces.resolve("ws-1")

    private fun read() = checkNotNull(runBlocking { port.read("proj-1") })
    private fun write(file: MemoryFile, content: String?, expected: String?) = runBlocking { port.write("proj-1", file, content, expected) }
    private fun put(name: String, text: String) {
        Files.createDirectories(workspace)
        Files.writeString(workspace.resolve(name), text)
    }

    @Test
    fun aMissingWorkspaceOrFileIsNoNotesAndReadingCreatesNothing() {
        assertEquals(MemoryFileState.Absent, read().memory)
        assertEquals(MemoryFileState.Absent, read().progress)
        assertFalse(Files.exists(workspaces))
        active.clear()
        assertNull(runBlocking { port.read("proj-1") })
    }

    @Test
    fun aPresentFileGivesItsTextSizeAndHash() {
        put("MEMORY.md", "é fact")
        val state = read().memory as MemoryFileState.Present
        assertEquals("é fact", state.text)
        assertEquals(7L, state.sizeBytes)
        assertEquals(memorySha256("é fact"), state.sha256)
    }

    @Test
    fun aWriteNeedsTheVersionTheWriterSawAndIsRefusedWhenTheFileChanged() {
        // A missing file must still be missing.
        val first = write(MemoryFile.MEMORY, "one", null) as MemoryWrite.Written
        assertNull(first.before)
        assertEquals(memorySha256("one"), first.sha256)
        assertEquals("one", Files.readString(workspace.resolve("MEMORY.md")))

        // A second writer that still believes the file is missing sees the file instead of overwriting it.
        val late = write(MemoryFile.MEMORY, "two", null) as MemoryWrite.Changed
        assertEquals("one", (late.current as MemoryFileState.Present).text)
        assertEquals("one", Files.readString(workspace.resolve("MEMORY.md")))

        val second = write(MemoryFile.MEMORY, "two", memorySha256("one")) as MemoryWrite.Written
        assertEquals("one", second.before)
        put("MEMORY.md", "by the shell")
        val stale = write(MemoryFile.MEMORY, "three", second.sha256) as MemoryWrite.Changed
        assertEquals("by the shell", (stale.current as MemoryFileState.Present).text)
        assertEquals("by the shell", Files.readString(workspace.resolve("MEMORY.md")))

        // A file that was deleted since is shown as missing and not recreated from an old version.
        Files.delete(workspace.resolve("MEMORY.md"))
        assertEquals(MemoryWrite.Changed(MemoryFileState.Absent), write(MemoryFile.MEMORY, "four", memorySha256("by the shell")))
        assertFalse(Files.exists(workspace.resolve("MEMORY.md")))
    }

    @Test
    fun aWriteOfMoreThan16KiBOrInvalidTextIsRefusedBeforeAnythingIsTouched() {
        assertEquals(MemoryWrite.Refused(MemoryRefusal.CONTENT_TOO_BIG), write(MemoryFile.MEMORY, "é".repeat(8_193), null))
        assertEquals(MemoryWrite.Refused(MemoryRefusal.NOT_UTF8), write(MemoryFile.MEMORY, "a\uD800b", null))
        assertFalse(Files.exists(workspaces))
        assertTrue(write(MemoryFile.MEMORY, "é".repeat(8_192), null) is MemoryWrite.Written)
    }

    @Test
    fun deletingGivesTheOldTextAndAMissingFileStaysMissingWithoutMakingAFolder() {
        put("PROGRESS.md", "state")
        val deleted = write(MemoryFile.PROGRESS, null, memorySha256("state")) as MemoryWrite.Written
        assertEquals("state", deleted.before)
        assertNull(deleted.sha256)
        assertFalse(Files.exists(workspace.resolve("PROGRESS.md")))

        Files.delete(workspace)
        assertEquals(MemoryWrite.Changed(MemoryFileState.Absent), write(MemoryFile.PROGRESS, null, "abc"))
        assertFalse(Files.exists(workspace))
    }

    @Test
    fun aLinkAFolderAndAFileWithAnotherNameForItAreNotNotesAndAreNeverWrittenThrough() {
        val outside = base.resolve("outside.txt")
        Files.writeString(outside, "mine")
        Files.createDirectories(workspace)
        Files.createSymbolicLink(workspace.resolve("MEMORY.md"), outside)
        Files.createDirectory(workspace.resolve("PROGRESS.md"))

        assertEquals(MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR), read().memory)
        assertEquals(MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR), read().progress)
        assertEquals(MemoryWrite.Refused(MemoryRefusal.NOT_REGULAR), write(MemoryFile.MEMORY, "x", null))
        assertEquals(MemoryWrite.Refused(MemoryRefusal.NOT_REGULAR), write(MemoryFile.MEMORY, null, "x"))
        assertEquals("mine", Files.readString(outside))

        Files.delete(workspace.resolve("MEMORY.md"))
        Files.writeString(workspace.resolve("other.txt"), "shared")
        Files.createLink(workspace.resolve("MEMORY.md"), workspace.resolve("other.txt"))
        assertEquals(MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR), read().memory)
        assertEquals(MemoryWrite.Refused(MemoryRefusal.NOT_REGULAR), write(MemoryFile.MEMORY, "x", null))
        assertEquals("shared", Files.readString(workspace.resolve("other.txt")))
    }

    @Test
    fun aLinkedWorkspaceFolderIsNeverWrittenThrough() {
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.createDirectories(workspaces)
        Files.createSymbolicLink(workspace, outside)
        val result = write(MemoryFile.MEMORY, "x", null)
        assertTrue(result.toString(), result is MemoryWrite.Refused)
        assertTrue(Files.list(outside).use { it.count() } == 0L)
        assertTrue(read().memory is MemoryFileState.Absent)
    }

    @Test
    fun aFileThatIsNotUtf8IsUnusableWithItsHashAndNeverWritten() {
        Files.createDirectories(workspace)
        val bytes = byteArrayOf(0x61, 0xC3.toByte(), 0x28)
        Files.write(workspace.resolve("MEMORY.md"), bytes)
        val state = read().memory as MemoryFileState.Unusable
        assertEquals(MemoryRefusal.NOT_UTF8, state.reason)
        assertEquals(sha256Hex(bytes), state.sha256)
        assertEquals(MemoryWrite.Refused(MemoryRefusal.NOT_UTF8), write(MemoryFile.MEMORY, "x", state.sha256))
        assertTrue(Files.readAllBytes(workspace.resolve("MEMORY.md")).contentEquals(bytes))
    }

    @Test
    fun aFileOver256KiBGivesItsFirst16KiBAndIsNeverWritten() {
        put("MEMORY.md", "é".repeat(200_000))
        val state = read().memory as MemoryFileState.TooLarge
        assertEquals(400_000L, state.sizeBytes)
        // The head ends on a whole character a little past 16 KiB at most; the core cuts it to 16 KiB.
        assertTrue(state.head.startsWith("é".repeat(8_192)))
        assertTrue(state.head.encodeToByteArray().size <= 16 * 1024 + 3)
        assertEquals(MemoryWrite.Refused(MemoryRefusal.FILE_TOO_LARGE), write(MemoryFile.MEMORY, "x", "any"))
        assertEquals(400_000L, Files.size(workspace.resolve("MEMORY.md")))
    }

    @Test
    fun aWriteFindsTheProjectGoneOrBeingDeletedAndMakesNoFolder() {
        active.clear()
        assertEquals(MemoryWrite.Refused(MemoryRefusal.PROJECT_UNAVAILABLE), write(MemoryFile.MEMORY, "x", null))
        assertFalse(Files.exists(workspaces))
    }

    @Test
    fun aWriteIsEitherBeforeTheDeletionOfTheWorkspaceOrRefusedAfterIt() = runBlocking {
        // The deletion holds the lock of writes while it works, so a write started meanwhile waits and then finds the project gone.
        val deleting = async {
            WorkspaceWriteLock.mutex.withLock {
                delay(200)
                active.remove("proj-1")
                Files.createDirectories(workspace)
            }
        }
        delay(50)
        val result = port.write("proj-1", MemoryFile.MEMORY, "late", null)
        deleting.await()
        assertEquals(MemoryWrite.Refused(MemoryRefusal.PROJECT_UNAVAILABLE), result)
        assertFalse(Files.exists(workspace.resolve("MEMORY.md")))
    }

    @Test
    fun deletingTheWorkspaceTakesTheSameLock() = runBlocking {
        put("MEMORY.md", "fact")
        val held = async { WorkspaceWriteLock.mutex.withLock { delay(300) } }
        delay(50)
        val deletion = async { UserlandRuntime.deleteWorkspace(workspaces, "ws-1") }
        delay(100)
        assertTrue("the deletion waits for the lock", Files.exists(workspace.resolve("MEMORY.md")))
        held.await()
        deletion.await()
        assertFalse(Files.exists(workspace))
    }

    // --- the file tools

    private fun runtimeTools(scope: WorkspaceScope, origin: Origin = Origin.User) = UserlandRuntime(
        base.resolve("native"), workspaces, base.resolve("scratch"),
        GlibcEnvironment(
            RootfsInstaller(
                base.resolve("userland-glibc"), RootfsSpec("debian-test", "asset.tar.gz", 1L, "0".repeat(64)), RootfsSource { error("no download") },
                UserlandProcesses(Path.of("/nonexistent")),
            ),
            "https://example.invalid/asset",
        ),
        UserlandProcesses(Path.of("/nonexistent")),
    ).tools(ToolTask(ToolContext("task", "chat", scope), TaskRequest(origin, "chat", "hello")))

    private val project = WorkspaceScope.Project("ws-1", "proj-1")

    private fun call(path: String, content: String = "x") = buildJsonObject {
        put("path", path)
        put("content", content)
        put("expectedSha256", "0".repeat(64))
    }

    /** The two tools that write: one asks nothing of an existing file, the other needs the hash of the file it replaces. */
    private fun argsOf(name: String, path: String) = call(path).let { all ->
        if (name == "shell_replace_file") all else buildJsonObject { put("path", path); put("content", "x") }
    }

    @Test
    fun theFileToolsDenyTheNotesInAProjectAndNameTheToolToUseOnlyWhereItExists() {
        for ((origin, mentionsTool) in listOf(Origin.User to true, Origin.Scheduled("s") to false)) {
            val tools = runtimeTools(project, origin)
            for (name in listOf("shell_create_file", "shell_replace_file")) {
                val tool = tools.single { it.name == name }
                val expected = if (name == "shell_replace_file") RiskAssessment.DESTRUCTIVE else RiskAssessment.LOCAL_WRITE
                for (path in listOf("MEMORY.md", "/workspace/MEMORY.md", "/workspace/PROGRESS.md", "PROGRESS.md")) {
                    assertEquals("$name $path", RiskAssessment.DENIED, tool.assess(argsOf(name, path)))
                    val text = checkNotNull(tool.deniedText(argsOf(name, path)))
                    assertEquals(path, mentionsTool, "memory_update" in text)
                    assertTrue(text.startsWith("MEMORY.md and PROGRESS.md are this project's notes"))
                }
                // Another file, a file of the same name in a folder, and a lowercase name are ordinary files.
                for (path in listOf("notes.md", "docs/MEMORY.md", "memory.md")) {
                    assertEquals(path, expected, tool.assess(argsOf(name, path)))
                    assertNull(tool.deniedText(argsOf(name, path)))
                }
            }
            // Reading stays allowed.
            assertEquals(RiskAssessment.READ_ONLY, tools.single { it.name == "shell_read_file" }.assess(buildJsonObject { put("path", "MEMORY.md") }))
        }
    }

    @Test
    fun aPlainChatTreatsTheNamesAsOrdinaryFiles() {
        val tool = runtimeTools(WorkspaceScope.ChatScratch("chat")).single { it.name == "shell_create_file" }
        assertEquals(RiskAssessment.LOCAL_WRITE, tool.assess(argsOf("shell_create_file", "MEMORY.md")))
        assertNull(tool.deniedText(argsOf("shell_create_file", "MEMORY.md")))
    }
}
