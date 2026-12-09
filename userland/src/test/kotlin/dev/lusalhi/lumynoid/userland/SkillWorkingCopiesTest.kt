package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFile
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.SkillFolderSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class SkillWorkingCopiesTest {
    @get:Rule val files = TemporaryFolder()

    private val root: Path get() = files.root.toPath().resolve("cache/userland/skills")

    /** The immutable folder as the skill owner stores it on disk, so links and write-through would be visible. */
    private fun stored(artifact: SkillArtifact): Path {
        val folder = files.root.toPath().resolve("immutable/${artifact.id}")
        for (file in artifact.folder.files) {
            val target = folder.resolve(file.path)
            Files.createDirectories(target.parent)
            file.open().use { Files.copy(it, target) }
        }
        return folder
    }

    private fun diskPort(vararg artifacts: SkillArtifact): SkillFolderPort {
        val folders = artifacts.associate { it.id to stored(it) }
        return SkillFolderPort {
            artifacts.map { artifact ->
                SkillFolderSnapshot(artifact.id, artifact.manifest) { path -> Files.newInputStream(folders.getValue(artifact.id).resolve(path)) }
            }
        }
    }

    @Test
    fun eachSkillIsCopiedAsRealFilesWithItsExecutableBit() = runBlocking {
        val fixture = artifact("fixture", "scripts/hello.py" to "print('hi')\n", "references/guide.md" to "original\n")
        val copies = SkillWorkingCopies(root, diskPort(fixture, artifact("other")))
        val directory = copies.prepare("task-1")

        assertEquals(root.resolve("task-1"), directory)
        assertEquals(setOf("fixture", "other"), Files.list(directory).use { s -> s.map { it.fileName.toString() }.toList().toSet() })
        val script = directory.resolve("fixture/scripts/hello.py")
        assertEquals("print('hi')\n", Files.readString(script))
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(script)))
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("fixture/references/guide.md"))))
        for (file in listOf(script, directory.resolve("fixture/SKILL.md"))) {
            assertFalse(Files.isSymbolicLink(file))
            // Never a hard link into the immutable copy.
            assertEquals(1, Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS))
        }
    }

    @Test
    fun writesStayInTheTaskCopyAndTheNextRunStartsFresh() = runBlocking {
        val fixture = artifact("fixture", "references/guide.md" to "original\n")
        val copies = SkillWorkingCopies(root, diskPort(fixture))
        val first = copies.prepare("task-1")
        val guide = first.resolve("fixture/references/guide.md")
        Files.writeString(guide, "changed by a script\n")
        Files.writeString(first.resolve("fixture/new.txt"), "x")
        val immutable = files.root.toPath().resolve("immutable/fixture/references/guide.md")
        assertEquals("original\n", Files.readString(immutable))

        val again = copies.prepare("task-1")
        assertEquals("original\n", Files.readString(again.resolve("fixture/references/guide.md")))
        assertFalse(Files.exists(again.resolve("fixture/new.txt")))
        assertEquals("original\n", Files.readString(copies.prepare("task-2").resolve("fixture/references/guide.md")))
    }

    @Test
    fun releaseDeletesTheTaskCopyAndSweepDeletesEveryCopy() = runBlocking {
        val copies = SkillWorkingCopies(root, diskPort(artifact("fixture")))
        val one = copies.prepare("task-1")
        val two = copies.prepare("task-2")
        // A program may leave a folder it made read-only.
        Files.setPosixFilePermissions(one.resolve("fixture"), PosixFilePermissions.fromString("r-x------"))
        copies.release("task-1")
        assertFalse(Files.exists(one))
        assertTrue(Files.exists(two))
        copies.sweep()
        assertFalse(Files.exists(root))
        copies.release("never-prepared")
    }

    @Test
    fun aSkillWhoseStoredFileChangedIsLeftOutAndARemovedSkillIsGone() = runBlocking {
        val good = artifact("good")
        val bad = artifact("bad", "notes.md" to "approved\n")
        var installed = listOf(good, bad)
        val folders = installed.associate { it.id to stored(it) }
        Files.writeString(folders.getValue("bad").resolve("notes.md"), "tampered\n")
        val copies = SkillWorkingCopies(root, SkillFolderPort {
            installed.map { artifact ->
                SkillFolderSnapshot(artifact.id, artifact.manifest) { path -> Files.newInputStream(folders.getValue(artifact.id).resolve(path)) }
            }
        })
        val directory = copies.prepare("task-1")
        assertEquals(listOf("good"), Files.list(directory).use { s -> s.map { it.fileName.toString() }.toList() })

        installed = emptyList()
        assertEquals(0L, Files.list(copies.prepare("task-1")).use { it.count() })
    }

    @Test(expected = IllegalArgumentException::class)
    fun aTaskIdThatIsNotASafeFolderNameIsRefused() {
        SkillWorkingCopies(root, port()).release("../escape")
    }

    companion object {
        fun artifact(id: String, vararg extra: Pair<String, String>): SkillArtifact = SkillArtifact.fromFolder(
            SkillFolder.of(
                listOf(SkillFile.of("SKILL.md", "---\nname: $id\ndescription: Test skill.\n---\nBody.\n".encodeToByteArray())) +
                    extra.map { (path, text) -> SkillFile.of(path, text.encodeToByteArray(), path.endsWith(".py")) },
            ),
        )

        /** Serves the files from memory. */
        fun port(vararg artifacts: SkillArtifact) = SkillFolderPort {
            artifacts.map { artifact ->
                SkillFolderSnapshot(artifact.id, artifact.manifest) { path ->
                    ByteArrayInputStream(checkNotNull(artifact.folder.file(path)).open().use { it.readBytes() })
                }
            }
        }
    }
}
