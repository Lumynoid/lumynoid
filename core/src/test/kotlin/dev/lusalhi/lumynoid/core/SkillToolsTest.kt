package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillToolsTest {
    private val fixture = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")

    /** Serves files from in-memory artifacts; [corrupt] paths fail the hash recheck. */
    private class Catalog(vararg artifacts: SkillArtifact, val corrupt: Set<String> = emptySet()) : SkillCatalog {
        val skills = artifacts.associateBy { it.id }
        override suspend fun install(artifact: SkillArtifact) = error("read only")
        override suspend fun active() = skills.values.map {
            InstalledSkill(it.id, it.description, it.version, it.manifest, it.packageName, it.installSource, it.localDocumentName)
        }
        override suspend fun remove(id: String) = error("read only")
        override suspend fun read(id: String, path: String): SkillFileRead {
            val artifact = skills[id] ?: return SkillFileRead.SkillNotInstalled
            val file = artifact.folder.file(path) ?: return SkillFileRead.NotListed
            if (path in corrupt) return SkillFileRead.Corrupt
            return SkillFileRead.Found(file.open().use { it.readBytes() })
        }
    }

    private val context = ToolContext("task", "conversation")

    private fun tool(catalog: SkillCatalog) = SkillTools(catalog).tools(ToolTask(context, TaskRequest(Origin.User, "c", "x"))).single()

    private fun args(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (key, value) ->
        key to when (value) {
            is Int -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }
    })

    private suspend fun run(catalog: SkillCatalog, vararg pairs: Pair<String, Any>): ToolOutcome = tool(catalog).execute(args(*pairs), context)

    @Test
    fun theToolIsReadOnlyNeedsNoWorkspaceAndIsNeverTruncated() = runTest {
        val read = tool(Catalog(fixture))
        assertEquals("skill_read", read.name)
        assertEquals(WorkspaceNeed.NONE, read.workspaceNeed)
        assertEquals(RiskAssessment.READ_ONLY, read.assess(args("skill" to "fixture")))
        assertEquals(RiskAssessment.READ_ONLY, read.assess(args("skill" to "fixture", "path" to "SKILL.md", "offset" to 24_000)))
        for (bad in listOf(
            args(), args("skill" to "Fixture"), args("skill" to "fixture", "extra" to "x"), args("skill" to "fixture", "offset" to -1),
            args("skill" to "fixture", "offset" to "12"), args("skill" to "fixture", "path" to "x".repeat(256)),
        )) {
            assertEquals(RiskAssessment.DENIED, read.assess(bad), bad.toString())
        }
        assertEquals(UiText("skill_read", mapOf("skill" to JsonPrimitive("fixture"), "path" to JsonPrimitive("SKILL.md"))),
            read.describe(args("skill" to "fixture", "path" to "SKILL.md")))
        assertNull(run(Catalog(fixture), "skill" to "fixture", "path" to "SKILL.md").truncationHint)
    }

    @Test
    fun withoutAPathItListsTheApprovedFiles() = runTest {
        val outcome = run(Catalog(fixture), "skill" to "fixture")
        assertEquals(true, outcome.succeeded)
        val fields = Json.parseToJsonElement(outcome.output).jsonObject
        assertEquals(SkillFixtures.FIXTURE_DIGEST, fields["revision"]?.jsonPrimitive?.content)
        assertEquals(4, fields["fileCount"]?.jsonPrimitive?.int)
        assertEquals(
            "SKILL.md (313 bytes)\npackage.json (52 bytes)\nreferences/guide.md (43 bytes)\nscripts/hello.py (204 bytes, executable)",
            fields["content"]?.jsonPrimitive?.content,
        )
        assertEquals(JsonNull, fields["nextOffset"])
    }

    @Test
    fun aListedFileIsReadWholeAndLongTextPagesThroughOffset() = runTest {
        val guide = Json.parseToJsonElement(run(Catalog(fixture), "skill" to "fixture", "path" to "references/guide.md").output).jsonObject
        assertEquals("# Guide\n\nThe fixture guide says: original.\n", guide["content"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, guide["nextOffset"])

        val long = "a".repeat(SkillTools.PAGE_CHARS - 1) + "😀" + "b".repeat(10_000)
        val big = SkillFixtures.artifact(id = "big", files = mapOf("notes.md" to long))
        val pages = mutableListOf<String>()
        var offset: Int? = 0
        while (offset != null) {
            val fields = Json.parseToJsonElement(run(Catalog(big), "skill" to "big", "path" to "notes.md", "offset" to offset).output).jsonObject
            pages += fields["content"]!!.jsonPrimitive.content
            assertEquals(long.length, fields["totalCharacters"]?.jsonPrimitive?.int)
            offset = (fields["nextOffset"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int
        }
        assertEquals(2, pages.size)
        assertEquals(SkillTools.PAGE_CHARS - 1, pages[0].length) // The emoji is not split across pages.
        assertEquals(long, pages.joinToString(""))
        assertEquals(false, run(Catalog(big), "skill" to "big", "path" to "notes.md", "offset" to long.length + 1).succeeded)
    }

    @Test
    fun unlistedCorruptBinaryOrMissingFilesAreErrors() = runTest {
        val binary = SkillArtifact.fromFolder(
            SkillFolder.of(
                listOf(
                    SkillFile.of("SKILL.md", SkillFixtures.document("bin").encodeToByteArray()),
                    SkillFile.of("logo.png", byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 1)),
                    SkillFile.of("nul.txt", "a\u0000b".encodeToByteArray()),
                ),
            ),
        )
        val catalog = Catalog(fixture, binary, corrupt = setOf("references/guide.md"))
        val cases = mapOf(
            run(catalog, "skill" to "fixture", "path" to "../etc/passwd") to "is not a file of skill fixture",
            run(catalog, "skill" to "fixture", "path" to "references") to "is not a file of skill fixture",
            run(catalog, "skill" to "fixture", "path" to "references/guide.md") to "no longer matches the approved skill revision",
            run(catalog, "skill" to "bin", "path" to "logo.png") to "is not a text file",
            run(catalog, "skill" to "bin", "path" to "nul.txt") to "is not a text file",
            run(catalog, "skill" to "other", "path" to "SKILL.md") to "No skill named other is installed",
            run(catalog, "skill" to "other") to "No skill named other is installed",
        )
        for ((outcome, message) in cases) {
            assertEquals(false, outcome.succeeded, message)
            assertTrue(message in outcome.output, outcome.output)
        }
    }

    @Test
    fun theIndexListsNameDescriptionAndPathAndOnlyPromisesScriptsWhereShellExecExists() {
        val skills = listOf(
            InstalledSkill("fixture", "Greets.\n  From  Python.", "1.0.0", fixture.manifest, null, null, null),
            InstalledSkill("legacy", null, null, fixture.manifest, null, null, null),
        )
        val plain = SkillIndex.message(skills, canRunShell = false)!!
        assertTrue("- fixture (/skills/fixture): Greets. From Python." in plain, plain)
        assertTrue("\n- legacy (/skills/legacy)" in plain, plain)
        assertTrue("skill_read" in plain)
        assertFalse("shell_exec" in plain)
        assertFalse("script" in plain)
        val project = SkillIndex.message(skills, canRunShell = true)!!
        assertTrue("Commands run with shell_exec or shell_process_start see each skill's files at /skills/<name>" in project)
        assertTrue("each command or process gets its own copy, made when it starts, and changes to it are discarded." in project)
        assertFalse("fresh for each run" in project)
        assertTrue("/skills/<name>" in project)
        assertNull(SkillIndex.message(emptyList(), true))
    }
}
