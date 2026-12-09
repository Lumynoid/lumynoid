package dev.lusalhi.lumynoid.core

import dev.lusalhi.lumynoid.core.SkillFixtures.TarEntry
import dev.lusalhi.lumynoid.core.SkillFixtures.ZipEntry
import dev.lusalhi.lumynoid.core.SkillFixtures.npm
import dev.lusalhi.lumynoid.core.SkillFixtures.resource
import dev.lusalhi.lumynoid.core.SkillFixtures.tgz
import dev.lusalhi.lumynoid.core.SkillFixtures.zip
import dev.lusalhi.lumynoid.core.SkillFixtures.zipOf
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillFolderTest {
    private val skill = SkillFixtures.document("sample")

    private fun rejected(bytes: ByteArray) = assertFailsWith<SkillArchiveRejected> { SkillArtifact.fromArchive(bytes, "x.zip") }.reason

    @Test
    fun theSameFolderHasOneGoldenDigestAsZipSkillAndNpm() {
        val manifest = "{\"format\":1,\"files\":[" +
            "{\"path\":\"SKILL.md\",\"size\":313,\"sha256\":\"0e22d2d9b1ae7fdfe3b4f9eb7838b217290f4a54c69cc412d2a49853e1f175e3\",\"executable\":false}," +
            "{\"path\":\"package.json\",\"size\":52,\"sha256\":\"6bb6f5b387746af56e9fc055fed1d813b4f814be33a3313fea09781b62c91d50\",\"executable\":false}," +
            "{\"path\":\"references/guide.md\",\"size\":43,\"sha256\":\"5528cd08fb668c17308038f3c5ac593333f1d8bea32b7fb6a04c1750c8aa4030\",\"executable\":false}," +
            "{\"path\":\"scripts/hello.py\",\"size\":204,\"sha256\":\"32c6fb14a4e079d1546ed04991c67988f5095704ccf4bc43164fecc7d868fc8c\",\"executable\":true}]}"
        for (name in listOf("fixture.zip", "fixture.skill", "fixture.tgz")) {
            val artifact = SkillArtifact.fromArchive(resource(name), name)
            assertEquals(SkillFixtures.FIXTURE_DIGEST, artifact.digest, name)
            assertEquals(manifest, artifact.manifest.serialized().decodeToString(), name)
            assertEquals("fixture", artifact.id)
            assertEquals("Lumynoid 6.13 test skill: greets from a Python script and keeps a reference guide.", artifact.description)
            assertEquals("1.0.0", artifact.version)
            assertEquals(listOf(false, false, false, true), artifact.manifest.entries.map { it.executable })
            assertEquals(SkillArtifact.LOCAL_SOURCE, artifact.installSource)
            assertEquals(name, artifact.localDocumentName)
            assertEquals(if (name.endsWith(".tgz")) "lumynoid-skill-fixture" else null, artifact.packageName, name)
        }
    }

    @Test
    fun oneChangedByteIsANewDigest() {
        val changed = SkillArtifact.fromArchive(resource("fixture-changed.zip"), "fixture-changed.zip")
        assertEquals(SkillFixtures.FIXTURE_CHANGED_DIGEST, changed.digest)
        assertNotEquals(SkillFixtures.FIXTURE_DIGEST, changed.digest)
    }

    @Test
    fun unsafePhoneFixturesAreRejectedWithTheirReason() {
        assertEquals(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY, rejected(resource("symlink.zip")))
        assertEquals(SkillArchiveRejection.FOLDER_TOO_LARGE, rejected(resource("oversize.zip")))
    }

    @Test
    fun theDigestIgnoresArchiveOrderTimesAndCompressionButNotTheExecutableBit() {
        val a = SkillArtifact.fromArchive(zip(listOf(ZipEntry("b.txt", "b".encodeToByteArray()), ZipEntry("SKILL.md", skill.encodeToByteArray()))), null)
        val b = SkillArtifact.fromArchive(zip(listOf(ZipEntry("SKILL.md", skill.encodeToByteArray(), deflate = false), ZipEntry("b.txt", "b".encodeToByteArray()))), null)
        assertEquals(a.digest, b.digest)
        val executable = SkillArtifact.fromArchive(
            zip(listOf(ZipEntry("SKILL.md", skill.encodeToByteArray()), ZipEntry("b.txt", "b".encodeToByteArray(), mode = 0x81ED))), null,
        )
        assertNotEquals(a.digest, executable.digest)
        // Without Unix modes nothing is executable.
        val dos = SkillArtifact.fromArchive(
            zip(listOf(ZipEntry("SKILL.md", skill.encodeToByteArray(), mode = null), ZipEntry("b.txt", "b".encodeToByteArray(), mode = null))), null,
        )
        assertEquals(a.digest, dos.digest)
    }

    @Test
    fun cachesAndOsClutterAreDroppedBeforeTheTopFolderIsFound() {
        val clean = SkillArtifact.fromArchive(zipOf("tool/SKILL.md" to skill, "tool/run.py" to "print(1)"), null)
        val cluttered = SkillArtifact.fromArchive(
            zipOf(
                "tool/SKILL.md" to skill, "tool/run.py" to "print(1)",
                "__MACOSX/tool/._SKILL.md" to "fork", "tool/.DS_Store" to "x", "tool/__pycache__/run.cpython-312.pyc" to "c",
                "tool/old.pyc" to "c", "tool/node_modules/left-pad/index.js" to "x",
            ),
            null,
        )
        assertEquals(clean.digest, cluttered.digest)
        assertEquals(listOf("SKILL.md", "run.py"), cluttered.manifest.entries.map { it.path })
        // npm drops `package/` and keeps every other file of the package.
        val packaged = SkillArtifact.fromArchive(npm("SKILL.md" to skill, "node_modules/x/index.js" to "x", "lib/a.js" to "a"), null)
        assertEquals(listOf("SKILL.md", "lib/a.js", "package.json"), packaged.manifest.entries.map { it.path })
        assertEquals("@tools/sample", packaged.packageName)
    }

    @Test
    fun npmNeedsAValidPackageNameButNoMatchingVersion() {
        val other = SkillFixtures.document("sample", version = "9.9.9")
        assertEquals("@tools/sample", SkillArtifact.fromArchive(npm("SKILL.md" to other), null).packageName)
        assertEquals(
            SkillArchiveRejection.INVALID_PACKAGE_JSON,
            rejected(tgz(listOf(TarEntry("package/SKILL.md", skill.encodeToByteArray())))),
        )
        for (manifest in listOf("""{"version":"1.0.0"}""", """{"name":"Not Valid"}""", """["x"]""", "not json")) {
            val archive = tgz(listOf(TarEntry("package/SKILL.md", skill.encodeToByteArray()), TarEntry("package/package.json", manifest.encodeToByteArray())))
            assertEquals(SkillArchiveRejection.INVALID_PACKAGE_JSON, rejected(archive), manifest)
        }
        // A zip needs no package.json.
        assertNull(SkillArtifact.fromArchive(zipOf("SKILL.md" to skill), null).packageName)
    }

    @Test
    fun unsafeZipEntriesAreRejectedBeforeAnyCard() {
        val base = ZipEntry("SKILL.md", skill.encodeToByteArray())
        val cases = mapOf(
            listOf(base, ZipEntry("../x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("a/../../x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("/etc/x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("a//x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("a\\x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("./x", "x".encodeToByteArray())) to SkillArchiveRejection.UNSAFE_PATH,
            listOf(base, ZipEntry("SKILL.md", "dup".encodeToByteArray())) to SkillArchiveRejection.DUPLICATE_PATH,
            listOf(base, ZipEntry("a", "x".encodeToByteArray()), ZipEntry("a/b", "y".encodeToByteArray())) to SkillArchiveRejection.DUPLICATE_PATH,
            listOf(base, ZipEntry("link", "target".encodeToByteArray(), mode = 0xA1FF)) to SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY,
            listOf(base, ZipEntry("fifo", mode = 0x11A4)) to SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY,
            listOf(base, ZipEntry("x".repeat(256), "x".encodeToByteArray())) to SkillArchiveRejection.PATH_TOO_LONG,
            listOf(ZipEntry("README.md", "x".encodeToByteArray())) to SkillArchiveRejection.MISSING_SKILL_MD,
            listOf(ZipEntry("a/SKILL.md", skill.encodeToByteArray()), ZipEntry("b/SKILL.md", skill.encodeToByteArray())) to
                SkillArchiveRejection.MISSING_SKILL_MD,
            listOf(base.copyEncrypted()) to SkillArchiveRejection.CORRUPT_ARCHIVE,
        )
        for ((entries, reason) in cases) assertEquals(reason, rejected(zip(entries)), entries.joinToString { it.name.take(20) })
        // A name over 255 UTF-8 bytes fails on Android filesystems, so it is rejected before the card.
        assertEquals(SkillArchiveRejection.PATH_TOO_LONG, rejected(zip(listOf(base, ZipEntry("é".repeat(128), "x".encodeToByteArray())))))
        assertEquals(SkillArchiveRejection.PATH_TOO_LONG, rejected(zip(listOf(base, ZipEntry("é".repeat(128) + "/a.txt", "x".encodeToByteArray())))))
        assertEquals(1, SkillArtifact.fromArchive(zip(listOf(base, ZipEntry("é".repeat(127), "x".encodeToByteArray()))), null).manifest.entries.size - 1)
        assertFalse(SkillManifest.isCanonicalPath("é".repeat(128)))
        // A path of exactly 255 characters is fine.
        assertEquals(1, SkillArtifact.fromArchive(zip(listOf(base, ZipEntry("x".repeat(255), "x".encodeToByteArray()))), null).manifest.entries.count { it.path.length == 255 })
    }

    private fun ZipEntry.copyEncrypted() = ZipEntry(name, data, mode, deflate, declaredSize, flags = flags or 1)

    @Test
    fun limitsCountInflatedBytesNotDeclaredOnes() {
        val nine = ByteArray(9 * 1024 * 1024)
        val base = ZipEntry("SKILL.md", skill.encodeToByteArray())
        // The central directory understates the size: the bytes actually inflated still hit the per-file limit.
        assertEquals(SkillArchiveRejection.FILE_TOO_LARGE, rejected(zip(listOf(base, ZipEntry("big.bin", nine, declaredSize = 10)))))
        // An understated size within the limits is a damaged archive.
        assertEquals(SkillArchiveRejection.CORRUPT_ARCHIVE, rejected(zip(listOf(base, ZipEntry("small.bin", ByteArray(100), declaredSize = 10)))))
        assertEquals(SkillArchiveRejection.FILE_TOO_LARGE, rejected(zip(listOf(base, ZipEntry("big.bin", ByteArray(8 * 1024 * 1024 + 1))))))
        val seven = ByteArray(7 * 1024 * 1024)
        assertEquals(
            SkillArchiveRejection.FOLDER_TOO_LARGE,
            rejected(zip(listOf(base) + List(3) { ZipEntry("part-$it.bin", seven) })),
        )
        assertEquals(1 + 2, SkillArtifact.fromArchive(zip(listOf(base) + List(2) { ZipEntry("part-$it.bin", seven) }), null).manifest.entries.size)
        // The archive itself is capped before it is read.
        val noise = ByteArray(SkillFolder.MAX_ARCHIVE_BYTES + 1).also { Random(1).nextBytes(it) }
        assertEquals(SkillArchiveRejection.ARCHIVE_TOO_LARGE, rejected(noise))
    }

    @Test
    fun aThousandFilesAreFineAndOneMoreIsNot() {
        val base = ZipEntry("SKILL.md", skill.encodeToByteArray())
        val fine = zip(listOf(base) + List(999) { ZipEntry("f/$it.txt", byteArrayOf(1)) })
        assertEquals(1_000, SkillArtifact.fromArchive(fine, null).manifest.entries.size)
        assertEquals(SkillArchiveRejection.TOO_MANY_FILES, rejected(zip(listOf(base) + List(1_000) { ZipEntry("f/$it.txt", byteArrayOf(1)) })))
    }

    @Test
    fun unsupportedAndDamagedArchivesSayWhy() {
        assertEquals(SkillArchiveRejection.UNSUPPORTED_FORMAT, rejected("---\nname: x\n---\n".encodeToByteArray()))
        assertEquals(SkillArchiveRejection.UNSUPPORTED_FORMAT, rejected(byteArrayOf()))
        val good = SkillFixtures.resource("fixture.zip")
        assertEquals(SkillArchiveRejection.CORRUPT_ARCHIVE, rejected(good.copyOf(good.size - 5)))
        assertEquals(SkillArchiveRejection.CORRUPT_ARCHIVE, rejected(good + byteArrayOf(1)))
        val tar = SkillFixtures.resource("fixture.tgz")
        assertEquals(SkillArchiveRejection.CORRUPT_ARCHIVE, rejected(tar.copyOf(tar.size - 3)))
        assertEquals(SkillArchiveRejection.CORRUPT_ARCHIVE, rejected(tar + byteArrayOf(1)))
    }

    @Test
    fun everyTarLinkOrSpecialEntryIsRejected() {
        val base = TarEntry("package/SKILL.md", skill.encodeToByteArray())
        val json = TarEntry("package/package.json", """{"name":"x"}""".encodeToByteArray())
        for (type in listOf('1', '2', '3', '4', '6', '7')) {
            val archive = tgz(listOf(base, json, TarEntry("package/odd", type = type, link = "SKILL.md")))
            assertEquals(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY, rejected(archive), type.toString())
        }
        // A symlink that stays inside the folder is rejected too (stricter than AD-21, logged as a follow-through).
        assertEquals(
            SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY,
            rejected(tgz(listOf(base, json, TarEntry("package/inside", type = '2', link = "SKILL.md")))),
        )
        assertEquals(SkillArchiveRejection.UNSAFE_PATH, rejected(tgz(listOf(base, json, TarEntry("package/../escape", "x".encodeToByteArray())))))
        assertEquals(SkillArchiveRejection.DUPLICATE_PATH, rejected(tgz(listOf(base, json, base))))
        // Folders are allowed and the executable bit comes from the header mode.
        val folder = SkillArtifact.fromArchive(
            tgz(listOf(TarEntry("package/", type = '5'), base, json, TarEntry("package/run.sh", "x".encodeToByteArray(), mode = "0000700"))), null,
        )
        assertEquals(true, folder.manifest.entry("run.sh")?.executable)
        assertEquals(false, folder.manifest.entry("SKILL.md")?.executable)
    }

    @Test
    fun frontMatterAcceptsRealWorldYamlAndRejectsOnlyForItsReasons() {
        fun parse(text: String) = SkillFrontMatter.parse(text.encodeToByteArray())
        val quoted = parse("---\r\nname: pdf\r\ndescription: \"Use when: a PDF needs filling.\"\r\nlicense: Proprietary\r\nallowed-tools:\r\n  - Bash\r\n---\r\nBody")
        assertEquals("pdf", quoted.name)
        assertEquals("Use when: a PDF needs filling.", quoted.description)
        assertNull(quoted.version)
        val folded = parse("---\nname: docs\ndescription: >\n  Writes docs\n  for people.\nmetadata:\n  version: 1.2.3\n  author: x\n---\n")
        assertEquals("Writes docs for people.", folded.description)
        assertEquals("1.2.3", folded.version)
        val plain = parse("---\nname: 'single-quoted'\ndescription: it's plain # with a comment\n---\n")
        assertEquals("single-quoted", plain.name)
        assertEquals("it's plain", plain.description)
        // An empty block scalar is an empty description, not a crash.
        assertNull(parse("---\nname: empty\ndescription: |\n---\n").description)
        assertNull(parse("---\nname: empty\ndescription: >\nmetadata:\n  version: 1.0\n---\n").description)
        assertNull(parse("---\nname: empty\ndescription: |\n\n\n---\n").description)
        // Old 6.3 skills have no description.
        assertNull(parse("---\nname: legacy\nmetadata:\n  version: 1.0\n---\nBody").description)

        for (bad in listOf(
            "no front matter",
            "---\nname: x\n",
            "---\ndescription: missing name\n---\n",
            "---\nname: Upper\n---\n",
            "---\nname: ${"a".repeat(65)}\n---\n",
            "---\nname: a\ndescription: ${"d".repeat(1_025)}\n---\n",
            "---\nname: a\nname: b\n---\n",
            "---\nname: \"unclosed\n---\n",
        )) {
            val error = assertFailsWith<SkillArchiveRejected>(bad) { parse(bad) }
            assertEquals(SkillArchiveRejection.INVALID_SKILL_MD, error.reason, bad)
        }
        assertEquals(1_024, parse("---\nname: a\ndescription: ${"d".repeat(1_024)}\n---\n").description?.length)
        assertEquals(
            SkillArchiveRejection.INVALID_SKILL_MD,
            assertFailsWith<SkillArchiveRejected> { SkillFrontMatter.parse(byteArrayOf(0xff.toByte(), 0xfe.toByte())) }.reason,
        )
    }

    @Test
    fun aStoredManifestParsesOnlyInItsCanonicalForm() {
        val manifest = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), null).manifest
        val parsed = SkillManifest.parse(manifest.serialized())
        assertEquals(manifest.digest, parsed?.digest)
        assertEquals(manifest.entries, parsed?.entries)
        val text = manifest.serialized().decodeToString()
        assertNull(SkillManifest.parse(text.replace(",\"files\"", ", \"files\"").encodeToByteArray()))
        assertNull(SkillManifest.parse(text.replace("\"executable\":true", "\"executable\":1").encodeToByteArray()))
        assertNull(SkillManifest.parse("{\"format\":2,\"files\":[]}".encodeToByteArray()))
        assertTrue(SkillManifest.isCanonicalPath("a/b.txt"))
        assertFalse(SkillManifest.isCanonicalPath("a/../b"))
    }
}
