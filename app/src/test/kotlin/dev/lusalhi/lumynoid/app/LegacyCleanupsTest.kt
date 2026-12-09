package dev.lusalhi.lumynoid.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class LegacyCleanupsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun theSkillRuntimeStepDeletesItsLeftoversAndKeepsInstalledSkills() = runBlocking {
        val files = folder.newFolder("files")
        val cache = folder.newFolder("cache")
        files.resolve("installed-skills").mkdirs()
        val catalog = files.resolve("installed-skills/alpha.json").apply { writeText("{}") }
        files.resolve("skill-runtime/npm-cache").mkdirs()
        files.resolve("skill-runtime/npm-cache/entry").writeText("npm")
        val snapshot = cache.resolve("skill-123.snapshot").apply { writeText("archive") }
        val other = cache.resolve("export.txt").apply { writeText("keep") }
        val ran = mutableListOf<String>()
        val warned = mutableListOf<String>()

        val step = legacySkillRuntimeCleanup(files, cache)
        assertEquals("LegacySkillRuntimeCleanup", step.first)
        runLegacyCleanups(listOf("LegacyNodeCleanup" to { ran += "node" }, step)) { tag, _ -> warned += tag }

        assertEquals(listOf("node"), ran)
        assertEquals(emptyList<String>(), warned)
        assertFalse(files.resolve("skill-runtime").exists())
        assertFalse(snapshot.exists())
        assertEquals("{}", catalog.readText())
        assertEquals("keep", other.readText())
        // The next start finds nothing to do.
        runLegacyCleanups(listOf(step)) { tag, _ -> warned += tag }
        assertEquals(emptyList<String>(), warned)
    }

    @Test
    fun aFailingSkillRuntimeStepIsLoggedUnderItsTagAndRetriedAtTheNextStart() = runBlocking {
        val files = folder.newFolder("files")
        val cache = folder.newFolder("cache")
        files.resolve("skill-runtime/locked").mkdirs()
        files.resolve("skill-runtime/locked/entry").writeText("npm")
        val warned = mutableListOf<Pair<String, Exception>>()
        val step = legacySkillRuntimeCleanup(files, cache)
        // The runtime folder cannot go while its parent is read-only.
        if (!files.setWritable(false)) return@runBlocking
        try {
            runLegacyCleanups(listOf(step)) { tag, e -> warned += tag to e }
        } finally {
            files.setWritable(true)
        }
        // A privileged runner ignores directory permissions: then the step must have finished the delete.
        if (warned.isEmpty()) {
            assertFalse(files.resolve("skill-runtime").exists())
            return@runBlocking
        }
        assertEquals("LegacySkillRuntimeCleanup", warned.single().first)
        assertTrue(warned.single().second is IOException)
        assertTrue(Files.isDirectory(files.resolve("skill-runtime").toPath()))

        runLegacyCleanups(listOf(step)) { tag, e -> warned += tag to e }
        assertEquals(1, warned.size)
        assertFalse(files.resolve("skill-runtime").exists())
    }

    @Test
    fun aFailingStepIsLoggedUnderItsTagAndTheOthersStillRunInOrder() = runBlocking {
        val ran = mutableListOf<String>()
        val warned = mutableListOf<Pair<String, Exception>>()
        val failure = IOException("busy")
        runLegacyCleanups(
            listOf(
                "LegacyRootfsCleanup" to { ran += "rootfs" },
                "LegacyPackageRootCleanup" to {
                    ran += "package-roots"
                    throw failure
                },
                "LegacyNodeCleanup" to { ran += "node" },
            ),
        ) { tag, e -> warned += tag to e }
        assertEquals(listOf("rootfs", "package-roots", "node"), ran)
        assertEquals(listOf("LegacyPackageRootCleanup" to failure), warned)
    }

    @Test
    fun cancellationIsNotSwallowed() = runBlocking {
        val ran = mutableListOf<String>()
        val warned = mutableListOf<String>()
        val thrown = runCatching {
            runLegacyCleanups(
                listOf(
                    "LegacyRootfsCleanup" to { throw CancellationException("stopped") },
                    "LegacyNodeCleanup" to { ran += "node" },
                ),
            ) { tag, _ -> warned += tag }
        }.exceptionOrNull()
        assertTrue(thrown.toString(), thrown is CancellationException)
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<String>(), warned)
    }
}
