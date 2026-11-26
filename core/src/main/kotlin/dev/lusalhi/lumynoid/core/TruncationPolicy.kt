package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Applied only while projecting tool results into model context, before prompt sizing. */
internal object TruncationPolicy {
    private const val PREFIX_LIMIT = 4_096
    private const val SOURCE_LABEL = "Source URL: "
    private const val MARKER = "\n[Tool output truncated for model context.]"

    fun forModel(outcome: ToolOutcome): String = when (outcome.truncationHint) {
        null -> outcome.output
        TruncationHint.TEXT -> excerpt(outcome.output, outcome.sourceUrls) ?: outcome.output
        TruncationHint.FILE_CONTENT -> fileExcerpt(outcome.output)
    }

    private fun fileExcerpt(output: String): String {
        if (output.length <= PREFIX_LIMIT) return output
        val fields = try {
            Json.parseToJsonElement(output) as? JsonObject ?: return output
        } catch (_: SerializationException) {
            return output
        }
        val content = fields["content"] as? JsonPrimitive ?: return output
        if (!content.isString) return output
        val preview = excerpt(content.content) ?: return output
        return JsonObject(fields + ("content" to JsonPrimitive(preview))).toString()
    }

    private fun excerpt(text: String, sourceUrls: List<String> = emptyList()): String? {
        val truncated = text.length > PREFIX_LIMIT
        if (!truncated && sourceUrls.isEmpty()) return null
        val end = when {
            !truncated -> text.length
            Character.isSurrogatePair(text[PREFIX_LIMIT - 1], text[PREFIX_LIMIT]) -> PREFIX_LIMIT - 1
            else -> PREFIX_LIMIT
        }
        val sourceLength = sourceUrls.sumOf { SOURCE_LABEL.length + it.length + 1 }
        val markerLength = if (truncated) MARKER.length else 0
        return buildString(sourceLength + end + markerLength) {
            for (url in sourceUrls) append(SOURCE_LABEL).appendLine(url)
            append(text, 0, end)
            if (truncated) append(MARKER)
        }
    }
}
