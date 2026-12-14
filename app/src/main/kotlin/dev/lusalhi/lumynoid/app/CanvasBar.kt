package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.CanvasAnswer
import dev.lusalhi.lumynoid.core.CanvasField
import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What the native bar under a canvas shows and whether its Send works (AD-36). The page only fills [answer]; the user's tap sends it.
 * While [sending] the bar holds still, so the values on screen are the values that go; a newer message of the page waits in [held].
 */
internal data class CanvasBarState(
    val answer: JsonObject? = null,
    /** The page's last message could not be used. */
    val refused: Boolean = false,
    /** When the shown values last changed, in the caller's elapsed time. */
    val changedAt: Long = 0,
    val sending: Boolean = false,
    val held: HeldMessage? = null,
    /** What became of the last tap on Send; null before one. */
    val result: CanvasSend? = null,
) {
    /** The canvas was answered, now or before, or it is gone: nothing more can be sent. */
    val closed: Boolean get() = result == CanvasSend.SENT || result == CanvasSend.ALREADY_SENT || result == CanvasSend.GONE

    /** A message of the page, or null for one that is not text. The same values again change nothing, so they do not hold Send back. */
    fun received(message: String?, expects: List<CanvasField>, now: Long): CanvasBarState {
        if (closed) return this
        if (sending) return copy(held = HeldMessage(message))
        val next = message?.let { CanvasAnswer.clean(it, expects) }
        if (next != null && next == answer) return this
        return CanvasBarState(next, refused = next == null, changedAt = now)
    }

    /** The send ended. When the canvas is still open, the bar shows what the page says by now, so a next try never sends an older choice. */
    fun sent(result: CanvasSend, expects: List<CanvasField>, now: Long): CanvasBarState {
        val ended = if (result == CanvasSend.INVALID) CanvasBarState(refused = true, changedAt = now) else copy(sending = false, held = null)
        val done = ended.copy(result = result)
        if (held == null || done.closed) return done
        return done.received(held.message, expects, now).copy(result = result)
    }

    /** How long Send still waits after a change, so a tap aimed at something else cannot send what just appeared. */
    fun waitMillis(now: Long): Long = (changedAt + SEND_DELAY_MILLIS - now).coerceIn(0, SEND_DELAY_MILLIS)

    fun canSend(now: Long): Boolean = answer != null && !sending && !closed && waitMillis(now) == 0L

    private companion object {
        const val SEND_DELAY_MILLIS = 500L
    }
}

/** A message of the page that came while an answer was being sent; [message] is null for one that is not text. */
internal data class HeldMessage(val message: String?)

/** One value of an answer as the bar and the chat show it. */
internal data class CanvasLine(val name: String, val value: CanvasValue)

internal sealed interface CanvasValue {
    data object Empty : CanvasValue
    data class Flag(val on: Boolean) : CanvasValue
    data class Text(val text: String) : CanvasValue
}

internal fun canvasLines(answer: JsonObject): List<CanvasLine> = answer.map { (name, value) -> CanvasLine(name, canvasValue(value)) }

/** The lines of a stored canvas answer, or null when the text is not one. */
internal fun canvasLines(text: String): List<CanvasLine>? =
    parseToolArguments(text)?.let(::canvasLines)

internal fun canvasValue(value: JsonElement): CanvasValue = when (value) {
    is JsonPrimitive -> when {
        !value.isString && (value.content == "true" || value.content == "false") -> CanvasValue.Flag(value.content == "true")
        value.content.isEmpty() -> CanvasValue.Empty
        else -> CanvasValue.Text(value.content)
    }
    is JsonArray ->
        // The later lines of an item are set in, so one item never looks like two.
        if (value.isEmpty()) {
            CanvasValue.Empty
        } else {
            CanvasValue.Text(value.joinToString("\n") { "• " + (it as? JsonPrimitive)?.content.orEmpty().replace("\n", "\n    ") })
        }
    is JsonObject -> CanvasValue.Text(value.toString())
}
