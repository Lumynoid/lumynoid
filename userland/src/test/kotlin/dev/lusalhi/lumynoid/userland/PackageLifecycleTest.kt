package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Package lifetime follows the project, not the conversation: `package-plans/<workspaceId>` is kept across restarts, chats and
 * other projects, and only deleting the project removes it. These tests use the production storage layout and the production
 * delete path ([UserlandRuntime.deleteWorkspace]); the data layer's own test proves that deleting one chat of a project does
 * not call it.
 */
class PackageLifecycleTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val installs: Path get() = base.resolve("coding-installs")
    private val storage: Path get() = base.resolve("package-plans")

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private class Call(val argv: List<String>, val root: Path)

    private val calls = mutableListOf<Call>()

    /** A new object over the same storage stands for an app restart; no apt and no download may happen. */
    private fun plans(): PackagePlans = PackagePlans(
        storage,
        GlibcEnvironment(
            RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { error("no download") }, UserlandProcesses(Path.of("/nonexistent"))),
            "https://example.invalid/x",
        ),
        { _, _, _, _, _ -> error("apt must not run") },
        { it },
        PackageRunGuest { _, argv, _, root, _ ->
            calls += Call(argv, root)
            ProcessResult.Exited(0, "ran\n")
        },
        CodingWorkspace(workspaces),
    )

    private fun project(workspace: String, locked: Boolean = false) {
        val directory = storage.resolve(workspace)
        val root = Files.createDirectories(directory.resolve("root"))
        Files.createDirectories(root.resolve("tmp"))
        Files.createDirectories(workspaces.resolve(workspace))
        Files.write(workspaces.resolve(workspace).resolve("job.py"), "print(1)\n".encodeToByteArray())
        Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        Files.write(root.resolve("owner"), workspace.encodeToByteArray())
        Files.createDirectories(directory.resolve("apt/lists/partial"))
        Files.write(directory.resolve("apt/lists/Packages"), "apt-$workspace".encodeToByteArray())
        Files.write(directory.resolve("plan.json"), "plan-$workspace".encodeToByteArray())
        if (locked) {
            val locked = directory.resolve("root/usr/lib/locked")
            val deeper = Files.createDirectories(locked.resolve("deeper"))
            Files.write(deeper.resolve("libx.so"), "so".encodeToByteArray())
            Files.write(locked.resolve("libz.so"), "so".encodeToByteArray())
            Files.createDirectories(directory.resolve("root.old/etc"))
            Files.write(directory.resolve("root.old/etc/passwd"), "old".encodeToByteArray())
            Files.createDirectories(directory.resolve("${PackagePlans.STAGE_PREFIX}1/var"))
            Files.write(directory.resolve("${PackagePlans.STAGE_PREFIX}1/var/x"), "stage".encodeToByteArray())
            Files.createDirectories(installs.resolve(workspace).resolve("pinned"))
            Files.write(installs.resolve(workspace).resolve("pinned/index.js"), "install".encodeToByteArray())
            // Directories the guest left without owner access, deepest first so each chmod stays reachable.
            listOf(deeper, locked).forEach { Files.setPosixFilePermissions(it, emptySet()) }
        }
    }

    private fun context(workspace: String, conversation: String = "chat-1") =
        ToolContext("task", conversation, workspace, "project-$workspace")

    private fun run(plans: PackagePlans, context: ToolContext): ToolOutcome = runBlocking {
        plans.tools(context).single { it.name == "shell_package_run" }.execute(
            buildJsonObject {
                put("program", "python3")
                put("args", JsonArray(listOf(JsonPrimitive("job.py"))))
            },
            context,
        )
    }

    private fun delete(id: String) = runBlocking { UserlandRuntime.deleteWorkspace(workspaces, id) }

    /** Relative path to file bytes, `dir` for directories, `link:<target>` for links. */
    private fun snapshot(directory: Path): Map<String, String> = Files.walk(directory).use { stream ->
        stream.toList().associate { path ->
            directory.relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path, NOFOLLOW_LINKS) -> "dir"
                else -> Files.readAllBytes(path).decodeToString()
            }
        }
    }

    @After
    fun makeEverythingDeletable() {
        runCatching { forceDeleteTree(base.resolve("package-plans")) }
    }

    // --- the package follows the project

    @Test
    fun aRestartedAppFindsTheProjectRootAndRunsThereWithoutAptOrDownload() {
        project("workspace-a")
        assertTrue(run(plans(), context("workspace-a")).succeeded == true)
        val restarted = plans()
        val outcome = run(restarted, context("workspace-a"))
        assertEquals(true, outcome.succeeded)
        assertEquals(listOf(storage.resolve("workspace-a/root"), storage.resolve("workspace-a/root")), calls.map { it.root })
        assertEquals(storage.resolve("workspace-a/root"), runBlocking { restarted.installedRoot("workspace-a") })
    }

    @Test
    fun anotherChatOfTheSameProjectUsesTheSameRoot() {
        project("workspace-a")
        val plans = plans()
        run(plans, context("workspace-a", "chat-1"))
        run(plans, context("workspace-a", "chat-2"))
        assertEquals(2, calls.size)
        assertEquals(setOf(storage.resolve("workspace-a/root")), calls.map { it.root }.toSet())
    }

    @Test
    fun anotherProjectWithoutPackagesFailsInsteadOfFallingBackToTheOtherRootOrTheBase() {
        project("workspace-a")
        Files.createDirectories(workspaces.resolve("workspace-b"))
        // The shared base rootfs is really usable, so a fallback regression would run in it.
        val shared = Files.createDirectories(base.resolve("userland-glibc").resolve(spec.version))
        Files.write(shared.resolve(".lumynoid-rootfs-sha256"), spec.sha256.encodeToByteArray())
        assertTrue(RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))).locate() != null)
        val outcome = run(plans(), context("workspace-b"))
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "shell_package_plan" in outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage.resolve("workspace-b"), NOFOLLOW_LINKS))
    }

    // --- deleting the project

    @Test
    fun deletingAProjectRemovesAllItsPackageStateEvenWithLockedDirectoriesAndLeavesOthersUntouched() {
        project("workspace-a", locked = true)
        project("workspace-b")
        val outside = Files.createDirectories(files.root.toPath().resolve("outside"))
        Files.write(outside.resolve("keep.txt"), "outside".encodeToByteArray())
        Files.createSymbolicLink(storage.resolve("workspace-a/root/usr/escape"), outside)
        Files.createSymbolicLink(storage.resolve("workspace-a/apt/escape-file"), outside.resolve("keep.txt"))
        val before = listOf(storage.resolve("workspace-b"), workspaces.resolve("workspace-b")).map(::snapshot)
        val outsideBefore = snapshot(outside)

        delete("workspace-a")

        assertFalse(Files.exists(storage.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(workspaces.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(installs.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertEquals(outsideBefore, snapshot(outside))
        assertEquals(before, listOf(storage.resolve("workspace-b"), workspaces.resolve("workspace-b")).map(::snapshot))
        // B still runs from its own root.
        assertEquals(true, run(plans(), context("workspace-b")).succeeded)
        assertEquals(storage.resolve("workspace-b/root"), calls.single().root)
    }

    @Test
    fun aFailedCleanupStopsAtTheFirstFailureAndTheNextCallFinishesIt() {
        project("workspace-a", locked = true)
        project("workspace-b")
        val blocker = workspaces.resolve("workspace-a")
        // The project's workspace entry is not a directory: the first tree fails, nothing after it is touched.
        Files.walk(blocker).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach(Files::delete)
        Files.write(blocker, "not a directory".encodeToByteArray())
        val bBefore = snapshot(storage.resolve("workspace-b"))

        try {
            delete("workspace-a")
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertTrue(Files.isDirectory(storage.resolve("workspace-a/root"), NOFOLLOW_LINKS))
        assertTrue(Files.isDirectory(installs.resolve("workspace-a"), NOFOLLOW_LINKS))

        Files.delete(blocker)
        delete("workspace-a")
        assertFalse(Files.exists(storage.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(installs.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertEquals(bBefore, snapshot(storage.resolve("workspace-b")))
        assertBRuns()

        // A package entry that is not a directory fails after the earlier trees are gone, and resumes the same way.
        project("workspace-c")
        Files.walk(storage.resolve("workspace-c")).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach(Files::delete)
        Files.write(storage.resolve("workspace-c"), "x".encodeToByteArray())
        try {
            delete("workspace-c")
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertFalse(Files.exists(workspaces.resolve("workspace-c"), NOFOLLOW_LINKS))
        Files.delete(storage.resolve("workspace-c"))
        delete("workspace-c")
        assertEquals(bBefore, snapshot(storage.resolve("workspace-b")))
        assertBRuns()
    }

    private fun assertBRuns() {
        calls.clear()
        assertEquals(true, run(plans(), context("workspace-b")).succeeded)
        assertEquals(storage.resolve("workspace-b/root"), calls.single().root)
    }

    @Test
    fun deletingIsIdempotentRejectsBadInputAndNeverCreatesRoots() {
        delete("workspace-a")
        delete("workspace-a")
        try {
            delete("../escape")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        listOf(workspaces, installs, storage).forEach { assertFalse(Files.exists(it, NOFOLLOW_LINKS)) }

        // A storage root that is not a directory is refused, not replaced.
        Files.write(storage, "file".encodeToByteArray())
        try {
            delete("workspace-a")
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertTrue(Files.isRegularFile(storage, NOFOLLOW_LINKS))
    }

    @Test
    fun aLinkAsTheProjectEntryIsRefusedAndNotFollowed() {
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.write(outside.resolve("keep.txt"), "outside".encodeToByteArray())
        Files.createDirectories(storage)
        Files.createSymbolicLink(storage.resolve("workspace-a"), outside)
        try {
            delete("workspace-a")
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertEquals("outside", Files.readString(outside.resolve("keep.txt")))
    }
}
