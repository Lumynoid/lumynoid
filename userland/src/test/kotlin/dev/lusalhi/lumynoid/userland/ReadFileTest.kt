package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** `shell_read_file` reads a file of any size in parts of whole characters (AD-31). */
class ReadFileTest {
    @get:Rule val files = TemporaryFolder()

    private val workspaces: Path get() = files.root.toPath().resolve("workspaces")
    private val scope = WorkspaceScope.Project("ws-1", "proj-1")
    private val context = ToolContext("task", "chat", scope)
    private val root: Path get() = workspaces.resolve("ws-1").also { Files.createDirectories(it) }
    private val tool get() = CodingTools(UserlandRuntime.workspaceDirectories(workspaces)).tools().single { it.name == "shell_read_file" }

    private fun args(path: String, offset: Long? = null, limit: Long? = null) = buildJsonObject {
        put("path", path)
        offset?.let { put("offset", it) }
        limit?.let { put("limit", it) }
    }

    private fun run(path: String, offset: Long? = null, limit: Long? = null): ToolOutcome =
        runBlocking { tool.execute(args(path, offset, limit), context) }

    private fun read(path: String, offset: Long? = null, limit: Long? = null): JsonObject {
        val outcome = run(path, offset, limit)
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(TruncationHint.FILE_CONTENT, outcome.truncationHint)
        return Json.parseToJsonElement(outcome.output).jsonObject
    }

    private val JsonObject.content get() = getValue("content").jsonPrimitive.content
    private val JsonObject.next get() = get("nextOffset")?.jsonPrimitive?.long

    /** Reads by following `nextOffset`, as the tool description says. */
    private fun readAll(path: String, limit: Long? = null): String = buildString {
        var offset: Long? = null
        do {
            val part = read(path, offset, limit)
            assertTrue(part.content.encodeToByteArray().size <= 32 * 1024)
            append(part.content)
            check(part.next == null || part.next!! > (offset ?: 0L)) { "no progress at $offset" }
            offset = part.next
        } while (offset != null)
    }

    @Test
    fun aSmallFileComesWholeWithItsSizeAndHash() {
        Files.writeString(root.resolve("a.txt"), "héllo")
        val part = read("a.txt")
        assertEquals("héllo", part.content)
        assertEquals(6L, part.getValue("size").jsonPrimitive.long)
        assertEquals(sha256Hex("héllo".encodeToByteArray()), part.getValue("sha256").jsonPrimitive.content)
        assertEquals(setOf("content", "size", "sha256"), part.keys)
        assertEquals(part, read("/workspace/a.txt"))
    }

    @Test
    fun withoutARangeALargeFileGivesItsFirst32KiBAndABiggerLimitCountsAsThat() {
        val text = "x".repeat(100_000)
        Files.writeString(root.resolve("a.txt"), text)
        val first = read("a.txt")
        assertEquals("x".repeat(32 * 1024), first.content)
        assertEquals(32L * 1024, first.next)
        assertEquals(100_000L, first.getValue("size").jsonPrimitive.long)
        assertEquals(sha256Hex(text.encodeToByteArray()), first.getValue("sha256").jsonPrimitive.content)
        assertEquals(first, read("a.txt", 0, 1_000_000))
        assertEquals(first, read("a.txt", limit = Long.MAX_VALUE))
    }

    @Test
    fun theSavedOutputOfACommandIsJoinedByFollowingNextOffset() {
        // 300 KB and more than 256 KiB, with characters of every length moving over the part boundaries.
        val text = "line é 界 😀 ".repeat(17_000)
        val path = runBlocking { UserlandRuntime.spills(workspaces).write(scope, "chat", "call", text) }!!
        assertTrue(text.encodeToByteArray().size > CODING_FILE_LIMIT)
        assertFalse("sha256" in read(path))
        assertEquals(text, readAll(path))
        for (limit in listOf(4_097L, 10_001L)) assertEquals(text, readAll(path, limit))
    }

