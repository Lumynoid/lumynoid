package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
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

    private fun artifact(id: String, version: String, instructions: String) =
        SkillArtifact.fromDocument("---\r\nname: $id\r\nmetadata:\r\n  version: $version\r\n---\r\n$instructions")
}
