package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.MediaTypes
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolArtifact
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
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
    private val registered = Operation.entries.map(::CodingTool)

    fun tools(): List<Tool> = registered

    private enum class Operation(
        val toolName: String,
        val description: String,
        val risk: RiskAssessment,
        vararg val keys: String,
    ) {
        READ("shell_read_file", "Read a workspace UTF-8 file; returns content and SHA-256.", RiskAssessment.READ_ONLY, "path"),
        CREATE("shell_create_file", "Create a new workspace UTF-8 file without replacing an existing path.",
            RiskAssessment.LOCAL_WRITE, "path", "content"),
        REPLACE("shell_replace_file", "Replace a workspace file with approval and its current SHA-256.",
            RiskAssessment.DESTRUCTIVE, "path", "content", "expectedSha256"),
        SHOW(SHOW_FILE, "Show the user a finished workspace file of any type (a PDF, spreadsheet, image, archive, text) as a card " +
            "they can open, share or save. Use it for a file a command made and the user should get. Returns the path and size, " +
            "never the content.", RiskAssessment.READ_ONLY, "path"),
    }

    private inner class CodingTool(private val operation: Operation) : Tool {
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
            })
            put("additionalProperties", false)
            put("required", JsonArray(operation.keys.map(::JsonPrimitive)))
        }

        override fun assess(args: JsonObject): RiskAssessment {
            if (args.size != operation.keys.size) return RiskAssessment.DENIED
            for (key in operation.keys) {
                val value = args[key] as? JsonPrimitive ?: return RiskAssessment.DENIED
                if (!value.isString || !valid(key, value.content)) return RiskAssessment.DENIED
            }
            return operation.risk
        }

        override fun describe(args: JsonObject) = UiText(name, buildMap {
            for (key in operation.keys) {
                if (key != "content") (args[key] as? JsonPrimitive)?.let { put(key, it) }
            }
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
                        Operation.READ -> read(context, path)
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

    private suspend fun read(context: ToolContext, path: String): ToolOutcome = inWorkspace(context) { directory, _ ->
        val bytes = workspace.readBounded(workspace.regularFile(directory, components(path)))
        val output = buildJsonObject {
            put("content", decodeUtf8(bytes))
            put("sha256", sha256Hex(bytes))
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
            throw CodingReject("File is not valid UTF-8.")
        }
    }
}
