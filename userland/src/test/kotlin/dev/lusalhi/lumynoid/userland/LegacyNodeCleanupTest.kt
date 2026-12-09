package dev.lusalhi.lumynoid.userland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * An update to 9.11 deletes the pinned Node download (`files/userland-node`) and the old per-workspace npm installs
 * (`files/coding-installs`), and nothing else: workspaces, the package environment, plans, the rootfs and installed skills
 * stay. The retired skill runtime's files have their own step ([LegacySkillRuntimeCleanupTest]).
 */
class LegacyNodeCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private val files: Path get() = folder.root.toPath().resolve("files")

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

    /** Everything the cleanup must leave byte-identical. */
    private fun keep() {
        write("workspaces/workspace-a/notes.txt")
        write("workspaces/workspace-a/node_modules/left-pad/index.js")
        write("workspaces/workspace-b/userland-node/not-the-legacy-folder.txt")
        write("package-env/root/usr/bin/node")
        write("package-env/root/.lumynoid-package-root")
        write("package-plans/workspace-a/plan.json")
        write("userland-glibc/debian-trixie-minbase-20261121-r1/usr/bin/cat")
        write("skills/baw/SKILL.md")
    }

    /** What a version before 9.11 left, with directories made read-only or unreadable by npm or tar. */
    private fun legacy() {
        write("userland-node/22.23.5/bin/node")
        write("userland-node/22.23.5/lib/node_modules/npm/locked/deeper/cli.js")
        write("userland-node/.install-abandoned/partial")
        write("coding-installs/workspace-a/f41a1abafd71/index.js")
        write("coding-installs/workspace-a/f41a1abafd71/readonly/package.json")
        write("coding-installs/workspace-b/.install-stage/package.json")
        val locked = files.resolve("userland-node/22.23.5/lib/node_modules/npm/locked")
        Files.setPosixFilePermissions(locked.resolve("deeper"), emptySet())
        Files.setPosixFilePermissions(locked, emptySet())
        Files.setPosixFilePermissions(
            files.resolve("coding-installs/workspace-a/f41a1abafd71/readonly"),
            java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"),
        )
    }

    private fun assertGone() {
        for (name in LEGACY_NODE_DIRECTORIES) assertFalse(name, Files.exists(files.resolve(name), NOFOLLOW_LINKS))
    }

    @Test
    fun bothFoldersGoWithLockedDirectoriesAndEverythingElseStaysByteIdentical() {
        keep()
        val expected = snapshot()
        val workspaces = snapshot(files.resolve("workspaces"))
        legacy()

        removeLegacyNodeAndInstalls(files)

        assertGone()
        assertEquals(expected, snapshot())
        assertEquals(workspaces, snapshot(files.resolve("workspaces")))
    }

    @Test
    fun runningItTwiceOrWithoutTheFoldersIsANoOpThatCreatesNothing() {
        keep()
        val expected = snapshot()
        removeLegacyNodeAndInstalls(files)
        removeLegacyNodeAndInstalls(files)
        assertEquals(expected, snapshot())
        assertGone()

        legacy()
        removeLegacyNodeAndInstalls(files)
        removeLegacyNodeAndInstalls(files)
        assertEquals(expected, snapshot())
    }

    @Test
    fun linksAtTheRetiredPathsAreRemovedAndTheirTargetsAreLeftAlone() {
        keep()
        write("outside/node/bin/node")
        write("outside/installs/workspace-a/index.js")
        val outside = snapshot(files.resolve("outside"))
        Files.createSymbolicLink(files.resolve("userland-node"), files.resolve("outside/node"))
        Files.createSymbolicLink(files.resolve("coding-installs"), files.resolve("workspaces"))
        val workspaces = snapshot(files.resolve("workspaces"))

        removeLegacyNodeAndInstalls(files)

        assertGone()
        assertEquals(outside, snapshot(files.resolve("outside")))
        assertEquals(workspaces, snapshot(files.resolve("workspaces")))
    }

    @Test
    fun aFailureIsReportedAfterBothFoldersWereTriedAndTheNextStartFinishesIt() {
        keep()
        legacy()
        // Neither folder can be removed while their parent is read-only; their contents can.
        val parent = files.toFile()
        if (!parent.setWritable(false)) return // A platform without POSIX permissions.
        try {
            val failure = runCatching { removeLegacyNodeAndInstalls(files) }.exceptionOrNull()
            // A privileged runner ignores directory permissions; there is nothing to prove then.
            if (failure == null) return
            assertTrue(failure.toString(), failure is IOException)
            // The first failure did not stop the second folder from being tried.
            assertEquals(1, failure!!.suppressed.size)
            for (name in LEGACY_NODE_DIRECTORIES) {
                val directory = files.resolve(name)
                assertTrue(name, Files.isDirectory(directory, NOFOLLOW_LINKS))
                assertEquals(name, 0L, Files.list(directory).use { it.count() })
            }
        } finally {
            parent.setWritable(true)
        }
        removeLegacyNodeAndInstalls(files)
        assertGone()
        assertEquals("workspaces/workspace-a/notes.txt", Files.readString(files.resolve("workspaces/workspace-a/notes.txt")))
    }
}
