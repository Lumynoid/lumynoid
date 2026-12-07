package dev.lusalhi.lumynoid.userland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** An update removes the retired rootfs folder `files/userland`, once, and nothing else. */
class LegacyRootfsCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private val files: Path get() = folder.root.toPath().resolve("files")

    private fun write(path: String, text: String = path) {
        val file = files.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, text.encodeToByteArray())
    }

    private fun snapshot(): Map<String, String> = Files.walk(files).use { stream ->
        stream.toList().associate { path ->
            files.relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path) -> "dir"
                else -> Files.readString(path)
            }
        }
    }

    private fun keep() {
        write("userland-glibc/debian-trixie-minbase-20261121-r1/usr/bin/cat")
        write("userland-glibc/debian-trixie-minbase-20261121-r1/.lumynoid-rootfs-sha256")
        write("userland-node/22.23.5/bin/node")
        write("workspaces/workspace/notes.txt")
        write("coding-installs/workspace/digest/index.js")
        write("package-plans/workspace/root/usr/bin/python3")
        write("userland-keep.txt")
    }

    @Test
    fun theRetiredFolderGoesWithoutOwnerAccessDirectoriesAndNothingElseChanges() {
        keep()
        val expected = snapshot()
        write("userland/old-version-r1/usr/bin/busybox")
        write("userland/old-version-r1/usr/lib/locked/deeper/lib.so")
        write("userland/.install-abandoned/partial")
        // A guest can leave directories nobody can list or empty; the cleanup still finishes.
        val locked = files.resolve("userland/old-version-r1/usr/lib/locked")
        Files.setPosixFilePermissions(locked.resolve("deeper"), emptySet())
        Files.setPosixFilePermissions(locked, emptySet())

        removeLegacyRootfs(files)

        assertFalse(Files.exists(files.resolve("userland"), NOFOLLOW_LINKS))
        assertEquals(expected, snapshot())
    }

    @Test
    fun runningItAgainOrWithoutTheFolderIsANoOpThatCreatesNothing() {
        keep()
        val expected = snapshot()
        removeLegacyRootfs(files)
        removeLegacyRootfs(files)
        assertEquals(expected, snapshot())
        assertFalse(Files.exists(files.resolve("userland"), NOFOLLOW_LINKS))
    }

    @Test
    fun aLinkAtTheRetiredPathIsRemovedAndItsTargetIsLeftAlone() {
        keep()
        write("elsewhere/precious.txt")
        Files.createSymbolicLink(files.resolve("userland"), files.resolve("elsewhere"))
        removeLegacyRootfs(files)
        assertFalse(Files.exists(files.resolve("userland"), NOFOLLOW_LINKS))
        assertEquals("elsewhere/precious.txt", Files.readString(files.resolve("elsewhere/precious.txt")))
    }

    @Test
    fun aFailedDeleteIsReportedAndTheNextStartFinishesIt() {
        keep()
        write("userland/old/a.txt")
        write("userland/old/sub/b.txt")
        // The folder itself cannot be removed while its parent is read-only; its contents can.
        val parent = files.toFile()
        if (!parent.setWritable(false)) return // A platform without POSIX permissions.
        try {
            val failure = runCatching { removeLegacyRootfs(files) }.exceptionOrNull()
            // A privileged runner ignores directory permissions; there is nothing to prove then.
            if (failure == null) return
            assertTrue(failure is java.io.IOException)
            assertTrue(Files.exists(files.resolve("userland"), NOFOLLOW_LINKS))
        } finally {
            parent.setWritable(true)
        }
        removeLegacyRootfs(files)
        assertFalse(Files.exists(files.resolve("userland"), NOFOLLOW_LINKS))
        assertEquals("workspaces/workspace/notes.txt", Files.readString(files.resolve("workspaces/workspace/notes.txt")))
    }
}
