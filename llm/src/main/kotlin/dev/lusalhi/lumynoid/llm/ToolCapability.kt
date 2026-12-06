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

internal fun String?.isToolRejection(): Boolean = this != null && toolRejection.matches(trim())

internal fun JsonElement?.hasToolRejectionMessage(): Boolean =
    (this as? JsonObject)?.get("message").wireStringOrNull().isToolRejection()

internal suspend fun HttpResponse.isToolRejection(): Boolean {
    if (status.value != 400 && status.value != 404 && status.value != 422) return false
    val source = bodyAsChannel().readRemaining(MAX_ERROR_BYTES + 1)
    if (source.request(MAX_ERROR_BYTES + 1)) return false
    val body = source.readString().trim()
    if (!body.startsWith('{')) return body.isToolRejection()
    val error = try {
        (wireJson.parseToJsonElement(body) as? JsonObject)?.get("error")
    } catch (_: SerializationException) {
        return false
    }
    return error.hasToolRejectionMessage()
}
