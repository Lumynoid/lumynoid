package dev.lusalhi.lumynoid.app

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.FormCheck
import dev.lusalhi.lumynoid.core.FormChoice
import dev.lusalhi.lumynoid.core.FormColumn
import dev.lusalhi.lumynoid.core.FormDateTime
import dev.lusalhi.lumynoid.core.FormDates
import dev.lusalhi.lumynoid.core.FormNode
import dev.lusalhi.lumynoid.core.FormRead
import dev.lusalhi.lumynoid.core.FormSpec
import dev.lusalhi.lumynoid.core.FormSpecs
import dev.lusalhi.lumynoid.core.FormText
import dev.lusalhi.lumynoid.core.FormTextField
import dev.lusalhi.lumynoid.core.FormTextKind
import dev.lusalhi.lumynoid.core.FormTextStyle
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.Locale

/** The corners of the ripple of an option row. */
private val OptionShape = RoundedCornerShape(10.dp)

/** The spec of a stored form, or null when its JSON can no longer be read (AD-37). Everything on screen is drawn from this and nothing else. */
internal fun formSpecOf(event: TaskEvent.FormShown): FormSpec? =
    (FormSpecs.read(event.components, event.dataModel) as? FormRead.Ok)?.spec

/**
 * A question the agent asked, drawn in the chat from its stored event (AD-37). The app's own line says who asks, and everything the model
 * wrote is plain text inside native controls. The user sends it once with the app's Send; unsent choices survive scrolling and rotation.
 */
@Composable
internal fun FormCard(row: ChatRow.Form, send: FormSendState?, onSend: (formId: String, json: String) -> Unit) {
    val colors = LumynoidTheme.colors
    val shape = LumynoidShapes.card
    val spec = remember(row.event) { formSpecOf(row.event) }
    Column(
        Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.borderStrong, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LucideIcon(R.drawable.ic_lucide_list_checks, contentDescription = null, size = 14.dp, tint = colors.text3)
            Text(stringResource(R.string.form_asking), style = MaterialTheme.typography.labelSmall, color = colors.text3)
        }
        Text(row.event.title, style = MaterialTheme.typography.titleMedium, color = colors.text)
        if (spec == null) {
            InfoLine(R.drawable.ic_lucide_info, stringResource(R.string.form_unreadable))
        } else {
            FormBody(row, spec, send, onSend)
        }
    }
}

