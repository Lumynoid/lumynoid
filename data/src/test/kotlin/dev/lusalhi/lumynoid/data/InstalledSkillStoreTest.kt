package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    @Test fun replacingPackageArchivePublishesTheExactApprovedRevision() = runTest {
        val root = files.newFolder()
        val priorBytes = npmArchive(js = "module.exports = 'prior'")
        val selectedBytes = npmArchive(js = "module.exports = 'new'")
        val prior = SkillArtifact.fromNpmArchive(priorBytes)
        val selected = SkillArtifact.fromNpmArchive(selectedBytes)
        val selectedPackage = assertNotNull(selected.npmPackage)
        assertEquals(prior.sha256, selected.sha256)
        assertNotEquals(assertNotNull(prior.npmPackage).sha256, selectedPackage.sha256)

        val store = InstalledSkillStore(root)
        store.install(prior)
        val failingStore = InstalledSkillStore(root) { staged -> Files.delete(staged) }
        assertFailsWith<NoSuchFileException> { failingStore.install(selected) }
        val retained = assertNotNull(InstalledSkillStore(root).active().single().npmPackage)
        assertContentEquals(priorBytes, retained.openArchive().use { it.readBytes() })

        store.install(selected)
        val reopened = InstalledSkillStore(root).active().single()
        val npmPackage = assertNotNull(reopened.npmPackage)
        assertEquals(selected.document, reopened.document)
        assertEquals(selected.sha256, reopened.sha256)
        assertEquals("@tools/alpha", npmPackage.packageName)
        assertEquals(selectedPackage.sha256, npmPackage.sha256)
        assertContentEquals(selectedBytes, npmPackage.openArchive().use { it.readBytes() })
        val record = Json.parseToJsonElement(root.resolve("alpha.json").readText()) as JsonObject
        assertEquals(setOf("id", "version", "sha256", "package"), record.keys)

        store.install(artifact("alpha", "2.0", "instructions only"))
        assertNull(InstalledSkillStore(root).active().single().npmPackage)
        assertEquals(listOf("alpha.json"), root.list()?.toList())
    }

    @Test fun failedPublicationSyncRestoresThePreviouslyApprovedArchiveAndSource() = runTest {
        val root = files.newFolder()
        val archive = npmArchive()
        val prior = SkillArtifact.fromNpmArchive(archive).withInstallApproval("https://downloads.example/prior.tgz")
        InstalledSkillStore(root).install(prior)

        val replacement = SkillArtifact.fromNpmArchive(npmArchive(js = "module.exports = 'replacement'"))
            .withInstallApproval(SkillArtifact.LOCAL_SOURCE, "replacement.tgz")
        val error = "Catalog directory sync failed"
        var rejected = false
        val store = InstalledSkillStore(root, beforeSyncDirectory = { directory ->
            if (directory == root.toPath() && !rejected) {
                rejected = true
                throw IOException(error)
            }
        })
        assertEquals(error, assertFailsWith<IOException> { store.install(replacement) }.message)

        val restored = InstalledSkillStore(root).active().single()
        assertContentEquals(archive, assertNotNull(restored.npmPackage).openArchive().use { it.readBytes() })
        assertEquals(prior.installSource, restored.installSource)
        assertNull(restored.localDocumentName)
        assertEquals(listOf("alpha.json"), root.list()?.toList())
    }

    @Test fun installApprovalRecordsOnlyTheSourceAndLocalName() = runTest {
        val root = files.newFolder()
        // Old `lumynoid.offlineCommands` metadata in an archive is plain data now.
        val artifact = SkillArtifact.fromNpmArchive(npmArchive(manifest = npmManifest(
            """"bin":"index.cjs","lumynoid":{"offlineCommands":[["status"]]}""",
        )))
        InstalledSkillStore(root).install(artifact)
        assertNull(InstalledSkillStore(root).active().single().installSource)

        val source = "https://downloads.example/archive.tgz"
        InstalledSkillStore(root).install(artifact.withInstallApproval(source))
        val approved = InstalledSkillStore(root).active().single()
        assertEquals(source, approved.installSource)
        assertNull(approved.localDocumentName)
        val record = Json.parseToJsonElement(root.resolve("alpha.json").readText()) as JsonObject
        assertEquals(buildJsonObject { put("source", source) }, record["installApproval"])

        InstalledSkillStore(root).install(artifact.withInstallApproval(SkillArtifact.LOCAL_SOURCE, "archive.tgz"))
        assertEquals("archive.tgz", InstalledSkillStore(root).active().single().localDocumentName)
    }

    @Test fun legacyCliRecordWithACommandGrantStillLoadsAndTheGrantIsDropped() = runTest {
        val root = files.newFolder()
        val legacy = legacyCliRecord()
        val grant = ((legacy["installApproval"] as JsonObject)["offlineCommands"] as kotlinx.serialization.json.JsonArray)
        assertTrue(grant.isNotEmpty())
        val legacyCli = legacy["cli"] as JsonObject
        root.resolve("alpha.json").writeBytes(legacyCliRecordBytes())

        val loaded = InstalledSkillStore(root).active().single()
        assertEquals("alpha", loaded.id)
        assertEquals(legacy["version"], JsonPrimitive(loaded.version))
        assertEquals(legacy["sha256"], JsonPrimitive(loaded.sha256))
        assertEquals("Approved instructions", loaded.instructions)
        val npmPackage = assertNotNull(loaded.npmPackage)
        assertEquals(legacyCli["sha256"], JsonPrimitive(npmPackage.sha256))
        assertEquals("@tools/alpha", npmPackage.packageName)
        // The stored archive bytes are kept for the 6.13 folder migration.
        val bytes = npmPackage.openArchive().use { it.readBytes() }
        assertEquals(sha256(bytes), npmPackage.sha256)
        assertContentEquals(Base64.getDecoder().decode((legacyCli["archive"] as JsonPrimitive).content), bytes)
        assertEquals(SkillArtifact.LOCAL_SOURCE, loaded.installSource)
        assertEquals("alpha-1.0.0.tgz", loaded.localDocumentName)

        // Writing it again uses the new key and carries no grant.
        InstalledSkillStore(root).install(loaded)
        val rewritten = Json.parseToJsonElement(root.resolve("alpha.json").readText()) as JsonObject
        assertEquals(legacyCli, rewritten["package"])
        assertNull(rewritten["cli"])
        assertEquals(
            buildJsonObject { put("source", SkillArtifact.LOCAL_SOURCE); put("localDocumentName", "alpha-1.0.0.tgz") },
            rewritten["installApproval"],
        )
        assertEquals(npmPackage.sha256, InstalledSkillStore(root).active().single().npmPackage?.sha256)
    }

    @Test fun tamperedLegacyCliRecordIsSkippedAndOtherSkillsStillLoad() = runTest {
        val root = files.newFolder()
        InstalledSkillStore(root).install(artifact("unrelated", "1.0", "keep this revision"))
        val legacy = legacyCliRecord()
        val cli = legacy["cli"] as JsonObject
        val swapped = npmArchive(js = "module.exports = 'unapproved'")
        for (tampered in listOf(
            // The archive changed under its recorded hash.
            JsonObject(cli + ("archive" to JsonPrimitive(Base64.getEncoder().encodeToString(swapped)))),
            // The recorded hash changed under the archive.
            JsonObject(cli + ("sha256" to JsonPrimitive("0".repeat(64)))),
        )) {
            root.resolve("alpha.json").writeText(JsonObject(legacy + ("cli" to tampered)).toString())
            assertEquals(listOf("unrelated"), InstalledSkillStore(root).active().map { it.id })
        }
        // A record that names both keys is ambiguous, not a choice between them.
        root.resolve("alpha.json").writeText(JsonObject(legacy + ("package" to cli)).toString())
        assertEquals(listOf("unrelated"), InstalledSkillStore(root).active().map { it.id })
        // A malformed legacy grant is ignored like a valid one.
        val approval = JsonObject(legacy["installApproval"] as JsonObject + ("offlineCommands" to JsonPrimitive("x")))
        root.resolve("alpha.json").writeText(JsonObject(legacy + ("installApproval" to approval)).toString())
        assertEquals(listOf("alpha", "unrelated"), InstalledSkillStore(root).active().map { it.id })
    }

    @Test fun corruptOrNoLongerAdmissibleArchivesAreExcludedOnReopen() = runTest {
        val root = files.newFolder()
        val store = InstalledSkillStore(root)
        val original = npmArchive()
        store.install(SkillArtifact.fromNpmArchive(original))
        store.install(artifact("unrelated", "1.0", "keep this revision"))
        val file = root.resolve("alpha.json")
        val record = Json.parseToJsonElement(file.readText()) as JsonObject
        val stored = record["package"] as JsonObject

        val swapped = npmArchive(js = "module.exports = 'unapproved'")
        val truncated = original.copyOf(original.size - 3)
        val nowRejected = npmArchive(manifest = npmManifest(""""main":"index.cjs"""", version = "1.0.1"))
        for ((bytes, expectedDigest) in listOf(
            swapped to stored.getValue("sha256"),
            truncated to JsonPrimitive(sha256(truncated)),
            nowRejected to JsonPrimitive(sha256(nowRejected)),
        )) {
            val tampered = JsonObject(stored + mapOf(
                "sha256" to expectedDigest,
                "archive" to JsonPrimitive(Base64.getEncoder().encodeToString(bytes)),
            ))
            file.writeText(JsonObject(record + ("package" to tampered)).toString())
            assertEquals(listOf("unrelated"), InstalledSkillStore(root).active().map { it.id })
        }
        file.writeText(JsonObject(record - "package").toString())
        assertEquals(listOf("unrelated"), InstalledSkillStore(root).active().map { it.id })
    }

    @Test fun npmAdmissionRejectsUnsafeTarMembers() {
        for (member in listOf(
            TarMember("package/../escape.cjs"),
            TarMember("package/nested//index.cjs"),
            TarMember("package/index.cjs"),
            TarMember("package/index.cjs/child"),
            TarMember("package/link.cjs", type = '2', linkTo = "index.cjs"),
            TarMember("package/hard.cjs", type = '1', linkTo = "package/index.cjs"),
            TarMember("package/addon.node"),
            TarMember("package/big.dat", contents = ByteArray(2 * 1024 * 1024 + 1)),
        )) {
            assertFailsWith<IllegalArgumentException>(member.path) {
                SkillArtifact.fromNpmArchive(npmArchive(extraMembers = listOf(member)))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            SkillArtifact.fromNpmArchive(npmArchive() + byteArrayOf(1))
        }
    }

    @Test fun npmAdmissionCapsTotalExpandedBytes() {
        val payload = ByteArray(2 * 1024 * 1024)
        val validMember = TarMember("package/payload", contents = payload)
        val smallTree = SkillArtifact.fromNpmArchive(npmArchive(extraMembers = listOf(validMember)))
        assertEquals("@tools/alpha", smallTree.npmPackage?.packageName)

        val members = List(4) { validMember.copy(path = "package/payload-$it") }
        assertFailsWith<IllegalArgumentException> {
            SkillArtifact.fromNpmArchive(npmArchive(extraMembers = members))
        }
    }

    @Test fun npmAdmissionNeedsOnlyANameAndAMatchingVersion() {
        // npm is a packaging format now: no entrypoint, dependency or script rules (6.12).
        for (manifest in listOf(
            """{"name":"@tools/alpha","version":"1.0.0"}""",
            npmManifest(""""scripts":{"install":"exit 97"}"""),
            npmManifest(""""main":"missing.cjs""""),
            npmManifest(""""bin":{"first":"index.cjs","second":"index.cjs"}"""),
            npmManifest(""""main":"index.cjs","dependencies":{"foreign":"https://example.test/foreign.tgz"}"""),
            npmManifest(""""peerDependencies":{"foreign":"*"},"workspaces":["a"],"gypfile":true"""),
        )) {
            assertEquals("@tools/alpha", SkillArtifact.fromNpmArchive(npmArchive(manifest = manifest)).npmPackage?.packageName, manifest)
        }
        for (manifest in listOf(
            npmManifest(""""main":"index.cjs"""", version = "1.0.1"),
            """{"version":"1.0.0"}""",
            """{"name":"Not Valid","version":"1.0.0"}""",
            """["not an object"]""",
        )) {
            assertFailsWith<IllegalArgumentException>(manifest) {
                SkillArtifact.fromNpmArchive(npmArchive(manifest = manifest))
            }
        }
    }

    @Test fun npmAdmissionNeverLeaksTheArchiveBuffer() {
        val selected = npmArchive()
        val original = selected.copyOf()
        val npmPackage = assertNotNull(SkillArtifact.fromNpmArchive(selected).npmPackage)
        assertEquals("@tools/alpha", npmPackage.packageName)
        assertEquals(sha256(original), npmPackage.sha256)

        selected.fill(0)
        npmPackage.openArchive().use { input ->
            input.transferTo(object : OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    bytes.fill(0, offset, offset + length)
                }
            })
        }
        assertContentEquals(original, npmPackage.openArchive().use { it.readBytes() })
    }

    /** The pre-6.12 store's own output, captured at baseline: a JS `bin` and an approved `[["status"]]` grant. */
    private fun legacyCliRecordBytes(): ByteArray =
        assertNotNull(javaClass.getResourceAsStream("/legacy-skill/alpha-cli-grant.json")).use { it.readBytes() }

    private fun legacyCliRecord(): JsonObject =
        Json.parseToJsonElement(legacyCliRecordBytes().decodeToString()) as JsonObject

    private data class TarMember(
        val path: String,
        val contents: ByteArray = byteArrayOf(),
        val type: Char = '0',
        val linkTo: String = "",
    )

    private fun npmManifest(fields: String, version: String = "1.0.0") =
        """{"name":"@tools/alpha","version":"$version",$fields}"""

    private fun npmArchive(
        js: String = "module.exports = 'approved'",
        manifest: String = npmManifest(""""main":"index.cjs","scripts":{"install":"exit 97"}"""),
        extraMembers: List<TarMember> = emptyList(),
    ): ByteArray {
        val members = listOf(
            TarMember("package/", type = '5'),
            TarMember("package/SKILL.md", artifact("alpha", "1.0.0", "Approved instructions").document.encodeToByteArray()),
            TarMember("package/package.json", manifest.encodeToByteArray()),
            TarMember("package/index.cjs", js.encodeToByteArray()),
        ) + extraMembers
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { output ->
            for (member in members) {
                val header = ByteArray(512)
                fun field(offset: Int, value: String) { value.encodeToByteArray().copyInto(header, offset) }
                field(0, member.path)
                field(100, "0000644")
                field(108, "0000000")
                field(116, "0000000")
                field(124, member.contents.size.toString(8).padStart(11, '0'))
                field(136, "00000000000")
                field(148, "        ")
                field(156, member.type.toString())
                field(157, member.linkTo)
                field(257, "ustar\u000000")
                field(148, header.sumOf { it.toInt() and 0xff }.toString(8).padStart(6, '0') + "\u0000 ")
                output.write(header)
                output.write(member.contents)
                output.write(ByteArray((512 - member.contents.size % 512) % 512))
            }
            output.write(ByteArray(1024))
        }
        return bytes.toByteArray()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun artifact(id: String, version: String, instructions: String) =
        SkillArtifact.fromDocument("---\r\nname: $id\r\nmetadata:\r\n  version: $version\r\n---\r\n$instructions")
}
