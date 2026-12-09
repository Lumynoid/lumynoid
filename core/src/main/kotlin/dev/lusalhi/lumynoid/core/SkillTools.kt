package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.CharacterCodingException

/**
 * `skill_read` (AD-21): lists an installed skill's files or reads one of them from the app's immutable copy, after the file's
 * size and SHA-256 are checked against the approved manifest. Read-only, no card, no workspace needed. Content is data
 * (AD-8): it reaches the model only as a tool result. Long text comes back in pages of [PAGE_CHARS] with a `nextOffset`.
 */
class SkillTools(private val catalog: SkillCatalog) : ToolProvider {
    override fun tools(task: ToolTask): List<Tool> = listOf(readTool)

    private val readTool = object : Tool {
        override val name = "skill_read"
        override val description =
            "Read an installed skill. With only \"skill\", list its files. With \"path\", return that file's text in pages of " +
                "$PAGE_CHARS characters; pass the returned nextOffset as \"offset\" for the next page."
        override val inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("skill", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[a-z0-9]+(-[a-z0-9]+)*$")
                    put("maxLength", 64)
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put("maxLength", SkillFolder.MAX_PATH_CHARS)
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                })
            })
            put("required", buildJsonArray { add(JsonPrimitive("skill")) })
            put("additionalProperties", false)
        }

        override fun assess(args: JsonObject) = if (parse(args) == null) RiskAssessment.DENIED else RiskAssessment.READ_ONLY

        override fun describe(args: JsonObject): UiText {
            val request = parse(args)
            return UiText("skill_read", buildMap {
                put("skill", JsonPrimitive(request?.skill.orEmpty()))
                request?.path?.let { put("path", JsonPrimitive(it)) }
                request?.offset?.takeIf { it > 0 }?.let { put("offset", JsonPrimitive(it)) }
            })
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val request = parse(args) ?: return failure("Invalid skill_read request.")
            val path = request.path ?: return list(request)
            return when (val read = catalog.read(request.skill, path)) {
                SkillFileRead.SkillNotInstalled -> failure("No skill named ${request.skill} is installed.", request)
                SkillFileRead.NotListed -> failure(
                    "$path is not a file of skill ${request.skill}. Call skill_read with only \"skill\" to list its files.",
                    request,
                )
                SkillFileRead.Corrupt -> failure(
                    "The stored copy of $path no longer matches the approved skill revision, so it was not read.",
                    request,
                )
                is SkillFileRead.Found -> {
                    val text = decodeText(read.bytes)
                        ?: return failure("$path is not a text file, so skill_read cannot return it.", request)
                    page(request, text, buildJsonObject {
                        put("skill", request.skill)
                        put("path", path)
                    })
                }
            }
        }

        private suspend fun list(request: Request): ToolOutcome {
            val skill = catalog.active().firstOrNull { it.id == request.skill }
                ?: return failure("No skill named ${request.skill} is installed.", request)
            val listing = skill.manifest.entries.joinToString("\n") { entry ->
                entry.path + " (" + entry.size + " bytes" + (if (entry.executable) ", executable" else "") + ")"
            }
            return page(request, listing, buildJsonObject {
                put("skill", skill.id)
                put("revision", skill.digest)
                put("fileCount", skill.manifest.entries.size)
            })
        }

        private fun page(request: Request, text: String, fields: JsonObject): ToolOutcome {
            val start = request.offset ?: 0
            if (start > text.length) return failure("offset ${request.offset} is past the end (${text.length} characters).", request)
            var end = minOf(text.length, start + PAGE_CHARS)
            // Never split a surrogate pair across pages.
            if (end < text.length && end > start && Character.isHighSurrogate(text[end - 1])) end--
            val output = JsonObject(
                fields + mapOf<String, JsonElement>(
                    "offset" to JsonPrimitive(start),
                    "totalCharacters" to JsonPrimitive(text.length),
                    "content" to JsonPrimitive(text.substring(start, end)),
                    "nextOffset" to if (end < text.length) JsonPrimitive(end) else JsonNull,
                ),
            )
            return ToolOutcome(output.toString(), target = request.target, succeeded = true)
        }

        private fun failure(message: String, request: Request? = null) =
            ToolOutcome(message, target = request?.target, succeeded = false)
    }

    private class Request(val skill: String, val path: String?, val offset: Int?) {
        val target: String get() = if (path == null) skill else "$skill/$path"
    }

    private fun parse(args: JsonObject): Request? {
        if (!setOf("skill", "path", "offset").containsAll(args.keys)) return null
        val skill = (args["skill"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (skill.length > 64 || !skillName.matches(skill)) return null
        val path = when (val element = args["path"]) {
            null -> null
            is JsonPrimitive -> element.takeIf { it.isString }?.content?.takeIf { it.length <= SkillFolder.MAX_PATH_CHARS }
                ?: return null
            else -> return null
        }
        val offset = when (val element = args["offset"]) {
            null -> null
            is JsonPrimitive -> {
                if (element.isString) return null
                element.content.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            }
            is JsonArray, is JsonObject -> return null
        }
        return Request(skill, path, offset)
    }

    private fun decodeText(bytes: ByteArray): String? = try {
        bytes.decodeToString(throwOnInvalidSequence = true).takeIf { '\u0000' !in it }
    } catch (_: CharacterCodingException) {
        null
    }

    companion object {
        const val PAGE_CHARS = 24_000
        private val skillName = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
    }
}