@Composable
private fun FormBody(row: ChatRow.Form, spec: FormSpec, send: FormSendState?, onSend: (formId: String, json: String) -> Unit) {
    val colors = LumynoidTheme.colors
    // Saved as text: the draft is kept while the row is scrolled away and across a rotation.
    var saved by rememberSaveable(row.event.id) { mutableStateOf(FormDraft.initial(spec).toString()) }
    val draft = remember(saved) { FormDraft.decode(saved) }
    val sending = send == FormSendState.SENDING
    val answered = row.answered || send == FormSendState.SENT
    val gone = send == FormSendState.GONE
    val locked = answered || gone || sending
    val values = row.answer ?: draft
    val canSend = !locked && FormDraft.canSend(spec, values)

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (node in spec.nodes) {
            FormNodeView(node, values, enabled = !locked) { name, value -> saved = FormDraft.with(draft, name, value).toString() }
        }
    }
    val closed = when {
        answered -> FormSendState.SENT
        gone -> FormSendState.GONE
        else -> null
    }
    AnimatedContent(closed, transitionSpec = { swapTransition() }, label = "form-end") { end ->
        when (end) {
            FormSendState.SENT -> InfoLine(R.drawable.ic_lucide_check, stringResource(R.string.form_sent), Modifier.fillMaxWidth())
            FormSendState.GONE -> InfoLine(R.drawable.ic_lucide_info, stringResource(R.string.form_gone), Modifier.fillMaxWidth())
            else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (send == FormSendState.NOT_SENT) {
                    Text(stringResource(R.string.form_not_sent), style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                PrimaryButton(
                    // Once it is sent, this end is fading away: it keeps the words it had.
                    text = stringResource(if (sending || answered) R.string.form_sending else R.string.form_send),
                    onClick = { onSend(row.event.id, FormDraft.answer(spec, values).toString()) },
                    modifier = Modifier.align(Alignment.End),
                    enabled = canSend,
                )
                Text(stringResource(R.string.form_type_hint), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
    }
}

@Composable
private fun FormNodeView(node: FormNode, values: JsonObject, enabled: Boolean, onChange: (String, JsonElement?) -> Unit) {
    val colors = LumynoidTheme.colors
    when (node) {
        is FormColumn -> Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            for (child in node.children) FormNodeView(child, values, enabled, onChange)
        }
        is FormText -> Text(
            node.text,
            style = when (node.style) {
                FormTextStyle.HEADING -> MaterialTheme.typography.titleMedium
                FormTextStyle.BODY -> MaterialTheme.typography.bodyLarge
                FormTextStyle.CAPTION -> MaterialTheme.typography.bodySmall
            },
            color = if (node.style == FormTextStyle.CAPTION) colors.text3 else colors.text,
        )
        is FormChoice -> FormChoiceView(node, values, enabled, onChange)
        is FormTextField -> {
            val error = FormDraft.error(node, values)
            OnboardingField(
                label = node.label,
                value = FormDraft.text(values, node.name),
                onValueChange = { typed ->
                    val text = typed.take(FormSpecs.MAX_TEXT_CHARS).let { if (node.kind == FormTextKind.LONG) it else it.replace('\n', ' ') }
                    onChange(node.name, if (text.isEmpty()) null else JsonPrimitive(text))
                },
                errorText = if (error == null) null else stringResource(R.string.form_error_number),
                enabled = enabled,
                minLines = if (node.kind == FormTextKind.LONG) 3 else 1,
                keyboardOptions = if (node.kind == FormTextKind.NUMBER) KeyboardOptions(keyboardType = KeyboardType.Decimal) else SentenceKeyboard,
            )
        }
        is FormCheck -> {
            val on = FormDraft.flag(values, node.name)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(OptionShape)
                    .toggleable(on, enabled, Role.Checkbox) { onChange(node.name, JsonPrimitive(it)) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Mark(on, round = false)
                Text(node.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = if (enabled || on) colors.text else colors.text3)
            }
        }
        is FormDateTime -> FormDateTimeView(node, values, enabled, onChange)
    }
}

/** The box or circle in front of an option: signal when chosen. The row around it carries the role and the focus. */
@Composable
private fun Mark(on: Boolean, round: Boolean) {
    val colors = LumynoidTheme.colors
    val shape = if (round) CircleShape else RoundedCornerShape(6.dp)
    val fill by animateColorAsState(if (on) colors.signal else colors.bg, LumynoidMotion.standard(LumynoidMotion.SHORT), label = "mark-fill")
    val edge by animateColorAsState(if (on) colors.signal else colors.borderStrong, LumynoidMotion.standard(LumynoidMotion.SHORT), label = "mark-edge")
    Box(
        Modifier
            .size(22.dp)
            .clip(shape)
            .background(fill)
            .border(1.5.dp, edge, shape),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(on, enter = fadeIn() + scaleIn(LumynoidMotion.snappy()), exit = fadeOut(tween(LumynoidMotion.SHORT))) {
            if (round) {
                Box(Modifier.size(8.dp).background(colors.onSignal, CircleShape))
            } else {
                LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 14.dp, tint = colors.onSignal)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FormChoiceView(node: FormChoice, values: JsonObject, enabled: Boolean, onChange: (String, JsonElement?) -> Unit) {
    val colors = LumynoidTheme.colors
    val chosen = FormDraft.chosen(values, node.name)
    fun pick(value: String) {
        val next = when {
            value in chosen -> chosen - value
            node.multiple -> chosen + value
            else -> listOf(value)
        }
        onChange(node.name, if (next.isEmpty()) null else JsonArray(next.map(::JsonPrimitive)))
    }
    val role = if (node.multiple) Role.Checkbox else Role.RadioButton
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(node.label, style = MaterialTheme.typography.labelMedium, color = colors.text2)
        if (node.chips) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in node.options) {
                    val on = option.value in chosen
                    val fill by animateColorAsState(if (on) colors.signal else colors.bg, LumynoidMotion.standard(), label = "chip-fill")
                    val edge by animateColorAsState(if (on) colors.signal else colors.borderStrong, LumynoidMotion.standard(), label = "chip-edge")
                    Box(
                        Modifier
                            .heightIn(min = 40.dp)
                            .clip(CircleShape)
                            .background(fill)
                            .border(1.dp, edge, CircleShape)
                            .selectable(on, enabled, role) { pick(option.value) }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            option.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (on) colors.onSignal else if (enabled) colors.text else colors.text3,
                        )
                    }
                }
            }
        } else {
            for (option in node.options) {
                val on = option.value in chosen
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(OptionShape)
                        .selectable(on, enabled, role) { pick(option.value) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Mark(on, round = !node.multiple)
                    Text(
                        option.label,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (enabled || on) colors.text else colors.text3,
                    )
                }
            }
        }
    }
}

