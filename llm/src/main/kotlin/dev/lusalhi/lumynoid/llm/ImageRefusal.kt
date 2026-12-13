package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmError
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The one classifier of "the provider refused a request because of its images" (AD-11, AD-33), for HTTP error bodies and for error frames
 * inside a stream. It is only asked about a request that really carried an image, and after the classifier of a refusal for length, a
 * refused `tool_choice` and a refusal of tools, so those keep their own handling.
 *
 * A refusal counts when the answer is 400, 404, 413, 415 or 422, an error frame that is not a server fault, or any error whose text
 * names images. A plain server error is an outage and not a refusal; a sign-in, quota or rate-limit error is never one. Only words
 * from a known source say that a model takes no images; everything else is an unknown refusal, which is true of the status alone, so
 * a body that was too large to read still classifies. Nothing of the message is kept.
 */
internal object ImageRefusalClassifier {
    /** Words providers are known to use for a model that takes no images. */
    private val unsupported = listOf(
        // OpenRouter, 404
        Regex("""no endpoints found that support image input""", RegexOption.IGNORE_CASE),
        // OpenAI, 400
        Regex("""image_url is only supported by certain models""", RegexOption.IGNORE_CASE),
    )

    /** "At most 1 image(s) may be provided in one request": how many images a request may hold. */
    private val count = Regex("""at most (\d+) image(?:\(s\)|s)? may be provided""", RegexOption.IGNORE_CASE)

    private val namesImages = Regex("""\bimages?\b|image_url|image input|input_image|multimodal|\bvision\b""", RegexOption.IGNORE_CASE)

    private val refusalStatuses = setOf(400, 404, 413, 415, 422)

    /** Errors that have their own handling and never mean an image was refused. */
    private val otherStatuses = setOf(401, 402, 403, 429)

    private val spaces = Regex("""\s+""")

    /**
     * [status] is the HTTP status, or the status an error frame names, or null when the frame names none; [body] is the response body,
     * or the frame, or null when it was not read. Null means this is not a refusal of images.
     */
    fun classify(status: Int?, body: String?): LlmError? {
        if (status != null && status in otherStatuses) return null
        val text = body?.let(::textOf)
        val named = text != null && namesImages.containsMatchIn(text)
        if (status != null && status !in refusalStatuses && !named) return null
        if (text != null) {
            count.find(text)?.let { match ->
                // "At most 0" is not a limit to retry under: the model takes no images, as far as this task goes.
                return LlmError.ImagesRejected(countOrSize = (match.groupValues[1].toIntOrNull() ?: 0) > 0)
            }
        }
        // A size or count refusal says nothing of the model, even when its text holds words of an unsupported one.
        if (status == 413) return LlmError.ImagesRejected(countOrSize = true)
        if (text != null && unsupported.any { it.containsMatchIn(text) }) return LlmError.ImagesUnsupported
        return LlmError.ImagesRejected(countOrSize = false)
    }

    /**
     * The status that the names of error types and codes stand for, for a frame that names no number. One table for both wire
     * formats, so a server fault, a sign-in, quota or rate-limit error keeps its own handling; a name not here is unknown.
     */
    private val statusOfName = mapOf(
        "invalid_request_error" to 400,
        "authentication_error" to 401,
        "invalid_api_key" to 401,
        "billing_error" to 402,
        "insufficient_quota" to 402,
        "permission_error" to 403,
        "not_found_error" to 404,
        "request_too_large" to 413,
        "rate_limit_error" to 429,
        "rate_limit_exceeded" to 429,
        "server_error" to 500,
        "internal_error" to 500,
        "internal_server_error" to 500,
        "api_error" to 500,
        "service_unavailable" to 503,
        "timeout" to 504,
        "timeout_error" to 504,
        "overloaded_error" to 529,
    )

    /** The status of an Anthropic error frame, from the type it names; null for a type this does not know. */
    fun statusOfAnthropicType(type: String?): Int? = type?.let { statusOfName[it.trim().lowercase()] }

    /**
     * The status an OpenAI-compatible error frame names in `code`, `status` or `status_code`, as a number or a string of digits; when it
     * names none, the status of the symbolic name in `code`, `type` or `status`. Null when the frame says nothing this knows.
     */
    fun statusOfFrame(error: JsonElement?): Int? {
        val fields = (error as? JsonObject) ?: return null
        for (key in arrayOf("code", "status", "status_code")) {
            val value = fields[key] as? JsonPrimitive ?: continue
            value.content.trim().toIntOrNull()?.let { return it }
        }
        for (key in arrayOf("code", "type", "status")) {
            val value = fields[key] as? JsonPrimitive ?: continue
            if (value.isString) statusOfAnthropicType(value.content)?.let { return it }
        }
        return null
    }

    /** The text of every string in a JSON body, so escapes cannot split a phrase; any other body is used as it is. */
    private fun textOf(body: String): String {
        val trimmed = body.trim()
        val parsed = if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
            try {
                wireJson.parseToJsonElement(trimmed)
            } catch (_: SerializationException) {
                null
            }
        } else {
            null
        }
        val text = if (parsed == null) trimmed else buildString { parsed.collectStrings(this) }
        return text.replace(spaces, " ")
    }

    private fun JsonElement.collectStrings(into: StringBuilder) {
        when (this) {
            is JsonObject -> values.forEach { it.collectStrings(into) }
            is JsonArray -> forEach { it.collectStrings(into) }
            is JsonPrimitive -> if (isString) into.append(content).append('\n')
        }
    }
}
