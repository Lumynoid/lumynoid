package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.LlmError
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The one classifier of "the request is too long" (AD-11, AD-30), for HTTP error bodies and for error frames inside a stream.
 *
 * A rate limit is never an overflow, even when it talks about tokens, and only phrases providers are known to use count: broad
 * ones such as "too many tokens" or "token limit exceeded" are left out on purpose. The number it reads is the provider's
 * maximum, never the size of the request; when the message does not name one clearly, there is none. Nothing of the message is
 * kept: the result carries the number only.
 */
internal object ContextOverflowClassifier {
    private const val NUMBER = """(\d[\d,]*)"""

    private class Phrase(val pattern: Regex, val limitGroup: Int? = null)

    private fun phrase(regex: String, limitGroup: Int? = null) =
        Phrase(Regex(regex, setOf(RegexOption.IGNORE_CASE)), limitGroup)

    private val phrases = listOf(
        // prompt is too long: 213462 tokens > 200000 maximum
        phrase("""prompt is too long: $NUMBER tokens\s*>\s*$NUMBER maximum""", 2),
        // input length and max_tokens exceed context limit: 199000 + 8192 > 200000
        phrase("""input length and max_tokens exceed context limit: $NUMBER\s*\+\s*$NUMBER\s*>\s*$NUMBER""", 3),
        // maximum context length is 8192 tokens. However, you requested 9000 tokens
        phrase("""maximum context length is $NUMBER tokens[.,]?\s*however""", 1),
        // input token count (1196265) exceeds the maximum number of tokens allowed (1048575)
        phrase("""input token count \($NUMBER\) exceeds the maximum number of tokens allowed \($NUMBER\)""", 2),
        // Prompt contains 65673 tokens ... too large for model with 32768 maximum context length
        phrase("""too large for model with $NUMBER maximum context length""", 1),
        // maximum prompt length is 131072 but the request contains 537812 tokens
        phrase("""maximum prompt length is $NUMBER but the request contains""", 1),
        // The input (9000 tokens) is longer than the model's context length (8192 tokens)
        phrase("""is longer than the model's context length \($NUMBER tokens\)""", 1),
        // request exceeds the available context size (4096 tokens)
        phrase("""exceeds the available context size \($NUMBER tokens\)""", 1),
        // Without a number: the figures in these messages, when there are any, are not the provider's maximum.
        phrase("""exceeds the context window of this model"""),
        phrase("""please reduce the length of the messages"""),
        phrase("""prompt too long; exceeded max context length"""),
        phrase("""context_length_exceeded"""),
    )

    private val notAnOverflow = Regex("""rate[\s_-]*limit|too many requests|per minute|\btpm\b""", RegexOption.IGNORE_CASE)

    private val spaces = Regex("""\s+""")

    /** The fields providers put an HTTP status in, inside an error body or frame. */
    private val statusFields = setOf("code", "status", "status_code")

    /**
     * [status] is the HTTP status, or null for a frame inside a stream; [body] is the response body or the frame. Null means this
     * is not an overflow.
     */
    fun classify(status: Int?, body: String): LlmError.ContextOverflow? {
        if (status == 429) return null
        val parsed = parseJson(body.trim())
        // The text of every string in a JSON body, so escapes cannot split a phrase; any other body is used as it is.
        val text = (if (parsed == null) body.trim() else buildString { parsed.collectStrings(this) }).replace(spaces, " ")
        if (notAnOverflow.containsMatchIn(text) || parsed?.has429() == true) return null
        for (phrase in phrases) {
            val match = phrase.pattern.find(text) ?: continue
            return LlmError.ContextOverflow(phrase.limitGroup?.let { match.groupValues[it].toLimit() })
        }
        return null
    }

    /** Below the smallest limit a user may set a figure is more likely a count of something else than a context window. */
    private fun String.toLimit(): Int? =
        replace(",", "").toIntOrNull()?.takeIf { it >= ContextLimit.MIN_MANUAL }

    /** The body as JSON, or null when it is not a JSON object or array. */
    private fun parseJson(body: String): JsonElement? {
        if (!body.startsWith('{') && !body.startsWith('[')) return null
        return try {
            wireJson.parseToJsonElement(body)
        } catch (_: SerializationException) {
            null
        }
    }

    /** A status field equal to 429, as a number or a string; a 429 anywhere else, such as in a token count, does not count. */
    private fun JsonElement.has429(): Boolean = when (this) {
        is JsonObject -> any { (key, value) ->
            (key in statusFields && value is JsonPrimitive && value.content.trim() == "429") || value.has429()
        }
        is JsonArray -> any { it.has429() }
        is JsonPrimitive -> false
    }

    private fun JsonElement.collectStrings(into: StringBuilder) {
        when (this) {
            is JsonObject -> values.forEach { it.collectStrings(into) }
            is JsonArray -> forEach { it.collectStrings(into) }
            is JsonPrimitive -> if (isString) into.append(content).append('\n')
        }
    }
}