@Composable
private fun FormDateTimeView(node: FormDateTime, values: JsonObject, enabled: Boolean, onChange: (String, JsonElement?) -> Unit) {
    val context = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(context)
    val value = FormDraft.text(values, node.name)
    // 0: closed, 1: the date dialog, 2: the time dialog. A date picked first waits for its time.
    var step by rememberSaveable { mutableIntStateOf(0) }
    var pendingDate by rememberSaveable { mutableStateOf("") }
    val valueDate = if (node.date) value.substringBefore('T').takeIf { it.length == 10 } else null
    val valueTime = if (node.time) (if (node.date) value.substringAfter('T', "") else value).takeIf { it.length == 5 } else null

    if (step == 1 && enabled) {
        val seed = (valueDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: LocalDate.now())
            .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        ScheduleDatePickerDialog(
            initialUtcMillis = seed,
            onDismiss = { step = 0 },
            onConfirm = { picked ->
                val date = pickedLocalDate(picked).toString()
                if (node.time) {
                    pendingDate = date
                    step = 2
                } else {
                    step = 0
                    onChange(node.name, JsonPrimitive(date))
                }
            },
        )
    }
    if (step == 2 && enabled) {
        ScheduleTimePickerDialog(
            initialHour = valueTime?.substringBefore(':')?.toIntOrNull() ?: 9,
            initialMinute = valueTime?.substringAfter(':')?.toIntOrNull() ?: 0,
            is24Hour = is24Hour,
            onDismiss = { step = 0 },
            onConfirm = { hour, minute ->
                step = 0
                val time = "%02d:%02d".format(Locale.ROOT, hour, minute)
                onChange(node.name, JsonPrimitive(if (node.date) "${pendingDate}T$time" else time))
            },
        )
    }
    fun readable(text: String) = formDateText(node, text, is24Hour, Locale.getDefault())
    val shown = if (value.isEmpty()) stringResource(R.string.form_choose) else readable(value)
    val min = node.min?.let(::readable)
    val max = node.max?.let(::readable)
    val errorText = when {
        FormDraft.error(node, values) == null -> null
        min != null && max != null -> stringResource(R.string.form_error_between, min, max)
        min != null -> stringResource(R.string.form_error_min, min)
        else -> stringResource(R.string.form_error_max, max.orEmpty())
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PickerField(
            label = node.label,
            icon = if (node.date) R.drawable.ic_lucide_calendar_clock else R.drawable.ic_lucide_clock,
            value = shown,
            onClick = { step = if (node.date) 1 else 2 },
            enabled = enabled,
            errorText = errorText,
        )
        if (enabled && value.isNotEmpty()) SmallPill(stringResource(R.string.form_clear), onClick = { onChange(node.name, null) })
    }
}

/** [value] of a date field as the user reads it, or as it is when it is not in the field's format. */
internal fun formDateText(field: FormDateTime, value: String, is24Hour: Boolean, locale: Locale): String {
    if (!FormDates.fits(value, field.date, field.time)) return value
    val date = if (field.date) Formatters.formatDate(LocalDate.parse(value.substringBefore('T')), locale) else null
    val time = if (field.time) {
        LocalTime.parse(value.substringAfter('T')).let { Formatters.formatTime(it.hour, it.minute, is24Hour, locale) }
    } else {
        null
    }
    return listOfNotNull(date, time).joinToString(" · ")
}

/** An answer the user sent from a form: labelled, so it never looks like something they typed (AD-23, AD-37). It shows the labels the form had. */
@Composable
internal fun FormAnswerBubble(event: TaskEvent.UserMessage, form: TaskEvent.FormShown?) {
    val colors = LumynoidTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(shape = RoundedCornerShape(18.dp), color = colors.fill, contentColor = colors.text, modifier = Modifier.widthIn(max = 280.dp)) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LucideIcon(R.drawable.ic_lucide_list_checks, contentDescription = null, size = 13.dp, tint = colors.text3)
                    Text(
                        if (form == null) stringResource(R.string.form_from) else stringResource(R.string.form_from_named, form.title),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.text3,
                    )
                }
                val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
                val lines = remember(event.id, form, is24Hour) { formLines(form?.let(::formSpecOf), event.text, is24Hour, Locale.getDefault()) }
                if (lines == null) Text(event.text, style = MaterialTheme.typography.bodyLarge) else CanvasLines(lines)
            }
        }
    }
}

/** The values of a stored form answer as the form showed them: the labels of its inputs and of the options chosen, and readable dates. */
internal fun formLines(spec: FormSpec?, text: String, is24Hour: Boolean, locale: Locale): List<CanvasLine>? {
    val answer = parseToolArguments(text) ?: return null
    if (spec == null) return canvasLines(answer)
    return spec.inputs.mapNotNull { input ->
        val value = answer[input.name] ?: return@mapNotNull null
        if (input is FormDateTime && value is JsonPrimitive) {
            return@mapNotNull CanvasLine(input.label, CanvasValue.Text(formDateText(input, value.content, is24Hour, locale)))
        }
        if (input !is FormChoice) return@mapNotNull CanvasLine(input.label, canvasValue(value))
        val labels = (value as? JsonArray).orEmpty().map { item ->
            val chosen = (item as? JsonPrimitive)?.content
            input.options.firstOrNull { it.value == chosen }?.label ?: chosen.orEmpty()
        }
        CanvasLine(input.label, canvasValue(if (input.multiple) JsonArray(labels.map(::JsonPrimitive)) else JsonPrimitive(labels.firstOrNull().orEmpty())))
    }
}
