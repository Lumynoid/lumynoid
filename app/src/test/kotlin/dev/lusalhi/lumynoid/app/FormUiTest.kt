package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.FormDateTime
import dev.lusalhi.lumynoid.core.FormRead
import dev.lusalhi.lumynoid.core.FormSpec
import dev.lusalhi.lumynoid.core.FormSpecs
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The form rows of the chat, the draft behind Send and the labels of an answer (AD-37). */
class FormUiTest {
    private val components = Json.parseToJsonElement(
        """[
        {"id":"root","component":"Column","children":["db","tags","note","people","agree","when"]},
        {"id":"db","component":"ChoicePicker","label":"Database","variant":"mutuallyExclusive",
         "options":[{"label":"SQLite","value":"sqlite"},{"label":"Postgres","value":"pg"}],"value":{"@path":"/db"}},
        {"id":"tags","component":"ChoicePicker","label":"Extras","variant":"multipleSelection",
         "options":[{"label":"Backup","value":"b"},{"label":"Replica","value":"r"}],"value":{"@path":"/tags"}},
        {"id":"note","component":"TextField","label":"Note","variant":"longText","value":{"@path":"/note"}},
        {"id":"people","component":"TextField","label":"People","variant":"number","value":{"@path":"/people"}},
        {"id":"agree","component":"CheckBox","label":"I agree","value":{"@path":"/agree"}},
        {"id":"when","component":"DateTimeInput","label":"When","min":"2026-01-01","value":{"@path":"/when"}}]""",
    ) as JsonArray
    private val shown = TaskEvent.FormShown("f", "t", 2L, "Setup", components)
    private val spec: FormSpec = (FormSpecs.read(components, null) as FormRead.Ok).spec

    private fun draft(vararg values: Pair<String, String>) =
        JsonObject(values.associate { (name, json) -> name to Json.parseToJsonElement(json) })

    private fun canSend(draft: JsonObject) = FormDraft.canSend(spec, draft)

    @Test
    fun theChatShowsTheFormAndMarksItAnsweredOnceItsMessageIsStored() {
        val typed = TaskEvent.UserMessage("u", "t", 1L, Origin.User, "set up")
        assertEquals(listOf(ChatRow.Event(typed), ChatRow.Form(shown)), chatRows(listOf(typed, shown)))
        val answer = TaskEvent.UserMessage("u2", "t2", 4L, Origin.Form("f"), """{"db":["pg"]}""")
        val after = chatRows(listOf(typed, shown, answer))
        val form = after[1] as ChatRow.Form
        assertTrue(form.answered)
        assertEquals("""{"db":["pg"]}""", form.answer.toString())
        assertEquals(ChatRow.Event(answer, null, shown), after[2])
        // A missing form still leaves a labelled answer, and a form that was not answered stays open.
        assertEquals(listOf(ChatRow.Event(answer, null, null)), chatRows(listOf(answer)))
        assertFalse((chatRows(listOf(typed, shown))[1] as ChatRow.Form).answered)
    }

    @Test
    fun sendIsOffUntilSomethingIsFilledIn() {
        assertFalse(canSend(FormDraft.initial(spec)))
        assertFalse(canSend(draft("note" to "\"  \"")))
        assertTrue(canSend(draft("db" to """["pg"]""")))
        assertTrue(canSend(draft("note" to "\"hi\"")))
    }

    @Test
    fun aBoxNobodyTouchedDoesNotMakeAnAnswer() {
        assertFalse(canSend(draft()))
        assertTrue(canSend(draft("agree" to "true")))
        // Unticking a box is a value the user gave.
        assertTrue(canSend(draft("agree" to "false")))
        assertEquals("""{"db":["pg"]}""", FormDraft.answer(spec, draft("db" to """["pg"]""")).toString())
    }

    @Test
    fun aBadNumberShowsAnErrorAndTurnsSendOff() {
        val bad = draft("people" to "\"abc\"", "db" to """["pg"]""")
        assertEquals(FormFieldError.NUMBER, FormDraft.error(spec.inputs[3], bad))
        assertFalse(canSend(bad))
        // A decimal comma is written as the point the check wants.
        val comma = draft("people" to "\"1,5\"", "db" to """["pg"]""")
        assertNull(FormDraft.error(spec.inputs[3], comma))
        assertTrue(canSend(comma))
        assertEquals("""{"people":"1.5"}""", FormDraft.answer(spec, draft("people" to "\"1,5\"")).toString())
    }

    @Test
    fun aDateOutsideTheRangeShowsAnError() {
        val early = draft("when" to "\"2025-05-05\"")
        assertEquals(FormFieldError.RANGE, FormDraft.error(spec.inputs[5], early))
        assertFalse(canSend(early))
        assertTrue(canSend(draft("when" to "\"2026-05-05\"")))
    }

