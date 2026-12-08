package dev.lusalhi.lumynoid.userland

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
 * An update to the shared package environment (9.9) deletes the per-project package roots and apt state an older version kept
 * in `package-plans/<id>/`, without moving them anywhere, and changes nothing else.
 */
class LegacyPackageRootsCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private val files: Path get() = folder.root.toPath().resolve("files")
    private val plans: Path get() = files.resolve("package-plans")

    private fun write(path: String, text: String = path) {
        val file = files.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, text.encodeToByteArray())
    }

    private fun snapshot(root: Path = files): Map<String, String> = Files.walk(root).use { stream ->
        stream.toList().associate { path ->
            root.relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path, NOFOLLOW_LINKS) -> "dir"
                else -> Files.readString(path)
            }
        }
    }

    /** Everything the cleanup must leave byte-identical: workspaces, plans, the shared environment and the other roots. */
    private fun keep() {
        write("workspaces/workspace-a/notes.txt")
        write("workspaces/workspace-a/root/not-a-package-root.txt")
        write("workspaces/workspace-a/apt/also-user-files.txt")
        write("workspaces/workspace-b/main.py")
        write("package-plans/workspace-a/plan.json")
        write("package-plans/workspace-b/plan.json")
        write("package-plans/workspace-b/.package-123.tmp")
        write("package-env/root/usr/bin/jq")
        write("package-env/root/.lumynoid-package-root")
        write("package-env/apt/lists/Packages")
        write("userland-glibc/debian-trixie-minbase-20261121-r1/usr/bin/cat")
        write("coding-installs/workspace-a/digest/index.js")
        write("root/top-level-root-is-not-touched.txt")
    }

    /** What a version before 9.9 left beside the plans, including directories the guest made unreadable. */
    private fun legacy() {
        write("package-plans/workspace-a/root/usr/bin/python3")
        write("package-plans/workspace-a/root/usr/lib/locked/deeper/lib.so")
        write("package-plans/workspace-a/root.old/etc/passwd")
        write("package-plans/workspace-a/.stage-abc/var/x")
        write("package-plans/workspace-a/apt/lists/Packages")
        write("package-plans/workspace-b/apt/cache/archives/jq_1.7.1-6_arm64.deb")
        write("package-plans/workspace-c/root/usr/bin/jq")
        val locked = plans.resolve("workspace-a/root/usr/lib/locked")
        Files.setPosixFilePermissions(locked.resolve("deeper"), emptySet())
        Files.setPosixFilePermissions(locked, emptySet())
    }

    @Test
    fun runningTheCleanupTwiceRemovesOnlyTheOldRootsAndAptStateAndKeepsEverythingElse() {
        keep()
        val expected = snapshot()
        val workspaces = snapshot(files.resolve("workspaces"))
        legacy()

        removeLegacyPackageRoots(files)
        // A plan folder emptied of its old root stays: deleting folders is the project delete's job.
        assertEquals(expected + mapOf("package-plans/workspace-c" to "dir"), snapshot())
        removeLegacyPackageRoots(files)
        assertEquals(expected + mapOf("package-plans/workspace-c" to "dir"), snapshot())
        assertEquals(workspaces, snapshot(files.resolve("workspaces")))
        for (name in listOf("root", "root.old", ".stage-abc", "apt")) {
            assertFalse(name, Files.exists(plans.resolve("workspace-a").resolve(name), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun withoutAPlanFolderItIsANoOpThatCreatesNothing() {
        write("workspaces/workspace-a/notes.txt")
        val expected = snapshot()
        removeLegacyPackageRoots(files)
        removeLegacyPackageRoots(files)
        assertEquals(expected, snapshot())
        assertFalse(Files.exists(plans, NOFOLLOW_LINKS))
        assertFalse(Files.exists(files.resolve("package-env"), NOFOLLOW_LINKS))
    }

    @Test
    fun linksAreDeletedOrSkippedAndNeverFollowed() {
        keep()
        write("outside/root/usr/bin/precious")
        write("outside/workspace/root/usr/bin/precious")
        val outside = snapshot(files.resolve("outside"))
        // A link named like an old root is removed as a link; a link standing for a whole plan folder is skipped.
        Files.createSymbolicLink(plans.resolve("workspace-a/root"), files.resolve("outside/root"))
        Files.createSymbolicLink(plans.resolve("linked-workspace"), files.resolve("outside/workspace"))
        Files.createSymbolicLink(plans.resolve("workspace-b/apt"), files.resolve("package-env"))

        removeLegacyPackageRoots(files)

        assertFalse(Files.exists(plans.resolve("workspace-a/root"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(plans.resolve("workspace-b/apt"), NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(plans.resolve("linked-workspace")))
        assertEquals(outside, snapshot(files.resolve("outside")))
        assertEquals("package-env/root/usr/bin/jq", Files.readString(files.resolve("package-env/root/usr/bin/jq")))
    }

    @Test
    fun aPlanFolderThatIsNotADirectoryIsReportedAndKept() {
        write("package-plans", "not a directory")
        try {
            removeLegacyPackageRoots(files)
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertEquals("not a directory", Files.readString(plans))
    }

    @Test
    fun anUnreadablePlanFolderIsReportedAfterTheOtherFoldersAndTheNextStartFinishesIt() {
        keep()
        legacy()
        val unreadable = plans.resolve("workspace-a")
        Files.setPosixFilePermissions(unreadable, emptySet())
        try {
            val failure = runCatching { removeLegacyPackageRoots(files) }.exceptionOrNull()
            // A privileged runner ignores directory permissions; there is nothing to prove then.
            if (failure == null) return
            assertTrue(failure.toString(), failure is IOException)
            assertFalse(Files.exists(plans.resolve("workspace-b/apt"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(plans.resolve("workspace-c/root"), NOFOLLOW_LINKS))
        } finally {
            Files.setPosixFilePermissions(unreadable, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        removeLegacyPackageRoots(files)
        assertFalse(Files.exists(plans.resolve("workspace-a/root"), NOFOLLOW_LINKS))
        assertEquals("package-plans/workspace-a/plan.json", Files.readString(plans.resolve("workspace-a/plan.json")))
    }

    @Test
    fun aFailedDeleteIsReportedAfterTheOtherFoldersAndTheNextStartFinishesIt() {
        keep()
        legacy()
        // workspace-a's old root cannot be removed while its plan folder is read-only; the other folders still are cleaned.
        val blocked = plans.resolve("workspace-a").toFile()
        if (!blocked.setWritable(false)) return // A platform without POSIX permissions.
        try {
            val failure = runCatching { removeLegacyPackageRoots(files) }.exceptionOrNull()
            // A privileged runner ignores directory permissions; there is nothing to prove then.
            if (failure == null) return
            assertTrue(failure.toString(), failure is IOException)
            assertTrue(Files.exists(plans.resolve("workspace-a/root"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(plans.resolve("workspace-b/apt"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(plans.resolve("workspace-c/root"), NOFOLLOW_LINKS))
        } finally {
            blocked.setWritable(true)
        }
        removeLegacyPackageRoots(files)
        assertFalse(Files.exists(plans.resolve("workspace-a/root"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(plans.resolve("workspace-a/apt"), NOFOLLOW_LINKS))
        assertEquals("package-plans/workspace-a/plan.json", Files.readString(plans.resolve("workspace-a/plan.json")))
        assertEquals("workspaces/workspace-a/notes.txt", Files.readString(files.resolve("workspaces/workspace-a/notes.txt")))
    }
}
