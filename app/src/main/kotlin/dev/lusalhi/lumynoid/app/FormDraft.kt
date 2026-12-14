package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.FormAnswer
import dev.lusalhi.lumynoid.core.FormChoice
import dev.lusalhi.lumynoid.core.FormCheck
import dev.lusalhi.lumynoid.core.FormDateTime
import dev.lusalhi.lumynoid.core.FormDates
import dev.lusalhi.lumynoid.core.FormInput
import dev.lusalhi.lumynoid.core.FormSpec
import dev.lusalhi.lumynoid.core.FormTextField
import dev.lusalhi.lumynoid.core.FormTextKind
import dev.lusalhi.lumynoid.core.asFormNumber
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Where the send of a form's answer stands. The view model keeps it, so it outlives the row and a rotation. */
internal enum class FormSendState {
    SENDING,
    SENT,
    GONE,
    NOT_SENT,
    ;

    companion object {
        fun of(result: CanvasSend): FormSendState = when (result) {
            CanvasSend.SENT, CanvasSend.ALREADY_SENT -> SENT
            CanvasSend.GONE -> GONE
            CanvasSend.INVALID, CanvasSend.FAILED -> NOT_SENT
        }
    }
}

/** What is wrong with the value of one input, as the form says it under the field. */
internal enum class FormFieldError { NUMBER, RANGE }

/**
 * What the user has filled in, by input name: a list of option values for a picker, text for a text field, a flag for a box and a date or
 * time text for a date field. An input with nothing in it has no entry. A box has an entry once it is ticked or touched, so a form of
 * boxes nobody touched cannot be sent (AD-37).
 */
internal object FormDraft {
    /** `1,000` or `25.000`: a thousand to one reader and a decimal to another, so the user has to write it without the separator. */
    private val MAYBE_THOUSANDS = Regex("""[+-]?[1-9]\d{0,2}[.,]\d{3}""")

    /** The values the form starts with. */
    fun initial(spec: FormSpec): JsonObject = JsonObject(
        buildMap {
            for (input in spec.inputs) {
                when (input) {
                    is FormChoice -> if (input.initial.isNotEmpty()) put(input.name, JsonArray(input.initial.map(::JsonPrimitive)))
                    is FormTextField -> if (input.initial.isNotEmpty()) put(input.name, JsonPrimitive(input.initial))
                    is FormCheck -> if (input.initial) put(input.name, JsonPrimitive(true))
                    is FormDateTime -> if (input.initial.isNotEmpty()) put(input.name, JsonPrimitive(input.initial))
                }
            }
        },
    )

    /** A draft from its saved text; an empty one when the text is no draft. */
    fun decode(text: String): JsonObject = parseToolArguments(text) ?: JsonObject(emptyMap())

    /** [draft] with the value of [name] set, or removed for null. */
    fun with(draft: JsonObject, name: String, value: JsonElement?): JsonObject =
        JsonObject(draft.toMutableMap().apply { if (value == null) remove(name) else put(name, value) })

    /** The answer these values make, written as the main check wants it: a number with a point. A value that does not fit stays as typed, so the check refuses it. */
    fun answer(spec: FormSpec, draft: JsonObject): JsonObject = JsonObject(
        buildMap {
            for (input in spec.inputs) {
                val value = draft[input.name] ?: continue
                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (input is FormTextField && input.kind == FormTextKind.NUMBER && text != null) {
                    put(input.name, JsonPrimitive(text.asFormNumber() ?: text))
                } else {
                    put(input.name, value)
                }
            }
        },
    )

    fun error(input: FormInput, draft: JsonObject): FormFieldError? {
        val text = (draft[input.name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (text.isEmpty()) return null
        return when (input) {
            is FormTextField -> when {
                input.kind != FormTextKind.NUMBER -> null
                text.asFormNumber() == null -> FormFieldError.NUMBER
                // A value the form started with has a point by its format, so it can only be a decimal.
                MAYBE_THOUSANDS.matches(text) && text != input.initial -> FormFieldError.NUMBER
                else -> null
            }
            is FormDateTime -> if (FormDates.problem(text, input) != null) FormFieldError.RANGE else null
            else -> null
        }
    }

    /** Send works when no field shows an error and the main check would take the answer. */
    fun canSend(spec: FormSpec, draft: JsonObject): Boolean =
        spec.inputs.none { error(it, draft) != null } && FormAnswer.clean(answer(spec, draft).toString(), spec) != null

    fun chosen(draft: JsonObject, name: String): List<String> =
        (draft[name] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    fun text(draft: JsonObject, name: String): String = (draft[name] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    fun flag(draft: JsonObject, name: String): Boolean = (draft[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
}
