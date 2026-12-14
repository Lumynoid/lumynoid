package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.CanvasField
import dev.lusalhi.lumynoid.core.CanvasFieldType
import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.StoredCanvas
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The native bar under a canvas and the canvas rows of the chat (AD-36). */
class CanvasUiTest {
    private val expects = listOf(
        CanvasField("plan", CanvasFieldType.ENUM, listOf("A", "B")), CanvasField("note", CanvasFieldType.STRING),
    )

    private fun CanvasBarState.gets(message: String?, now: Long) = received(message, expects, now)

    @Test
    fun thePageFillsTheBarAndSendWaitsHalfASecondAfterEveryChange() {
        val empty = CanvasBarState()
        assertFalse(empty.canSend(10_000))
        assertEquals(R.string.canvas_waiting, canvasNote(empty, canSendHere = true))

        val first = empty.gets("""{"plan":"B"}""", 1_000)
        assertEquals("""{"plan":"B"}""", first.answer.toString())
        assertFalse(first.canSend(1_499))
        assertTrue(first.canSend(1_500))
        assertNull(canvasNote(first, canSendHere = true))

        // The same values again change nothing; other values start the wait again.
        assertEquals(first, first.gets("""{ "plan": "B" }""", 1_400))
        val second = first.gets("""{"plan":"A"}""", 2_000)
        assertFalse(second.canSend(2_499))
        assertTrue(second.canSend(2_500))
    }

    @Test
    fun anAnswerThatDoesNotFitClearsTheBar() {
        val good = CanvasBarState().gets("""{"plan":"B"}""", 0)
        for (bad in listOf(null, "Approve", """{"plan":"C"}""", """{"more":1}""", "{}", """{"note":"${"x".repeat(17_000)}"}""")) {
            val state = good.gets(bad, 1_000)
            assertNull(state.answer)
            assertFalse(state.canSend(9_000))
            assertEquals(R.string.canvas_refused, canvasNote(state, canSendHere = true))
        }
    }

    @Test
    fun theBarHoldsStillWhileSendingAndCanTryAgainAfterAFailure() {
        val shown = CanvasBarState().gets("""{"plan":"B"}""", 0)
        val sending = shown.copy(sending = true)
        assertFalse(sending.canSend(9_000))
        val changed = sending.gets("""{"plan":"A"}""", 5_000)
        assertEquals(shown.answer, changed.answer)
        assertFalse(changed.canSend(9_000))
        val failed = sending.sent(CanvasSend.FAILED, expects, 5_000)
        assertEquals(shown.copy(result = CanvasSend.FAILED), failed)
        assertTrue(failed.canSend(9_000))
        assertEquals(R.string.canvas_failed, canvasNote(failed, canSendHere = true))
        assertNull(failed.gets("""{"plan":"A"}""", 9_000).result)

        // A choice made while it was sending is what the next try sends, after the usual wait.
        val newer = changed.sent(CanvasSend.FAILED, expects, 6_000)
        assertEquals("""{"plan":"A"}""", newer.answer.toString())
        assertFalse(newer.canSend(6_499))
        assertTrue(newer.canSend(6_500))
        assertEquals(R.string.canvas_failed, canvasNote(newer, canSendHere = true))
        assertTrue(changed.sent(CanvasSend.SENT, expects, 6_000).closed)
    }

    @Test
    fun anAnswerTheMainProcessRefusesClearsTheBar() {
        val refused = CanvasBarState().gets("""{"plan":"B"}""", 0).copy(sending = true).sent(CanvasSend.INVALID, expects, 1_000)
        assertNull(refused.answer)
        assertFalse(refused.canSend(9_000))
        assertEquals(R.string.canvas_refused, canvasNote(refused, canSendHere = true))
    }

