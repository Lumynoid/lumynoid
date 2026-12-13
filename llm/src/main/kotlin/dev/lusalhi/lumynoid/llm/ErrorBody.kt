package dev.lusalhi.lumynoid.llm

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val spaces = Regex("""\s+""")

/** The body of a refused request, or an error frame inside a stream, as the classifiers of refusals read it. */
internal class ErrorBody(body: String) {
    private val trimmed = body.trim()

    /** The body as JSON, or null when it is not a JSON object or array. */
    val json: JsonElement? = parseJson(trimmed)

    /** The text of every string in a JSON body, so escapes cannot split a phrase; any other body is used as it is. */
    val text: String = (json?.let { buildString { it.collectStrings(this) } } ?: trimmed).replace(spaces, " ")

    private fun parseJson(body: String): JsonElement? {
        if (!body.startsWith('{') && !body.startsWith('[')) return null
        return try {
            wireJson.parseToJsonElement(body)
        } catch (_: SerializationException) {
            null
        }
    }

    private fun JsonElement.collectStrings(into: StringBuilder) {
        when (this) {
            is JsonObject -> values.forEach { it.collectStrings(into) }
            is JsonArray -> forEach { it.collectStrings(into) }
            is JsonPrimitive -> if (isString) into.append(content).append('\n')
        }
    }
}
