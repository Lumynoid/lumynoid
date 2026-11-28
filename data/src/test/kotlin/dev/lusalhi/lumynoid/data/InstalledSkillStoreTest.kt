package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InstalledSkillStoreTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun onlyActiveVerifiedRevisionsSurviveReopen() = runTest {
        val root = files.newFolder()
        val store = InstalledSkillStore(root)
        val old = artifact("alpha", "1.0", "old")
        val current = artifact("alpha", "2.0", "currently approved\r\n")
        val other = artifact("alpha-beta", "1.0", "another sample")
        assertTrue(store.active().isEmpty())
        store.install(other)
        store.install(old)
        store.install(current)

        val reopened = InstalledSkillStore(root)
        val verified = reopened.active()
        assertEquals(listOf("alpha", "alpha-beta"), verified.map { it.id })
        assertEquals(current.version, verified.first().version)
        assertEquals(current.document, verified.first().document)
        assertEquals(current.sha256, verified.first().sha256)
        assertEquals("currently approved\r\n", verified.first().instructions)

        val record = root.resolve("alpha.json")
        record.writeText(record.readText().replace("currently approved", "unapproved instructions"))
        assertEquals(listOf("alpha-beta"), reopened.active().map { it.id })
    }

    @Test fun failedStagedRenameLeavesExactPriorRevisionActive() = runTest {
        val root = files.root.resolve("catalog")
        val prior = artifact("alpha", "1.0", "prior approved instructions\r\n")
        InstalledSkillStore(root).install(prior)

        val store = InstalledSkillStore(root) { staged ->
            assertTrue(Files.deleteIfExists(staged))
        }
        assertFailsWith<NoSuchFileException> {
            store.install(artifact("alpha", "2.0", "replacement instructions"))
        }

        val reopened = InstalledSkillStore(root).active().single()
        assertEquals(prior.sha256, reopened.sha256)
        assertEquals(prior.version, reopened.version)
        assertEquals(prior.document, reopened.document)
        assertEquals(prior.instructions, reopened.instructions)
        assertEquals(listOf("alpha.json"), root.list()?.toList())
    }

    @Test fun catalogIoFailureDoesNotLookLikeAnEmptyCatalog() = runTest {
        val blockedRoot = files.newFile()
        assertFailsWith<IOException> { InstalledSkillStore(blockedRoot).active() }
    }

    @Test fun recordSymlinksAreNotFollowed() = runTest {
        val source = files.newFolder()
        val catalog = files.newFolder()
        InstalledSkillStore(source).install(artifact("alpha", "1.0", "outside catalog"))
        Files.createSymbolicLink(catalog.resolve("alpha.json").toPath(), source.resolve("alpha.json").toPath())

        assertTrue(InstalledSkillStore(catalog).active().isEmpty())
    }

    @Test fun oversizedLegacyRecordIsExcludedEvenWithItsOriginalDigest() = runTest {
        val root = files.newFolder()
        val store = InstalledSkillStore(root)
        store.install(artifact("approved", "1.0", "approved instructions"))
        val document = "---\nname: legacy\nmetadata:\n  version: 1.0\n---\n" + "a".repeat(4_097)
        val digest = MessageDigest.getInstance("SHA-256").digest(document.encodeToByteArray()).toHexString()
        root.resolve("legacy.json").writeText(buildJsonObject {
            put("id", "legacy")
            put("version", "1.0")
            put("document", document)
            put("sha256", digest)
        }.toString())

        assertEquals(listOf("approved"), InstalledSkillStore(root).active().map { it.id })
    }

    private fun artifact(id: String, version: String, instructions: String) =
        SkillArtifact.fromDocument("---\r\nname: $id\r\nmetadata:\r\n  version: $version\r\n---\r\n$instructions")
}