    @Test
    fun theDraftSurvivesBeingSavedAndPresetsStartAsChosen() {
        val preset = (FormSpecs.read(components, Json.parseToJsonElement("""{"db":["sqlite"],"agree":true}""")) as FormRead.Ok).spec
        val start = FormDraft.initial(preset)
        assertEquals(listOf("sqlite"), FormDraft.chosen(start, "db"))
        assertTrue(FormDraft.flag(start, "agree"))
        assertTrue(FormDraft.canSend(preset, start))
        assertEquals(start, FormDraft.decode(start.toString()))
        assertEquals(JsonObject(emptyMap()), FormDraft.decode("not json"))
        val changed = FormDraft.with(start, "db", JsonArray(listOf(JsonPrimitive("pg"))))
        assertEquals(listOf("pg"), FormDraft.chosen(FormDraft.decode(changed.toString()), "db"))
        assertFalse("db" in FormDraft.with(start, "db", null))
    }

    @Test
    fun anAnswerIsShownUnderTheLabelsOfTheForm() {
        val lines = formLines(spec, """{"db":["pg"],"tags":["b","r"],"people":"2","agree":true,"when":"2026-12-14"}""", false, Locale.US)
        assertEquals(
            listOf(
                CanvasLine("Database", CanvasValue.Text("Postgres")),
                CanvasLine("Extras", CanvasValue.Text("• Backup\n• Replica")),
                CanvasLine("People", CanvasValue.Text("2")),
                CanvasLine("I agree", CanvasValue.Flag(true)),
                CanvasLine("When", CanvasValue.Text("Dec 14, 2026")),
            ),
            lines,
        )
        assertNull(formLines(spec, "not json", false, Locale.US))
        // Without the form the stored names are all there is.
        assertEquals(listOf("db"), formLines(null, """{"db":["pg"]}""", false, Locale.US)?.map { it.name })
        // The form is read from its stored event.
        assertEquals(spec.nodes, formSpecOf(shown)?.nodes)
        assertEquals(spec.inputs, formSpecOf(shown)?.inputs)
    }

    @Test
    fun datesAreShownAsTheUserReadsThem() {
        fun field(date: Boolean, time: Boolean) = FormDateTime("d", "d", "D", date, time)
        assertEquals("Dec 14, 2026 · 9:05 AM", formDateText(field(true, true), "2026-12-14T09:05", false, Locale.US))
        assertEquals("21:30", formDateText(field(false, true), "21:30", true, Locale.US))
        assertEquals("soon", formDateText(field(true, false), "soon", true, Locale.US))
    }

    @Test
    fun aNumberThatMayHaveAThousandsSeparatorIsNotSent() {
        val people = spec.inputs[3]
        for (unclear in listOf("1,000", "1.000", "25.000", "-25,000")) {
            val typed = draft("people" to "\"$unclear\"")
            assertEquals(unclear, FormFieldError.NUMBER, FormDraft.error(people, typed))
            assertFalse(canSend(typed))
        }
        for (clear in listOf("1000", "12,5", "0.125", "1.25", "1.0005")) assertNull(clear, FormDraft.error(people, draft("people" to "\"$clear\"")))
        // A number the form started with is a decimal, not a thousand.
        val preset = (FormSpecs.read(components, Json.parseToJsonElement("""{"people":"3.141"}""")) as FormRead.Ok).spec
        assertTrue(FormDraft.canSend(preset, FormDraft.initial(preset)))
    }

    @Test
    fun theChatStaysAtAFormUntilItIsAnsweredOrTypedPast() {
        val typed = TaskEvent.UserMessage("u", "t", 1L, Origin.User, "set up")
        val reply = TaskEvent.AssistantMessage("a", "t", 3L, "Pick one above.")
        fun index(vararg events: TaskEvent) = openFormIndex(chatRows(events.toList()))
        assertEquals(-1, index(typed, reply))
        assertEquals(1, index(typed, shown, reply))
        assertEquals(-1, index(typed, shown, reply, TaskEvent.UserMessage("u2", "t2", 4L, Origin.Form("f"), """{"db":["pg"]}""")))
        assertEquals(-1, index(typed, shown, reply, TaskEvent.UserMessage("u2", "t2", 4L, Origin.User, "Postgres")))
    }

    @Test
    fun everySendResultHasAState() {
        assertEquals(FormSendState.SENT, FormSendState.of(CanvasSend.ALREADY_SENT))
        assertEquals(FormSendState.GONE, FormSendState.of(CanvasSend.GONE))
        assertEquals(FormSendState.NOT_SENT, FormSendState.of(CanvasSend.INVALID))
        assertEquals(FormSendState.NOT_SENT, FormSendState.of(CanvasSend.FAILED))
    }

    @Test
    fun aFormWhoseJsonCannotBeReadIsNotDrawn() {
        assertNull(formSpecOf(shown.copy(components = JsonArray(emptyList()))))
    }

    @Test
    fun theToolHasItsOwnCard() {
        assertTrue(FORM_SHOW_CARD in TOOL_CARD_KEYS)
        assertEquals(R.string.tool_form_show, toolTitle(UiText(FORM_SHOW_CARD)))
        assertEquals(R.drawable.ic_lucide_list_checks, toolIcon(FORM_SHOW_CARD))
    }
}
