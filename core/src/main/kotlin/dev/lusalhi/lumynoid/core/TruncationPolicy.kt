package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/** The sizes of what a model gets of a large tool result (AD-31). */
object ToolOutputLimits {
    /** A [TruncationHint.TEXT] output longer than this many UTF-16 units reaches the model as an excerpt, and is kept in a file. */
    const val WHOLE_TEXT_CHARS = 16_000

    /** The start, and the end, an excerpt keeps of the output. */
    const val EXCERPT_PART_CHARS = 4_000

    /** The most UTF-8 bytes of a file one `shell_read_file` call returns. */
    const val FILE_READ_BYTES = 32 * 1024
}

/** True for an output the model gets as an excerpt, so one that is worth a file of its own (AD-31). */
internal val ToolOutcome.isLargeText: Boolean
    get() = truncationHint == TruncationHint.TEXT && fullOutputChars == null && output.length > ToolOutputLimits.WHOLE_TEXT_CHARS

/**
 * This result with the excerpt of a large output in its place, as the model sees it and as the log's row keeps it. A result whose
 * output is small, has no [TruncationHint.TEXT], or is an excerpt already comes back as it is.
 */
fun TaskEvent.ToolResult.withExcerpt(): TaskEvent.ToolResult =
    if (outcome.isLargeText) copy(outcome = TruncationPolicy.excerpt(outcome)) else this

/** Applied only while projecting tool results into model context, before prompt sizing. */
internal object TruncationPolicy {
    private const val SOURCE_LABEL = "Source URL: "
    private const val NOT_SAVED = "[The full output was not saved in a file.]"

    /**
     * The text of a result for the model. It comes from the excerpt form and the stored path only, so the running task, a restored
     * one and every later task send the same text, whether they hold the whole output or the row of the log.
     */
    fun forModel(result: TaskEvent.ToolResult): String = when (result.outcome.truncationHint) {
        null -> result.outcome.output
        TruncationHint.TEXT -> text(result.withExcerpt())
        TruncationHint.FILE_CONTENT -> fileContent(result.outcome.output)
    }

    /** The one place that shortens a large output: its start and end, and between them how much is left out. */
    fun excerpt(outcome: ToolOutcome): ToolOutcome {
        val full = outcome.output
        var head = ToolOutputLimits.EXCERPT_PART_CHARS
        if (full.splitsPairAt(head)) head--
        var tail = full.length - ToolOutputLimits.EXCERPT_PART_CHARS
        if (full.splitsPairAt(tail)) tail++
        val shown = buildString {
            append(full, 0, head)
            append("\n[... ").append(count(tail - head)).append(" of ").append(count(full.length)).append(" characters left out ...]\n")
            append(full, tail, full.length)
        }
        return outcome.copy(output = shown, fullOutputChars = full.length)
    }

    private fun text(result: TaskEvent.ToolResult): String {
        val outcome = result.outcome
        if (outcome.sourceUrls.isEmpty() && outcome.fullOutputChars == null) return outcome.output
        return buildString {
            for (url in outcome.sourceUrls) append(SOURCE_LABEL).append(url).append('\n')
            append(outcome.output)
            if (outcome.fullOutputChars != null) append('\n').append(fileNote(result.spillPath))
        }
    }

    private fun fileNote(path: String?): String =
        if (path == null) NOT_SAVED else "[Full output: $path. Read it in parts with shell_read_file.]"

    /**
     * A file read. Since AD-31 one read returns at most [ToolOutputLimits.FILE_READ_BYTES], so only a result of an older version,
     * which read whole files, is still shortened: to its first part, with the size and the offset a newer read would have given.
     */
    private fun fileContent(output: String): String {
        // A UTF-16 unit takes at most three UTF-8 bytes, so most results are known to fit without parsing them.
        if (output.length <= ToolOutputLimits.FILE_READ_BYTES / 3) return output
        val fields = try {
            Json.parseToJsonElement(output) as? JsonObject ?: return output
        } catch (_: SerializationException) {
            return output
        }
        val content = (fields["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return output
        val bytes = content.encodeToByteArray()
        if (bytes.size <= ToolOutputLimits.FILE_READ_BYTES) return output
        var end = ToolOutputLimits.FILE_READ_BYTES
        while (bytes[end].toInt() and 0xC0 == 0x80) end--
        return JsonObject(
            fields + mapOf(
                "content" to JsonPrimitive(bytes.decodeToString(0, end)),
                "size" to JsonPrimitive(bytes.size),
                "nextOffset" to JsonPrimitive(end),
            ),
        ).toString()
    }

    private fun String.splitsPairAt(index: Int): Boolean = Character.isSurrogatePair(this[index - 1], this[index])

    /** The same digits on every device, so the text never depends on the phone's language. */
    private fun count(value: Int): String = String.format(Locale.ROOT, "%,d", value)
}
