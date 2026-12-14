package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.MediaTypes
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolArtifact
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolOutputLimits
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path

/** The file tools, in a project's workspace or a plain chat's own scratch workspace (AD-27). */
internal class CodingTools(
    private val directories: WorkspaceDirectories,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val workspace = directories.operations
    private val lock = WorkspaceWriteLock.mutex
    private val registered = Operation.entries.map { CodingTool(it, null) }

    /**
     * The file tools of a task. With [protection], creating or replacing `MEMORY.md` or `PROGRESS.md` in the workspace is denied
     * with the protection's own text (AD-35); a read of them is not.
     */
    fun tools(protection: NoteProtection? = null): List<Tool> =
        if (protection == null) registered else Operation.entries.map { CodingTool(it, protection) }

    /** What a project task's file tools say when they deny a write to a note file. */
    internal class NoteProtection(val deniedText: String)

    private enum class Operation(
        val toolName: String,
        val description: String,
        val risk: RiskAssessment,
        /** The required string arguments. */
        vararg val keys: String,
        /** The optional integer arguments with their smallest value. */
        val integers: Map<String, Long> = emptyMap(),
    ) {
        READ("shell_read_file", "Read a workspace UTF-8 file of any size, at most 32 KiB per call. Returns content and the file's size " +
            "in bytes. When more follows it also returns nextOffset: call again with offset set to that value to read on. offset and " +
            "limit are in bytes. A file of up to 256 KiB also gets the sha256 that shell_replace_file needs.",
            RiskAssessment.READ_ONLY, "path", integers = mapOf(OFFSET to 0L, LIMIT to 1L)),
        CREATE("shell_create_file", "Create a new workspace UTF-8 file without replacing an existing path.",
            RiskAssessment.LOCAL_WRITE, "path", "content"),
        REPLACE("shell_replace_file", "Replace a workspace file with approval and its current SHA-256.",
            RiskAssessment.DESTRUCTIVE, "path", "content", "expectedSha256"),
        SHOW(SHOW_FILE, "Show the user a finished workspace file of any type (a PDF, spreadsheet, image, archive, text) as a card " +
            "they can open, share or save. Use it for a file a command made and the user should get. Returns the path and size, " +
            "never the content.", RiskAssessment.READ_ONLY, "path"),
    }

    private inner class CodingTool(private val operation: Operation, private val protection: NoteProtection?) : Tool {
        override val name = operation.toolName
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description = operation.description
        override val inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for (key in operation.keys) put(key, buildJsonObject {
                    put("type", "string")
                    if (key == "content") put("maxLength", CODING_FILE_LIMIT)
                })
                for ((key, minimum) in operation.integers) put(key, buildJsonObject {
                    put("type", "integer")
                    put("minimum", minimum)
                })
            })
            put("additionalProperties", false)
            put("required", JsonArray(operation.keys.map(::JsonPrimitive)))
        }

        override fun assess(args: JsonObject): RiskAssessment {
            if (args.keys.any { it !in operation.keys && it !in operation.integers }) return RiskAssessment.DENIED
            for (key in operation.keys) {
                val value = args[key] as? JsonPrimitive ?: return RiskAssessment.DENIED
                if (!value.isString || !valid(key, value.content)) return RiskAssessment.DENIED
            }
            for ((key, minimum) in operation.integers) {
                if (key in args && integerIn(args[key], minimum..Long.MAX_VALUE) == null) return RiskAssessment.DENIED
            }
            if (isProtectedWrite(args)) return RiskAssessment.DENIED
            return operation.risk
        }

        override fun deniedText(args: JsonObject): String? = if (isProtectedWrite(args)) protection?.deniedText else null

        private fun isProtectedWrite(args: JsonObject): Boolean {
            if (protection == null || (operation != Operation.CREATE && operation != Operation.REPLACE)) return false
            val path = (args["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
            val components = CodingWorkspace.pathComponents(CodingWorkspace.relativePath(path)) ?: return false
            return components.size == 1 && MemoryFile.fromName(components[0]) != null
        }

        override fun describe(args: JsonObject) = UiText(name, buildMap {
            for (key in operation.keys) {
                if (key != "content") (args[key] as? JsonPrimitive)?.let { put(key, it) }
            }
            for (key in operation.integers.keys) (args[key] as? JsonPrimitive)?.let { put(key, JsonPrimitive(it.content)) }
            // A refused path stays as the model wrote it, so the log shows what was asked.
            val path = (args["path"] as? JsonPrimitive)?.takeIf { it.isString && valid("path", it.content) }
            if (path != null) put("path", JsonPrimitive(CodingWorkspace.relativePath(path.content)))
        })

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            if (assess(args) == RiskAssessment.DENIED) return ToolOutcome("Invalid coding arguments.", succeeded = false)
            // Results and artifacts keep the relative form: the preview and the export read it later.
            val path = CodingWorkspace.relativePath(args.text("path"))
            return withContext(io) {
                try {
                    when (operation) {
                        Operation.READ -> {
                            val limit = args[LIMIT]?.jsonPrimitive?.long ?: Long.MAX_VALUE
                            read(context, path, args[OFFSET]?.jsonPrimitive?.long ?: 0L, limit.coerceAtMost(MAX_READ).toInt())
                        }
                        Operation.CREATE -> write(context, path, args.text("content"), null)
                        Operation.REPLACE -> write(context, path, args.text("content"), args.text("expectedSha256"))
                        Operation.SHOW -> show(context, path)
                    }
                } catch (e: CodingReject) {
                    ToolOutcome(e.message.orEmpty(), succeeded = false)
                } catch (_: IOException) {
                    ToolOutcome("Coding operation failed.", succeeded = false)
                }
            }
        }
    }

    /**
     * The part of a file from byte [offset], at most [limit] bytes but always whole characters: an offset inside a character means
     * that character, and a limit smaller than one still returns it. So following `nextOffset` always ends and joins to the file.
     */
    private suspend fun read(context: ToolContext, path: String, offset: Long, limit: Int): ToolOutcome =
        inWorkspace(context) { directory, _ ->
            val part = workspace.readPart(workspace.regularFile(directory, components(path)), offset, limit, MAX_CONTINUATION)
            val bytes = part.bytes
            var from = (offset - part.start).toInt()
            while (from in 1..bytes.lastIndex && bytes[from].isUtf8Continuation()) from--
            val rest = bytes.copyOfRange(from, bytes.size)
            var length = minOf(limit, rest.size)
            if (part.start + from + length < part.size) {
                length = (length..rest.size).map { completeUtf8Length(rest, it) }.firstOrNull { it > 0 } ?: rest.size
            }
            val next = part.start + from + length
            // Only a stray byte at the offset, which belongs to no character, leaves the next offset where this one was.
            if (next < part.size && next <= offset) throw CodingReject(NOT_UTF8)
            val output = buildJsonObject {
                put("content", decodeUtf8(rest.copyOf(length)))
                put("size", part.size)
                if (next < part.size) put("nextOffset", next)
                part.sha256?.let { put("sha256", it) }
            }
            ToolOutcome(output.toString(), target = path, truncationHint = TruncationHint.FILE_CONTENT, succeeded = true)
        }

    /** Names one existing regular file for the user's card. The content never reaches the model (AD-33). */
    private suspend fun show(context: ToolContext, path: String): ToolOutcome = inWorkspace(context) { directory, _ ->
        val size = Files.size(workspace.regularFile(directory, components(path)))
        val output = buildJsonObject {
            put("path", path)
            put("size", size)
        }
        ToolOutcome(
            output.toString(), target = path, artifacts = listOf(ToolArtifact(path, MediaTypes.forName(path))), succeeded = true,
        )
    }

    private suspend fun write(context: ToolContext, path: String, content: String, expected: String?): ToolOutcome {
        val bytes = try {
            content.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw CodingReject("Content is not valid UTF-8.")
        }
        if (bytes.size > CODING_FILE_LIMIT) throw CodingReject("Content exceeds the size limit.")
        val parts = components(path)
        val status = inWorkspace(context) { directory, job ->
            if (expected == null) {
                val parent = workspace.parentDirectory(directory, parts, create = true)
                workspace.publishNew(parent, parts.last(), bytes, job::ensureActive)
                "Created"
            } else {
                val file = workspace.regularFile(directory, parts)
                val current = workspace.readBounded(file)
                decodeUtf8(current)
                if (!sha256Hex(current).equals(expected, ignoreCase = true)) {
                    throw CodingReject("File content changed. Read it again for the current SHA-256.")
                }
                workspace.replaceExisting(file, bytes, job::ensureActive)
                "Replaced"
            }
        }
        return ToolOutcome("$status $path.", target = path, artifacts = listOf(ToolArtifact(path, mediaType(path))), succeeded = true)
    }

    private suspend inline fun <T> inWorkspace(context: ToolContext, action: (Path, Job) -> T): T = lock.withLock {
        val job = currentCoroutineContext().job
        job.ensureActive()
        action(directories.files(checkNotNull(context.scope)), job)
    }

    private companion object {
        /** The read-only tool that gives a file the user should get a card (AD-33). */
        const val SHOW_FILE = "shell_show_file"

        const val NOT_UTF8 = "File is not valid UTF-8."

        /** The optional arguments of a read, in bytes. */
        const val OFFSET = "offset"
        const val LIMIT = "limit"

        const val MAX_READ = ToolOutputLimits.FILE_READ_BYTES.toLong()

        /** The most bytes of a UTF-8 character after its first. */
        const val MAX_CONTINUATION = 3

        val SHA256 = Regex("[0-9a-fA-F]{64}")

        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
        fun components(path: String) = checkNotNull(CodingWorkspace.pathComponents(path))

        /** New coding artifacts are labeled by extension only; file bytes are never sniffed. */
        fun mediaType(path: String): String =
            if (path.endsWith(".html", ignoreCase = true) || path.endsWith(".htm", ignoreCase = true)) "text/html" else "text/plain"

        fun valid(key: String, value: String): Boolean = when (key) {
            "path" -> CodingWorkspace.pathComponents(CodingWorkspace.relativePath(value)) != null
            "content" -> value.length <= CODING_FILE_LIMIT
            "expectedSha256" -> SHA256.matches(value)
            else -> false
        }

        fun decodeUtf8(bytes: ByteArray): String = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw CodingReject(NOT_UTF8)
        }
    }
}
