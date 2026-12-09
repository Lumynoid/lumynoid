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
 * An update to 6.12 deletes what the isolated skill runtime left, `files/skill-runtime` and `cache/skill-*.snapshot`, and
 * nothing else: the installed-skill catalog (whose archives 6.13 migrates), other cache files and workspaces stay.
 */
class LegacySkillRuntimeCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private val files: Path get() = folder.root.toPath().resolve("files")
    private val cache: Path get() = folder.root.toPath().resolve("cache")

    private fun write(root: Path, path: String, text: String = path) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.write(file, text.encodeToByteArray())
    }

    private fun snapshot(): Map<String, String> = Files.walk(folder.root.toPath()).use { stream ->
        stream.toList().associate { path ->
            folder.root.toPath().relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path, NOFOLLOW_LINKS) -> "dir"
                else -> Files.readString(path)
            }
        }
    }

    /** Everything the cleanup must leave byte-identical. */
    private fun keep() {
        write(files, "installed-skills/alpha.json", """{"id":"alpha","cli":{"sha256":"x","archive":"y"}}""")
        write(files, "workspaces/workspace-a/skill-runtime/notes.txt")
        write(files, "package-env/root/usr/bin/node")
        write(files, "skill-runtime.txt")
        write(cache, "skill-.snapshot.keep")
        write(cache, "skills.snapshot")
        write(cache, "export/skill-1.snapshot")
        write(cache, "crash/report.txt")
    }

    /** What a version before 6.12 left, with a directory made unreadable. */
    private fun legacy() {
        write(files, "skill-runtime/npm-cache/entry")
        write(files, "skill-runtime/locked/deeper/file")
        write(cache, "skill-1234567890.snapshot")
        write(cache, "skill-.snapshot")
        val locked = files.resolve("skill-runtime/locked")
        Files.setPosixFilePermissions(locked.resolve("deeper"), emptySet())
        Files.setPosixFilePermissions(locked, emptySet())
    }

    private fun assertGone() {
        assertFalse(Files.exists(files.resolve(LEGACY_SKILL_RUNTIME_DIRECTORY), NOFOLLOW_LINKS))
        Files.list(cache).use { entries ->
            assertTrue(entries.toList().none { it.fileName.toString().let { name -> name.startsWith("skill-") && name.endsWith(".snapshot") } })
        }
    }

    @Test
    fun theRuntimeFolderAndSnapshotsGoAndEverythingElseStaysByteIdentical() {
        keep()
        val expected = snapshot()
        legacy()

        removeLegacySkillRuntime(files, cache)

        assertGone()
        assertEquals(expected, snapshot())
    }

    @Test
    fun runningItTwiceOrWithoutAnyLeftoversIsANoOpThatCreatesNothing() {
        removeLegacySkillRuntime(files, cache)
        assertFalse(Files.exists(files) || Files.exists(cache))

        keep()
        val expected = snapshot()
        removeLegacySkillRuntime(files, cache)
        assertEquals(expected, snapshot())

        legacy()
        removeLegacySkillRuntime(files, cache)
        removeLegacySkillRuntime(files, cache)
        assertEquals(expected, snapshot())
    }

    @Test
    fun linksAreRemovedAndTheirTargetsAreLeftAlone() {
        keep()
        write(folder.root.toPath(), "outside/runtime/bin/node")
        write(folder.root.toPath(), "outside/staged.bin")
        Files.createSymbolicLink(files.resolve(LEGACY_SKILL_RUNTIME_DIRECTORY), folder.root.toPath().resolve("outside/runtime"))
        Files.createSymbolicLink(cache.resolve("skill-link.snapshot"), folder.root.toPath().resolve("outside/staged.bin"))
        Files.createSymbolicLink(cache.resolve("skill-catalog.snapshot"), files.resolve("installed-skills"))
        val links = setOf("files/skill-runtime", "cache/skill-link.snapshot", "cache/skill-catalog.snapshot")
        val expected = snapshot() - links

        removeLegacySkillRuntime(files, cache)

        assertGone()
        assertEquals(expected, snapshot())
    }

    @Test
    fun aFailureIsReportedAfterEveryEntryWasTriedAndTheNextStartFinishesIt() {
        keep()
        legacy()
        // The runtime folder cannot be removed while its parent is read-only; the snapshots still can.
        val parent = files.toFile()
        if (!parent.setWritable(false)) return // A platform without POSIX permissions.
        try {
            val failure = runCatching { removeLegacySkillRuntime(files, cache) }.exceptionOrNull()
            // A privileged runner ignores directory permissions: then the delete must have finished.
            if (failure == null) {
                assertGone()
                return
            }
            assertTrue(failure.toString(), failure is IOException)
            val runtime = files.resolve(LEGACY_SKILL_RUNTIME_DIRECTORY)
            assertTrue(Files.isDirectory(runtime, NOFOLLOW_LINKS))
            assertEquals(0L, Files.list(runtime).use { it.count() })
            assertFalse(Files.exists(cache.resolve("skill-1234567890.snapshot")))
        } finally {
            parent.setWritable(true)
        }
        removeLegacySkillRuntime(files, cache)
        assertGone()
        assertTrue(Files.isRegularFile(files.resolve("installed-skills/alpha.json")))
    }
}
