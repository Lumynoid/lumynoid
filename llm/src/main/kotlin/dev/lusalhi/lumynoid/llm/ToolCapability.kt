package dev.lusalhi.lumynoid.llm

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.readString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private const val MAX_ERROR_BYTES = 8_192L

/** Only explicit model/route rejection, not tool payload validation or an unrelated 4xx. */
private val toolRejection = Regex(
    """(?:no endpoints (?:found that )?support tool use(?:\. To learn more about provider routing, visit: \S+)?|""" +
        """(?:(?:this (?:model|endpoint)|model (?:'[^']+'|"[^"]+"|[\w./:-]+)) does not support (?:tools|tool use|tool calling)|""" +
        """tools (?:are|is) not supported by this model)|""" +
        """unsupported parameter: ['"]tools['"] is not supported with this model)\.?""",
    RegexOption.IGNORE_CASE,
)

/** A provider that does not know `tool_choice` names it in its refusal (AD-26). */
internal fun String.mentionsToolChoice(): Boolean = contains("tool_choice", ignoreCase = true)

internal fun String?.isToolRejection(): Boolean = this != null && toolRejection.matches(trim())

internal fun JsonElement?.hasToolRejectionMessage(): Boolean =
    (this as? JsonObject)?.get("message").wireStringOrNull().isToolRejection()

/**
 * The body of a 400, 404, 413 or 422 answer, and of a 415 for a request with images, read once and bounded; null for any other
 * status or for a body that is too large.
 * One reader feeds every classifier of a rejected request, because a response body can be read only once.
 */
internal suspend fun HttpResponse.readRejectionBody(includeUnsupportedMedia: Boolean = false): String? {
    val value = status.value
    if (value != 400 && value != 404 && value != 413 && value != 422 && !(includeUnsupportedMedia && value == 415)) return null
    return readBoundedBody()
}

/** The body of an answer, bounded; null for one that is too large. It can be read once. */
internal suspend fun HttpResponse.readBoundedBody(): String? {
    val source = bodyAsChannel().readRemaining(MAX_ERROR_BYTES + 1)
    if (source.request(MAX_ERROR_BYTES + 1)) return null
    return source.readString().trim()
}

internal fun String.isToolRejectionBody(): Boolean {
    if (!startsWith('{')) return isToolRejection()
    val error = try {
        (wireJson.parseToJsonElement(this) as? JsonObject)?.get("error")
    } catch (_: SerializationException) {
        return false
    }
    return error.hasToolRejectionMessage()
}
