package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.WorkspaceScope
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
 * One package environment for every project (AD-28): `package-env` is kept across restarts, chats, projects and project
 * deletion, while `package-plans/<workspaceId>` holds only that workspace's pending plan and goes with the project. These tests
 * use the production storage layout and the production delete path ([UserlandRuntime.deleteWorkspace]); the data layer's own
 * test proves that deleting one chat of a project does not call it.
 */
class PackageLifecycleTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val installs: Path get() = base.resolve("coding-installs")
    private val storage: Path get() = base.resolve("package-plans")
    private val environment: Path get() = base.resolve("package-env")
    private val sharedRoot: Path get() = environment.resolve("root")

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private class Call(val argv: List<String>, val root: Path, val workspaceId: String?)

    private val calls = mutableListOf<Call>()

    /** A new object over the same storage stands for an app restart; no apt and no download may happen. */
    private fun plans(): PackagePlans = PackagePlans(
        WorkspaceDirectories(workspaces, storage, base.resolve("chat-workspaces")),
        environment,
        GlibcEnvironment(
            RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { error("no download") }, UserlandProcesses(Path.of("/nonexistent"))),
            "https://example.invalid/x",
        ),
        { _, _, _, _, _ -> error("apt must not run") },
        { it },
        PackageRunGuest { context, argv, _, root, _, _, _ ->
            calls += Call(argv, root, context.workspaceId)
            ProcessResult.Exited(0, "ran\n")
        },
    )

    /** What an install leaves: the shared root with its marker, and its `/tmp`. */
    private fun installShared() {
        Files.createDirectories(sharedRoot.resolve("tmp"))
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        Files.createDirectories(sharedRoot.resolve("usr/bin"))
        Files.write(sharedRoot.resolve("usr/bin/jq"), "jq".encodeToByteArray())
    }

    /**
     * A project's workspace files and its pending plan. With [legacy], the plan folder also holds what a version before 9.9
     * left there (its own root, a backup, a stage and apt state, plus a pre-9.11 npm install), with directories the guest
     * left locked.
     */
    private fun project(workspace: String, legacy: Boolean = false) {
        val directory = Files.createDirectories(storage.resolve(workspace))
        Files.createDirectories(workspaces.resolve(workspace))
        Files.write(workspaces.resolve(workspace).resolve("job.py"), "print(1)\n".encodeToByteArray())
        Files.write(directory.resolve("plan.json"), "plan-$workspace".encodeToByteArray())
        if (legacy) {
            val locked = directory.resolve("root/usr/lib/locked")
            val deeper = Files.createDirectories(locked.resolve("deeper"))
            Files.write(deeper.resolve("libx.so"), "so".encodeToByteArray())
            Files.write(locked.resolve("libz.so"), "so".encodeToByteArray())
            Files.createDirectories(directory.resolve("root.old/etc"))
            Files.write(directory.resolve("root.old/etc/passwd"), "old".encodeToByteArray())
            Files.createDirectories(directory.resolve("${PackagePlans.STAGE_PREFIX}1/var"))
            Files.write(directory.resolve("${PackagePlans.STAGE_PREFIX}1/var/x"), "stage".encodeToByteArray())
            Files.createDirectories(directory.resolve("apt/lists/partial"))
            Files.write(directory.resolve("apt/lists/Packages"), "apt-$workspace".encodeToByteArray())
            Files.createDirectories(installs.resolve(workspace).resolve("pinned"))
            Files.write(installs.resolve(workspace).resolve("pinned/index.js"), "install".encodeToByteArray())
            // Directories the guest left without owner access, deepest first so each chmod stays reachable.
            listOf(deeper, locked).forEach { Files.setPosixFilePermissions(it, emptySet()) }
        }
    }

    private fun context(workspace: String, conversation: String = "chat-1") =
        ToolContext("task", conversation, WorkspaceScope.Project(workspace, "project-$workspace"))

    private fun run(plans: PackagePlans, context: ToolContext): ToolOutcome = runBlocking {
        plans.tools(context).single { it.name == "shell_package_run" }.execute(
            buildJsonObject {
                put("program", "jq")
                put("args", JsonArray(listOf(JsonPrimitive("--version"))))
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
        runCatching { forceDeleteTree(storage) }
        runCatching { forceDeleteTree(environment) }
    }

    // --- every project uses the one environment

    @Test
    fun anotherProjectRunsFromTheSharedRootWithItsOwnWorkspace() {
        installShared()
        project("workspace-a")
        project("workspace-b")
        val plans = plans()
        assertEquals(true, run(plans, context("workspace-a")).succeeded)
        assertEquals(true, run(plans, context("workspace-b")).succeeded)
        assertEquals(listOf(sharedRoot, sharedRoot), calls.map { it.root })
        assertEquals(listOf("workspace-a", "workspace-b"), calls.map { it.workspaceId })
        // No project has a root of its own: the plan folders hold only their plans.
        assertEquals(setOf("plan.json"), Files.list(storage.resolve("workspace-a")).use { it.map { p -> p.fileName.toString() }.toList().toSet() })
        assertEquals(setOf("plan.json"), Files.list(storage.resolve("workspace-b")).use { it.map { p -> p.fileName.toString() }.toList().toSet() })
    }

    @Test
    fun aRestartedAppFindsTheSharedRootAndEveryProjectRunsThereWithoutAptOrDownload() {
        installShared()
        project("workspace-a")
        project("workspace-b")
        assertEquals(true, run(plans(), context("workspace-a")).succeeded)
        val restarted = plans()
        assertEquals(true, run(restarted, context("workspace-a")).succeeded)
        assertEquals(true, run(restarted, context("workspace-b")).succeeded)
        assertEquals(listOf(sharedRoot, sharedRoot, sharedRoot), calls.map { it.root })
        assertEquals(sharedRoot, runBlocking { restarted.installedRoot() })
    }

    @Test
    fun anotherChatOfTheSameProjectUsesTheSameRoot() {
        installShared()
        project("workspace-a")
        val plans = plans()
        run(plans, context("workspace-a", "chat-1"))
        run(plans, context("workspace-a", "chat-2"))
        assertEquals(2, calls.size)
        assertEquals(setOf(sharedRoot), calls.map { it.root }.toSet())
    }

    @Test
    fun withNothingInstalledAProjectFailsInsteadOfFallingBackToTheBaseRootfs() {
        project("workspace-b")
        // The base rootfs is really usable, so a fallback regression would run in it.
        val baseRootfs = Files.createDirectories(base.resolve("userland-glibc").resolve(spec.version))
        Files.write(baseRootfs.resolve(".lumynoid-rootfs-sha256"), spec.sha256.encodeToByteArray())
        assertTrue(RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))).locate() != null)
        val outcome = run(plans(), context("workspace-b"))
        assertEquals(false, outcome.succeeded)
        assertEquals(PackageRunTool.NO_ROOT, outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(environment, NOFOLLOW_LINKS))
    }

    // --- deleting a project

    @Test
    fun deletingAProjectRemovesItsPlanAndWorkspaceEvenWithLockedLegacyRootsAndKeepsTheSharedEnvironment() {
        installShared()
        project("workspace-a", legacy = true)
        project("workspace-b")
        val outside = Files.createDirectories(files.root.toPath().resolve("outside"))
        Files.write(outside.resolve("keep.txt"), "outside".encodeToByteArray())
        Files.createSymbolicLink(storage.resolve("workspace-a/root/usr/escape"), outside)
        Files.createSymbolicLink(storage.resolve("workspace-a/apt/escape-file"), outside.resolve("keep.txt"))
        Files.createSymbolicLink(storage.resolve("workspace-a/env-link"), environment)
        val before = listOf(storage.resolve("workspace-b"), workspaces.resolve("workspace-b"), environment).map(::snapshot)
        val outsideBefore = snapshot(outside)

        delete("workspace-a")

        assertFalse(Files.exists(storage.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(workspaces.resolve("workspace-a"), NOFOLLOW_LINKS))
        // Since 9.11 a project delete never touches the old npm installs; the startup cleanup removes them all.
        assertEquals("install", Files.readString(installs.resolve("workspace-a/pinned/index.js")))
        assertEquals(outsideBefore, snapshot(outside))
        assertEquals(before, listOf(storage.resolve("workspace-b"), workspaces.resolve("workspace-b"), environment).map(::snapshot))
        // B still runs from the shared root.
        assertEquals(true, run(plans(), context("workspace-b")).succeeded)
        assertEquals(sharedRoot, calls.single().root)
    }

    @Test
    fun aFailedCleanupStopsAtTheFirstFailureAndTheNextCallFinishesIt() {
        installShared()
        project("workspace-a", legacy = true)
        project("workspace-b")
        val blocker = workspaces.resolve("workspace-a")
        // The project's workspace entry is not a directory: the first tree fails, nothing after it is touched.
        Files.walk(blocker).use { it.sorted(Comparator.reverseOrder()).toList() }.forEach(Files::delete)
        Files.write(blocker, "not a directory".encodeToByteArray())
        val kept = listOf(storage.resolve("workspace-b"), environment).map(::snapshot)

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
        assertTrue(Files.isDirectory(installs.resolve("workspace-a"), NOFOLLOW_LINKS))
        assertEquals(kept, listOf(storage.resolve("workspace-b"), environment).map(::snapshot))
        assertBRuns()

        // A plan entry that is not a directory fails after the earlier trees are gone, and resumes the same way.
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
        assertEquals(kept, listOf(storage.resolve("workspace-b"), environment).map(::snapshot))
        assertBRuns()
    }

    private fun assertBRuns() {
        calls.clear()
        assertEquals(true, run(plans(), context("workspace-b")).succeeded)
        assertEquals(sharedRoot, calls.single().root)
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
        listOf(workspaces, installs, storage, environment).forEach { assertFalse(Files.exists(it, NOFOLLOW_LINKS)) }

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