    @Test
    fun aPartIsAlwaysWholeCharactersAndAlwaysMakesProgress() {
        Files.writeString(root.resolve("a.txt"), "a😀é界b")
        for (limit in 1L..12L) assertEquals("limit $limit", "a😀é界b", readAll("a.txt", limit))
        // An offset inside a character means that character.
        for (offset in 1L..4L) {
            val part = read("a.txt", offset, 2)
            assertEquals("offset $offset", "😀", part.content)
            assertEquals(5L, part.next)
        }
        assertEquals("a", read("a.txt", 0, 3).content)
        assertEquals("b", read("a.txt", 10).content)
    }

    @Test
    fun anOffsetAtTheEndIsEmptyAndOnePastItIsAnErrorThatNamesTheSize() {
        Files.writeString(root.resolve("a.txt"), "12345")
        Files.writeString(root.resolve("empty.txt"), "")
        Files.writeString(root.resolve("big.txt"), "x".repeat(300_000))
        assertEquals("", read("a.txt", 5).content)
        assertEquals(null, read("a.txt", 5).next)
        assertEquals("", read("empty.txt").content)
        for ((path, size) in listOf("a.txt" to 5L, "empty.txt" to 0L, "big.txt" to 300_000L)) {
            for (offset in listOf(size + 1, size + 4, Long.MAX_VALUE)) {
                val outcome = run(path, offset)
                assertEquals(false, outcome.succeeded)
                assertEquals("The offset is past the end of the file, which has $size bytes.", outcome.output)
            }
        }
    }

    @Test
    fun onlyARangeThatIsNotUtf8IsRefused() {
        val bytes = "a".repeat(40_000).encodeToByteArray()
        bytes[35_000] = 0xFF.toByte()
        Files.write(root.resolve("a.bin"), bytes)
        Files.write(root.resolve("cut.txt"), "ab界".encodeToByteArray().copyOf(4))
        Files.write(root.resolve("stray.txt"), ByteArray(10) { 0x80.toByte() })
        // The stray byte belongs to no character: going back to the "a" would give the same next offset for ever.
        Files.write(root.resolve("between.txt"), byteArrayOf(0x61, 0x80.toByte(), 0x62))
        assertEquals("a".repeat(32 * 1024), read("a.bin").content)
        assertEquals(1L, read("between.txt", 0, 1).next)
        for (outcome in listOf(run("a.bin", 32 * 1024), run("cut.txt"), run("stray.txt", 5, 1), run("between.txt", 1, 1))) {
            assertEquals(false, outcome.succeeded)
            assertEquals("File is not valid UTF-8.", outcome.output)
        }
    }

    @Test
    fun theRangeIsTwoOptionalWholeNumbersAndShowsInTheLog() {
        val fine = listOf(args("a.txt"), args("a.txt", 0), args("a.txt", 5, 1), args("a.txt", limit = 99_999_999))
        for (arguments in fine) assertEquals(RiskAssessment.READ_ONLY, tool.assess(arguments))
        val refused = listOf(
            args("a.txt", -1), args("a.txt", limit = 0), JsonObject(args("a.txt") + ("offset" to JsonPrimitive("5"))),
            JsonObject(args("a.txt") + ("limit" to JsonPrimitive(1.5))), JsonObject(args("a.txt") + ("lines" to JsonPrimitive(5))),
            buildJsonObject { put("offset", 1) },
        )
        for (arguments in refused) assertEquals(arguments.toString(), RiskAssessment.DENIED, tool.assess(arguments))
        assertEquals(
            mapOf("path" to JsonPrimitive("a.txt"), "offset" to JsonPrimitive("5"), "limit" to JsonPrimitive("9")),
            tool.describe(args("/workspace/a.txt", 5, 9)).args,
        )
    }

    @Test
    fun theOtherFileToolsStillTakeNoRange() {
        val show = CodingTools(UserlandRuntime.workspaceDirectories(workspaces)).tools().single { it.name == "shell_show_file" }
        assertEquals(RiskAssessment.DENIED, show.assess(args("a.txt", 5)))
    }
}
