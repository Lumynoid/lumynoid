package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFile
import dev.lusalhi.lumynoid.core.SkillFileRead
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.SkillPlanInstall
import dev.lusalhi.lumynoid.core.SkillPluginOrigin
import dev.lusalhi.lumynoid.core.SkillPluginPart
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
import kotlin.test.assertNotNull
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

    // --- install plans (6.14)

    private val plans get() = root.resolve("skill-plans")
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private val githubSource = "https://github.com/example/skills/tree/$commit/alpha"

    @Test fun aStagedPlanReadsBackAndInstallsExactlyItsDigestFromTheStagedFiles() = runTest {
        val alpha = artifact("alpha", "first", mapOf("scripts/run.py" to "print(1)\n"))
        val plan = store().stage("chat-1", alpha, githubSource, commit)
        assertEquals(alpha.digest, plan.digest)
        assertEquals("alpha", plan.skill)
        assertEquals("1.0", plan.version)
        assertEquals(githubSource, plan.source)
        assertEquals(commit, plan.commit)
        assertNull(plan.localDocumentName)
        val directory = plans.resolve("chat-1")
        assertEquals(setOf("plan.json", alpha.digest), directory.list()!!.toSet())
        assertContentEquals(alpha.manifest.serialized(), directory.resolve("${alpha.digest}/manifest.json").readBytes())

        // A reopened store reads the same plan; nothing is installed until installPlan.
        val reopened = store()
        assertEquals(alpha.manifest.entries, reopened.plan("chat-1")?.manifest?.entries)
        assertTrue(reopened.active().isEmpty())
        assertEquals(SkillPlanInstall.INSTALLED, reopened.installPlan("chat-1", alpha.digest))
        val skill = reopened.active().single()
        assertEquals(alpha.digest, skill.digest)
        assertEquals(githubSource, skill.installSource)
        assertNull(reopened.plan("chat-1"))
        assertFalse(directory.exists())
    }

    @Test fun aNewPlanReplacesTheOldOneAndAnotherConversationNeverSeesIt() = runTest {
        val first = artifact("alpha", "first")
        val second = artifact("alpha", "second")
        val store = store()
        store.stage("chat-1", first, githubSource, commit)
        store.stage("chat-1", second, SkillArtifact.LOCAL_SOURCE)
        assertEquals(second.digest, store.plan("chat-1")?.digest)
        assertEquals(setOf("plan.json", second.digest), plans.resolve("chat-1").list()!!.toSet())
        assertNull(store.plan("chat-1")?.commit)

        // The plan belongs to chat-1: another conversation has none and cannot install its digest.
        assertNull(store.plan("chat-2"))
        assertEquals(SkillPlanInstall.PLAN_CHANGED, store.installPlan("chat-2", second.digest))
        assertEquals(SkillPlanInstall.PLAN_CHANGED, store.installPlan("chat-1", first.digest))
        assertTrue(store.active().isEmpty())
        assertNull(store.plan("../chat-1"))
        assertFailsWith<IllegalArgumentException> { store.stage("../x", first, githubSource) }
    }

    @Test fun aChangedPlanFileOrStagedFileIsRefusedAndNothingIsInstalled() = runTest {
        val alpha = artifact("alpha", "first", mapOf("references/guide.md" to "guide\n"))
        val store = store()
        store.stage("chat-1", alpha, githubSource, commit)
        val pointer = plans.resolve("chat-1/plan.json")
        val original = pointer.readText()

        // plan.json now names another source: the card no longer matches, and an unknown digest has no plan.
        pointer.writeText(original.replace(githubSource, "https://github.com/other/skills/tree/$commit/alpha"))
        assertEquals("https://github.com/other/skills/tree/$commit/alpha", store.plan("chat-1")?.source)
        pointer.writeText(original.replace(alpha.digest, "f".repeat(64)))
        assertNull(store.plan("chat-1"))
        assertEquals(SkillPlanInstall.PLAN_CHANGED, store.installPlan("chat-1", alpha.digest))

        // A staged file edited after the check fails the install.
        pointer.writeText(original)
        assertEquals(alpha.digest, store.plan("chat-1")?.digest)
        plans.resolve("chat-1/${alpha.digest}/files/references/guide.md").writeText("changed\n")
        assertEquals(SkillPlanInstall.PLAN_CHANGED, store.installPlan("chat-1", alpha.digest))
        assertTrue(store.active().isEmpty())
        assertFalse(folders.resolve("alpha").exists())
    }

    // --- marketplace plugin origin (6.15)

    @Test fun aPlanKeepsItsMarketplacePluginOriginAndAMalformedOriginIsDroppedWithoutLosingThePlan() = runTest {
        val alpha = artifact("alpha", "first")
        val origin = SkillPluginOrigin("acme-market", "docs", listOf(SkillPluginPart.AGENTS, SkillPluginPart.HOOKS))
        val store = store()
        assertEquals(origin, store.stage("chat-1", alpha, githubSource, commit, origin).plugin)
        val pointer = plans.resolve("chat-1/plan.json")
        val original = Json.parseToJsonElement(pointer.readText()) as JsonObject
        assertEquals(1, (original["format"] as JsonPrimitive).content.toInt())
        assertEquals(
            Json.parseToJsonElement("""{"marketplace":"acme-market","name":"docs","skipped":["agents","hooks"]}"""),
            original["plugin"],
        )
        assertEquals(origin, store().plan("chat-1")?.plugin)

        // Each malformed plugin object reads as no origin; the plan itself still reads, with the same digest and source.
        val malformed = listOf(
            "\"plugin\"",
            """{"marketplace":"acme-market","name":"docs"}""",
            """{"marketplace":"acme-market","name":"docs","skipped":["agents"],"extra":1}""",
            """{"marketplace":1,"name":"docs","skipped":[]}""",
            """{"marketplace":"${"m".repeat(129)}","name":"docs","skipped":[]}""",
            """{"marketplace":"acme\u0007","name":"docs","skipped":[]}""",
            """{"marketplace":"acme-market","name":"","skipped":[]}""",
            """{"marketplace":"acme-market","name":"docs","skipped":["commands","teleport"]}""",
            """{"marketplace":"acme-market","name":"docs","skipped":["hooks","hooks"]}""",
            """{"marketplace":"acme-market","name":"docs","skipped":"hooks"}""",
        )
        for (value in malformed) {
            pointer.writeText(JsonObject(original + ("plugin" to Json.parseToJsonElement(value))).toString())
            val plan = assertNotNull(store.plan("chat-1"), value)
            assertNull(plan.plugin, value)
            assertEquals(alpha.digest, plan.digest)
            assertEquals(githubSource, plan.source)
        }

        // A plan.json from 6.14, with no plugin object, still reads.
        pointer.writeText(JsonObject(original - "plugin").toString())
        assertNull(assertNotNull(store.plan("chat-1")).plugin)
        assertEquals(SkillPlanInstall.INSTALLED, store.installPlan("chat-1", alpha.digest))
        assertEquals(alpha.digest, store.active().single().digest)

        // Staging without an origin writes no plugin field.
        store.stage("chat-2", artifact("beta", "second"), githubSource, commit)
        assertFalse("plugin" in (Json.parseToJsonElement(plans.resolve("chat-2/plan.json").readText()) as JsonObject))
    }

    @Test fun plansAreDeletedWithTheirConversationAndSweptWhenTheConversationIsGone() = runTest {
        val store = store()
        store.stage("chat-1", artifact("alpha", "first"), githubSource, commit)
        store.stage("chat-2", artifact("beta", "second"), SkillArtifact.LOCAL_SOURCE)
        store.stage("chat-3", artifact("gamma", "third"), SkillArtifact.LOCAL_SOURCE)
        store.deletePlan("chat-1")
        assertNull(store.plan("chat-1"))
        assertFalse(plans.resolve("chat-1").exists())
        store.sweepPlans { setOf("chat-2") }
        assertEquals(listOf("chat-2"), plans.list()!!.toList())
        assertEquals("beta", store.plan("chat-2")?.skill)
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