    @Test
    fun aCanvasOpensOnlyWhenItExistsAndThePageCannotReachTheNetwork() = runBlocking {
        val canvas = StoredCanvas("chat", TaskEvent.CanvasShown("c", "t", 1L, "Plans", "<p>x</p>", expects), answered = false)
        assertEquals(CanvasPage.Open(canvas), canvasPage({ canvas }, { true }))
        assertEquals(CanvasPage.Unavailable(R.string.canvas_sandbox_unavailable), canvasPage({ canvas }, { false }))
        assertEquals(CanvasPage.Unavailable(R.string.canvas_unavailable), canvasPage({ null }, { true }))
        assertEquals(CanvasPage.Unavailable(R.string.canvas_unavailable), canvasPage({ error("read failed") }, { true }))
    }

    @Test
    fun aClosedCanvasSendsNothingMore() {
        for (result in listOf(CanvasSend.SENT, CanvasSend.ALREADY_SENT, CanvasSend.GONE)) {
            val state = CanvasBarState(result = result).gets("""{"plan":"B"}""", 0)
            assertNull(state.answer)
            assertFalse(state.canSend(9_000))
            val note = if (result == CanvasSend.GONE) R.string.canvas_unavailable else R.string.canvas_sent
            assertEquals(note, canvasNote(state, canSendHere = true))
        }
        assertEquals(R.string.canvas_cannot_send, canvasNote(CanvasBarState(), canSendHere = false))
    }

    @Test
    fun theValuesAreShownWhole() {
        assertEquals(
            listOf(
                CanvasLine("a", CanvasValue.Text("x\ny")), CanvasLine("b", CanvasValue.Flag(true)), CanvasLine("c", CanvasValue.Text("true")),
                CanvasLine("d", CanvasValue.Text("-2.5e1")), CanvasLine("e", CanvasValue.Empty), CanvasLine("f", CanvasValue.Empty),
                CanvasLine("g", CanvasValue.Text("• x\n• y")),
            ),
            canvasLines("""{"a":"x\ny","b":true,"c":"true","d":-2.5e1,"e":"","f":[],"g":["x","y"]}"""),
        )
        assertNull(canvasLines("not json"))
        // One item with a line break does not look like two items.
        assertEquals(listOf(CanvasLine("g", CanvasValue.Text("• a\n    • b"))), canvasLines("""{"g":["a\n• b"]}"""))
    }

    @Test
    fun theChatShowsTheCardAndLabelsItsAnswer() {
        val shown = TaskEvent.CanvasShown("c", "t", 2L, "Plans", "<p>x</p>", expects)
        val explains = TaskEvent.CanvasShown("c2", "t", 3L, "How it works", "<p>x</p>")
        val typed = TaskEvent.UserMessage("u", "t", 1L, Origin.User, "compare")
        val before = chatRows(listOf(typed, shown, explains))
        assertEquals(listOf(ChatRow.Event(typed), ChatRow.Canvas(shown), ChatRow.Canvas(explains)), before)
        assertEquals(R.string.canvas_card_answer, canvasStatusRes(before[1] as ChatRow.Canvas))
        assertEquals(R.string.canvas_card_view, canvasStatusRes(before[2] as ChatRow.Canvas))

        val answer = TaskEvent.UserMessage("u2", "t2", 4L, Origin.Canvas("c"), """{"plan":"B"}""")
        val after = chatRows(listOf(typed, shown, explains, answer))
        assertEquals(
            listOf(ChatRow.Event(typed), ChatRow.Canvas(shown, answered = true), ChatRow.Canvas(explains), ChatRow.Event(answer, "Plans")), after,
        )
        assertEquals(R.string.canvas_card_sent, canvasStatusRes(after[1] as ChatRow.Canvas))
        // A missing canvas still leaves a labelled answer.
        assertEquals(listOf(ChatRow.Event(answer, null)), chatRows(listOf(answer)))
    }

    @Test
    fun theToolHasItsOwnCard() {
        assertTrue(CANVAS_SHOW_CARD in TOOL_CARD_KEYS)
        assertEquals(R.string.tool_canvas_show, toolTitle(UiText(CANVAS_SHOW_CARD)))
        assertEquals(R.string.tool_field_canvas_title, fieldLabel("title"))
    }
}
