package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFile
import dev.lusalhi.lumynoid.core.SkillFileRead
import dev.lusalhi.lumynoid.core.SkillFolder
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InstalledSkillStoreTest {
    @get:Rule val files = TemporaryFolder()

    private val root by lazy { files.newFolder() }
    private val records get() = root.resolve("installed-skills")
    private val folders get() = root.resolve("skills")

    private fun store(beforeSyncDirectory: (java.nio.file.Path) -> Unit = {}, beforePublish: (java.nio.file.Path) -> Unit = {}) =
        InstalledSkillStore(records, folders, beforeSyncDirectory, beforePublish)

    @Test fun anApprovedFolderIsStoredAsAnImmutableCopyAndSurvivesReopen() = runTest {
        val alpha = artifact("alpha", "first", mapOf("scripts/run.py" to "print(1)\n", "references/guide.md" to "guide\n"))
            .withInstallApproval(SkillArtifact.LOCAL_SOURCE, "alpha.zip")
        store().install(alpha)

        val revision = folders.resolve("alpha/${alpha.digest}")
        assertEquals(listOf(alpha.digest), folders.resolve("alpha").list()?.toList())
        assertEquals(
            listOf("files/SKILL.md", "files/references/guide.md", "files/scripts/run.py", "manifest.json"),
            revision.walkTopDown().filter { it.isFile }.map { it.relativeTo(revision).invariantSeparatorsPath }.sorted().toList(),
        )
        assertContentEquals(alpha.manifest.serialized(), revision.resolve("manifest.json").readBytes())
        val record = Json.parseToJsonElement(records.resolve("alpha.json").readText()) as JsonObject
        assertEquals(
            buildJsonObject {
                put("format", 2)
                put("id", "alpha")
                put("digest", alpha.digest)
                put("installApproval", buildJsonObject { put("source", SkillArtifact.LOCAL_SOURCE); put("localDocumentName", "alpha.zip") })
            },
            record,
        )

        val reopened = store()
        val skill = reopened.active().single()
        assertEquals("alpha", skill.id)
        assertEquals("first", skill.description)
        assertEquals("1.0", skill.version)
        assertEquals(alpha.digest, skill.digest)
        assertEquals(alpha.manifest.entries, skill.manifest.entries)
        assertEquals(SkillArtifact.LOCAL_SOURCE, skill.installSource)
        assertEquals("alpha.zip", skill.localDocumentName)
        assertEquals("guide\n", (reopened.read("alpha", "references/guide.md") as SkillFileRead.Found).bytes.decodeToString())
        assertEquals(SkillFileRead.NotListed, reopened.read("alpha", "manifest.json"))
        assertEquals(SkillFileRead.NotListed, reopened.read("alpha", "../manifest.json"))
        assertEquals(SkillFileRead.NotListed, reopened.read("alpha", "../alpha.json"))
        assertEquals(SkillFileRead.SkillNotInstalled, reopened.read("beta", "SKILL.md"))
        assertEquals(SkillFileRead.SkillNotInstalled, reopened.read("../x", "SKILL.md"))
        val snapshot = reopened.installed().single()
        assertEquals(alpha.digest, snapshot.manifest.digest)
        assertEquals("print(1)\n", snapshot.open("scripts/run.py").use { it.readBytes() }.decodeToString())
        assertFailsWith<IllegalArgumentException> { snapshot.open("manifest.json") }
        assertFailsWith<IllegalArgumentException> { snapshot.open("../manifest.json") }
    }

    @Test fun aSkillMayShipItsOwnManifestJson() = runTest {
        val own = """{"name":"alpha","files":["not the store's"]}"""
        val alpha = artifact("alpha", "first", mapOf("manifest.json" to own))
        store().install(alpha)
        val revision = folders.resolve("alpha/${alpha.digest}")
        assertContentEquals(alpha.manifest.serialized(), revision.resolve("manifest.json").readBytes())
        assertEquals(own, revision.resolve("files/manifest.json").readText())
        val reopened = store()
        assertEquals(alpha.digest, reopened.active().single().digest)
        assertEquals(own, (reopened.read("alpha", "manifest.json") as SkillFileRead.Found).bytes.decodeToString())
        assertEquals(own, reopened.installed().single().open("manifest.json").use { it.readBytes() }.decodeToString())
    }

    @Test fun reinstallingTheSameRevisionKeepsItsFolderAndANewRevisionReplacesTheOld() = runTest {
        val first = artifact("alpha", "first")
        val second = artifact("alpha", "second")
        store().install(first)
        val marker = folders.resolve("alpha/${first.digest}/files/SKILL.md").lastModified()
        store().install(first)
        assertEquals(marker, folders.resolve("alpha/${first.digest}/files/SKILL.md").lastModified())
        assertEquals(first.digest, store().active().single().digest)

        store().install(second)
        assertEquals(second.digest, store().active().single().digest)
        assertEquals(listOf(second.digest), folders.resolve("alpha").list()?.toList())
    }

    @Test fun aFailedPublishKeepsTheExactPriorRevision() = runTest {
        val prior = artifact("alpha", "prior")
        store().install(prior)
        assertFailsWith<NoSuchFileException> {
            store(beforePublish = { staged -> Files.delete(staged) }).install(artifact("alpha", "replacement"))
        }
        assertEquals(prior.digest, store().active().single().digest)
        assertEquals(listOf(prior.digest), folders.resolve("alpha").list()?.toList())
        assertEquals(listOf("alpha.json"), records.list()?.toList())

        // The record directory's sync fails after the swap: the prior record is restored.
        var rejected = false
        val error = assertFailsWith<IOException> {
            store(beforeSyncDirectory = { directory ->
                if (directory == records.toPath() && !rejected) {
                    rejected = true
                    throw IOException("Catalog directory sync failed")
                }
            }).install(artifact("alpha", "replacement").withInstallApproval("https://downloads.example/alpha.zip"))
        }
        assertTrue(rejected)
        assertEquals("Catalog directory sync failed", error.message)
        val restored = store().active().single()
        assertEquals(prior.digest, restored.digest)
        assertNull(restored.installSource)
        assertEquals(listOf(prior.digest), folders.resolve("alpha").list()?.toList())
    }

    @Test fun changedStoredFilesAreNeverServed() = runTest {
        val alpha = artifact("alpha", "first", mapOf("references/guide.md" to "original\n"))
        store().install(alpha)
        store().install(artifact("beta", "other"))
        val revision = folders.resolve("alpha/${alpha.digest}")

        revision.resolve("files/references/guide.md").writeText("changed\n")
        assertEquals(SkillFileRead.Corrupt, store().read("alpha", "references/guide.md"))
        assertEquals(listOf("alpha", "beta"), store().active().map { it.id })

        revision.resolve("files/SKILL.md").appendText("more")
        assertEquals(listOf("beta"), store().active().map { it.id })
        assertEquals(SkillFileRead.SkillNotInstalled, store().read("alpha", "SKILL.md"))
    }

    @Test fun aChangedManifestOrRecordDeactivatesTheSkill() = runTest {
        val alpha = artifact("alpha", "first")
        store().install(alpha)
        store().install(artifact("beta", "other"))
        val manifest = folders.resolve("alpha/${alpha.digest}/manifest.json")
        val original = manifest.readBytes()
        manifest.writeText(original.decodeToString().replace("\"executable\":false", "\"executable\":true"))
        assertEquals(listOf("beta"), store().active().map { it.id })
        manifest.writeBytes(original)
        assertEquals(listOf("alpha", "beta"), store().active().map { it.id })

        val record = records.resolve("alpha.json")
        record.writeText(record.readText().replace("\"id\":\"alpha\"", "\"id\":\"beta\""))
        assertEquals(listOf("beta"), store().active().map { it.id })
    }

    @Test fun recordSymlinksAreNotFollowedAndAnUnreadableCatalogIsAnError() = runTest {
        val other = files.newFolder()
        InstalledSkillStore(other.resolve("records"), other.resolve("skills")).install(artifact("alpha", "outside"))
        records.mkdirs()
        Files.createSymbolicLink(records.resolve("alpha.json").toPath(), other.resolve("records/alpha.json").toPath())
        assertTrue(store().active().isEmpty())

        val blocked = files.newFile()
        assertFailsWith<IOException> { InstalledSkillStore(blocked, folders).active() }
    }

    @Test fun removeDeletesTheRecordAndFolderAndIsSafeToRetry() = runTest {
        store().install(artifact("alpha", "first"))
        store().install(artifact("beta", "other"))
        val store = store()
        store.remove("alpha")
        assertEquals(listOf("beta"), store.active().map { it.id })
        assertFalse(records.resolve("alpha.json").exists())
        assertFalse(folders.resolve("alpha").exists())
        assertEquals(listOf("beta"), store.installed().map { it.id })
        assertEquals(SkillFileRead.SkillNotInstalled, store.read("alpha", "SKILL.md"))
        store.remove("alpha")
        store.remove("never-installed")
        store.remove("../beta")
        assertEquals(listOf("beta"), store().active().map { it.id })

        // Once the record is gone the skill is removed, even when its folder cannot be deleted now; the next start sweeps it.
        val delta = artifact("delta", "fourth")
        store().install(delta)
        val locked = folders.resolve("delta/${delta.digest}/files").toPath()
        Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("---------"))
        try {
            store.remove("delta")
            assertFalse(records.resolve("delta.json").exists())
            assertEquals(listOf("beta"), store.active().map { it.id })
        } finally {
            Files.setPosixFilePermissions(locked, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(listOf("beta"), store().active().map { it.id })
        assertFalse(folders.resolve("delta").exists())

        // A removal interrupted after the record went leaves a folder that the next start sweeps.
        val gamma = artifact("gamma", "third")
        store().install(gamma)
        records.resolve("gamma.json").delete()
        assertTrue(folders.resolve("gamma").exists())
        assertEquals(listOf("beta"), store().active().map { it.id })
        assertFalse(folders.resolve("gamma").exists())
    }

    @Test fun foldersNoRecordNamesAreSweptAtStart() = runTest {
        val alpha = artifact("alpha", "first")
        store().install(alpha)
        File(folders, "alpha/${"0".repeat(64)}").mkdirs()
        File(folders, "alpha/.stage-123/SKILL.md").apply { parentFile.mkdirs(); writeText("half written") }
        File(folders, "ghost/${"1".repeat(64)}/SKILL.md").apply { parentFile.mkdirs(); writeText("orphan") }
        File(folders, "stray.txt").writeText("x")

        assertEquals(listOf("alpha"), store().active().map { it.id })
        assertEquals(listOf("alpha"), folders.list()?.toList())
        assertEquals(listOf(alpha.digest), folders.resolve("alpha").list()?.toList())
    }

    @Test fun recordsFromBefore613MigrateOnceWithoutDownloadAndStayActive() = runTest {
        records.mkdirs()
        for (name in listOf("alpha-cli-grant", "beta-package", "gamma-document")) {
            records.resolve(name.substringBefore('-') + ".json").writeBytes(legacy(name))
        }
        val migrated = store().active()
        assertEquals(listOf("alpha", "beta", "gamma"), migrated.map { it.id })

        val alpha = migrated[0]
        assertEquals("1.0.0", alpha.version)
        assertEquals("@tools/alpha", alpha.packageName)
        assertEquals(SkillArtifact.LOCAL_SOURCE, alpha.installSource)
        assertEquals("alpha-1.0.0.tgz", alpha.localDocumentName)
        assertEquals(legacyJson("alpha-cli-grant").string("sha256"), alpha.manifest.entry("SKILL.md")?.sha256)
        // The old archive's other files come along; `package/` is dropped.
        assertTrue(alpha.manifest.entries.any { it.path == "package.json" })

        val beta = migrated[1]
        assertEquals("@tools/beta", beta.packageName)
        assertEquals("beta-1.0.0.tgz", beta.localDocumentName)
        assertEquals(listOf("SKILL.md", "package.json", "scripts/hello.py"), beta.manifest.entries.map { it.path })
        assertEquals(true, beta.manifest.entry("scripts/hello.py")?.executable)
        assertEquals(legacyJson("beta-package").string("sha256"), beta.manifest.entry("SKILL.md")?.sha256)

        val gamma = migrated[2]
        assertEquals("2.1", gamma.version)
        assertNull(gamma.description)
        assertEquals(SkillArtifact.BUNDLED_SOURCE, gamma.installSource)
        assertEquals(listOf("SKILL.md"), gamma.manifest.entries.map { it.path })
        assertEquals(
            legacyJson("gamma-document").string("document"),
            (store().read("gamma", "SKILL.md") as SkillFileRead.Found).bytes.decodeToString(),
        )

        // Every record is now format 2 and carries no old command grant; a second start changes nothing.
        val rewritten = listOf("alpha", "beta", "gamma").associateWith { records.resolve("$it.json").readText() }
        for ((id, text) in rewritten) {
            val record = Json.parseToJsonElement(text) as JsonObject
            assertEquals(JsonPrimitive(2), record["format"], id)
            assertEquals(setOf("format", "id", "digest", "installApproval"), record.keys - "packageName", id)
            assertTrue("offlineCommands" !in text, id)
        }
        assertEquals(migrated.map { it.digest }, store().active().map { it.digest })
        assertEquals(rewritten, listOf("alpha", "beta", "gamma").associateWith { records.resolve("$it.json").readText() })
    }

    @Test fun aRecordThatCannotMigrateIsKeptForTheNextStart() = runTest {
        store().install(artifact("unrelated", "keep"))
        val legacy = legacyJson("alpha-cli-grant")
        val cli = legacy["cli"] as JsonObject
        val recordFile = records.resolve("alpha.json")
        for (tampered in listOf(
            JsonObject(legacy + ("cli" to JsonObject(cli + ("sha256" to JsonPrimitive("0".repeat(64)))))),
            JsonObject(legacy + ("sha256" to JsonPrimitive("0".repeat(64)))),
            JsonObject(legacy + ("package" to cli)),
            JsonObject(legacy + ("id" to JsonPrimitive("other"))),
        )) {
            recordFile.writeText(tampered.toString())
            assertEquals(listOf("unrelated"), store().active().map { it.id })
            assertEquals(tampered.toString(), recordFile.readText())
        }

        // A storage failure during migration leaves the old record; the next start migrates it.
        recordFile.writeBytes(legacy("alpha-cli-grant"))
        assertEquals(listOf("unrelated"), store(beforePublish = { throw IOException("disk full") }).active().map { it.id })
        assertContentEquals(legacy("alpha-cli-grant"), recordFile.readBytes())
        assertEquals(listOf("alpha", "unrelated"), store().active().map { it.id })
    }

    @Test fun anOldDocumentOverTheFormerInstructionCapNowMigrates() = runTest {
        // 6.3 excluded documents over 4,096 characters; the folder model has no such cap (AD-21).
        val document = "---\nname: legacy\nmetadata:\n  version: 1.0\n---\n" + "a".repeat(4_097)
        records.mkdirs()
        records.resolve("legacy.json").writeText(buildJsonObject {
            put("id", "legacy")
            put("version", "1.0")
            put("document", document)
            put("sha256", MessageDigest.getInstance("SHA-256").digest(document.encodeToByteArray()).toHexString())
        }.toString())
        val legacy = store().active().single()
        assertEquals("legacy", legacy.id)
        assertNull(legacy.installSource)
    }

    @Test fun anOldArchiveNoLongerReadableStaysUnmigrated() = runTest {
        val legacy = legacyJson("beta-package")
        val stored = legacy["package"] as JsonObject
        val bytes = Base64.getDecoder().decode(stored.string("archive"))
        val truncated = bytes.copyOf(bytes.size - 3)
        val record = JsonObject(
            legacy + ("package" to JsonObject(stored + mapOf(
                "archive" to JsonPrimitive(Base64.getEncoder().encodeToString(truncated)),
                "sha256" to JsonPrimitive(MessageDigest.getInstance("SHA-256").digest(truncated).toHexString()),
            ))),
        ).toString()
        records.mkdirs()
        records.resolve("beta.json").writeText(record)
        assertTrue(store().active().isEmpty())
        assertEquals(record, records.resolve("beta.json").readText())
    }

    private fun legacy(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/legacy-skill/$name.json")) { name }.use { it.readBytes() }

    private fun legacyJson(name: String) = Json.parseToJsonElement(legacy(name).decodeToString()) as JsonObject

    private fun JsonObject.string(key: String) = (get(key) as JsonPrimitive).content

    private fun artifact(id: String, description: String, extra: Map<String, String> = emptyMap()): SkillArtifact {
        val document = "---\nname: $id\ndescription: $description\nmetadata:\n  version: 1.0\n---\nInstructions for $id.\n"
        return SkillArtifact.fromFolder(
            SkillFolder.of(
                listOf(SkillFile.of("SKILL.md", document.encodeToByteArray())) +
                    extra.map { (path, text) -> SkillFile.of(path, text.encodeToByteArray(), path.endsWith(".py")) },
            ),
        )
    }
}
