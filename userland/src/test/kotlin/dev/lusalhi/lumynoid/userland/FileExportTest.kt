package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

/** `shell_show_file` names a file for the user's card, and a file leaves the workspace only as a plain, single-linked file (AD-33). */
class FileExportTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val directories get() = UserlandRuntime.workspaceDirectories(workspaces)
    private val scope = WorkspaceScope.Project("ws-1", "proj-1")
    private val context = ToolContext("task", "chat", scope)
    private val root: Path get() = workspaces.resolve("ws-1").also { Files.createDirectories(it) }
    private val preview get() = WorkspacePreview(directories, scope)
    private val show get() = CodingTools(directories).tools().single { it.name == "shell_show_file" }

    private fun args(path: String) = buildJsonObject { put("path", path) }
    private fun run(path: String) = runBlocking { show.execute(args(path), context) }

    @Test
    fun aFinishedFileOfAnyTypeBecomesOneCardWithoutAnApprovalAndItsContentStaysOut() {
        Files.write(root.resolve("report.pdf"), ByteArray(1234) { 7 })
        Files.createDirectories(root.resolve("out"))
        Files.writeString(root.resolve("out/sheet.xlsx"), "xlsx")

        assertEquals(RiskAssessment.READ_ONLY, show.assess(args("report.pdf")))
        val pdf = run("report.pdf")
        assertEquals(true, pdf.succeeded)
        assertEquals(listOf("report.pdf" to "application/pdf"), pdf.artifacts.map { it.path to it.mediaType })
        val result = Json.parseToJsonElement(pdf.output).jsonObject
        assertEquals("report.pdf", result["path"]?.jsonPrimitive?.content)
        assertEquals(1234L, result["size"]?.jsonPrimitive?.content?.toLong())
        assertEquals(setOf("path", "size"), result.keys)
        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            run("out/sheet.xlsx").artifacts.single().mediaType,
        )
    }

    @Test
    fun theFileToolsTakeAGuestPathAndKeepTheRelativeFormInCardsAndResults() = runBlocking {
        val tools = CodingTools(directories).tools().associateBy { it.name }
        fun request(path: String, vararg more: Pair<String, String>) = buildJsonObject {
            put("path", path)
            for ((key, value) in more) put(key, value)
        }
        val create = request("/workspace/out/a.txt", "content" to "one")
        val created = tools.getValue("shell_create_file")
        assertEquals(RiskAssessment.LOCAL_WRITE, created.assess(create))
        assertEquals("out/a.txt", created.describe(create).args.getValue("path").content)
        val made = created.execute(create, context)
        assertEquals("Created out/a.txt.", made.output)
        assertEquals(listOf("out/a.txt"), made.artifacts.map { it.path })
        assertEquals("one", Files.readString(root.resolve("out/a.txt")))

        val read = tools.getValue("shell_read_file").execute(request("/workspace/out/a.txt"), context)
        assertEquals(tools.getValue("shell_read_file").execute(request("out/a.txt"), context), read)
        val hash = Json.parseToJsonElement(read.output).jsonObject.getValue("sha256").jsonPrimitive.content
        val replaced = tools.getValue("shell_replace_file")
            .execute(request("/workspace/out/a.txt", "content" to "two", "expectedSha256" to hash), context)
        assertEquals("Replaced out/a.txt.", replaced.output)
        assertEquals("two", Files.readString(root.resolve("out/a.txt")))

        val shown = run("/workspace/out/a.txt")
        assertEquals(listOf("out/a.txt"), shown.artifacts.map { it.path })
        // The card opens the file through the recorded path.
        assertEquals(3L, preview.size(shown.artifacts.single().path))
    }

    @Test
    fun aGuestPathThatLeavesTheWorkspaceOrNamesItsRootIsDenied() {
        val paths = listOf(
            "/workspace", "/workspace/", "/workspace/.", "/workspace/../outside.pdf", "/workspace//etc/passwd", "/workspace/a/",
            "/workspaces/a", "/etc/passwd", "/",
        )
        for (path in paths) {
            assertEquals(path, RiskAssessment.DENIED, show.assess(args(path)))
            assertEquals(path, false, run(path).succeeded)
            // The log shows the path that was asked for.
            assertEquals(path, show.describe(args(path)).args.getValue("path").content)
        }
        // A link is still never followed, whichever form names it.
        Files.createSymbolicLink(root.resolve("link.pdf"), base.resolve("outside.pdf").also { Files.writeString(it, "secret") })
        assertEquals(false, run("/workspace/link.pdf").succeeded)
    }

    @Test
    fun aMissingFolderLinkOrHardLinkedPathIsAnErrorWithoutACard() {
        Files.createDirectories(root.resolve("folder"))
        val outside = base.resolve("outside.pdf").also { Files.writeString(it, "secret") }
        Files.createSymbolicLink(root.resolve("link.pdf"), outside)
        Files.writeString(root.resolve("one.pdf"), "x")
        Files.createLink(root.resolve("two.pdf"), root.resolve("one.pdf"))

        for (path in listOf("nothing.pdf", "folder", "link.pdf", "one.pdf", "two.pdf")) {
            val outcome = run(path)
            assertEquals(path, false, outcome.succeeded)
            assertTrue(path, outcome.artifacts.isEmpty())
        }
        assertEquals(RiskAssessment.DENIED, show.assess(args("../outside.pdf")))
        assertEquals(RiskAssessment.DENIED, show.assess(JsonObject(emptyMap())))
        assertEquals(RiskAssessment.DENIED, show.assess(JsonObject(mapOf("path" to JsonPrimitive(3)))))
    }

    @Test
    fun aFileIsCopiedOutInFullWithinTheLimit() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        Files.write(root.resolve("big.zip"), bytes)
        val out = ByteArrayOutputStream()

        assertEquals(bytes.size.toLong(), preview.copyTo("big.zip", bytes.size.toLong(), out))
        assertTrue(bytes.contentEquals(out.toByteArray()))
        assertEquals(bytes.size.toLong(), preview.size("big.zip"))
    }

    @Test
    fun aFileOverTheLimitIsRefusedBeforeTheFirstByte() {
        Files.write(root.resolve("big.zip"), ByteArray(100))
        val out = ByteArrayOutputStream()
        val failure = assertThrows(ExportRejectedException::class.java) { preview.copyTo("big.zip", 99, out) }
        assertEquals(ExportRejection.TOO_BIG, failure.reason)
        assertEquals(0, out.size())
    }

    @Test
    fun aPlantedLinkAHardLinkAndAPathOutsideNeverLeave() {
        val outside = base.resolve("outside.txt").also { Files.writeString(it, "secret") }
        Files.createSymbolicLink(root.resolve("link.txt"), outside)
        Files.createDirectories(root.resolve("dir"))
        Files.createSymbolicLink(root.resolve("dir-link"), base)
        Files.writeString(root.resolve("a.txt"), "a")
        Files.createLink(root.resolve("b.txt"), root.resolve("a.txt"))

        for (path in listOf("link.txt", "dir-link/outside.txt", "dir", "b.txt", "missing", "../outside.txt", "/etc/passwd")) {
            val out = ByteArrayOutputStream()
            val failure = assertThrows(path, ExportRejectedException::class.java) { preview.copyTo(path, Long.MAX_VALUE, out) }
            assertEquals(path, ExportRejection.UNAVAILABLE, failure.reason)
            assertEquals(path, 0, out.size())
            assertNull(path, preview.size(path))
        }
    }

    @Test
    fun aMissingWorkspaceIsUnavailableAndNothingIsCreated() {
        val other = WorkspacePreview(directories, WorkspaceScope.ChatScratch("never-used"))
        assertThrows(ExportRejectedException::class.java) { other.copyTo("a.txt", 10, ByteArrayOutputStream()) }
        assertFalse(Files.exists(base.resolve("chat-workspaces")))
    }

    @Test
    fun aFileThatChangesWhileItIsCopiedIsReportedAsInterrupted() {
        val file = root.resolve("log.txt")
        Files.write(file, ByteArray(300_000) { 1 })
        val growing = object : OutputStream() {
            var grown = false
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (!grown) {
                    grown = true
                    Files.write(file, ByteArray(10) { 2 }, java.nio.file.StandardOpenOption.APPEND)
                }
            }
        }
        assertThrows(ExportInterruptedException::class.java) { preview.copyTo("log.txt", Long.MAX_VALUE, growing) }
    }

    @Test
    fun aWriteThatFailsSurfacesAsTheOutputsOwnError() {
        Files.write(root.resolve("a.bin"), ByteArray(10))
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("disk full")
        }
        val failure = assertThrows(java.io.IOException::class.java) { preview.copyTo("a.bin", 100, broken) }
        assertEquals("disk full", failure.message)
    }
}
