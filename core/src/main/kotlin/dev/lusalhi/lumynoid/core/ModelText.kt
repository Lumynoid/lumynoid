package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.CharacterCodingException
import java.util.Locale

/**
 * What a runner-owned tool answers when it is run with arguments that do not fit it, so nothing was done. A call refused before it
 * ran gets another text, from [TaskRunner].
 */
internal const val ARGUMENTS_DO_NOT_FIT = "This call was not run: its arguments do not fit this tool."

/** This value's text when it is a JSON string; null for anything else, a number or a flag included, and for nothing at all. */
internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The UTF-8 bytes of this text, or null when it is not valid text (a surrogate that has no partner). */
internal fun String.utf8OrNull(): ByteArray? = try {
    encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    null
}

/** At most [maxChars] characters of this text, never half of a surrogate pair. */
internal fun String.cutChars(maxChars: Int): String {
    if (length <= maxChars) return this
    var end = maxChars.coerceAtLeast(0)
    if (end > 0 && this[end - 1].isHighSurrogate()) end--
    return substring(0, end)
}

/** The number with thousands separators and the same digits on every device, so a text never depends on the phone's language. */
internal fun countText(value: Long): String = String.format(Locale.ROOT, "%,d", value)
