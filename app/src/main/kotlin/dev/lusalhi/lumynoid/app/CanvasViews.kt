package dev.lusalhi.lumynoid.app

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.TaskEvent

/** The chat's card of one canvas (AD-36), drawn only from its stored event. A tap opens the page in its own screen. */
@Composable
internal fun CanvasCard(row: ChatRow.Canvas, onOpen: (String) -> Unit) {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, colors.borderStrong, shape)
            .clickable(role = Role.Button) { onOpen(row.event.id) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_app_window, contentDescription = null, size = 16.dp, tint = colors.text2)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.event.title, style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp), color = colors.text)
            Text(stringResource(canvasStatusRes(row)), style = MaterialTheme.typography.labelSmall, color = colors.text3)
        }
        Text(
            stringResource(R.string.preview_open_action),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, textDecoration = TextDecoration.Underline),
            color = colors.text,
        )
    }
}

internal fun canvasStatusRes(row: ChatRow.Canvas): Int = when {
    row.answered -> R.string.canvas_card_sent
    row.event.expects.isEmpty() -> R.string.canvas_card_view
    else -> R.string.canvas_card_answer
}

/** An answer the user sent from a canvas: labelled, so it never looks like something they typed (AD-23, AD-36). */
@Composable
internal fun CanvasAnswerBubble(event: TaskEvent.UserMessage, canvasTitle: String?) {
    val colors = LumynoidTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(shape = RoundedCornerShape(18.dp), color = colors.fill, contentColor = colors.text, modifier = Modifier.widthIn(max = 280.dp)) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LucideIcon(R.drawable.ic_lucide_app_window, contentDescription = null, size = 13.dp, tint = colors.text3)
                    Text(
                        if (canvasTitle == null) stringResource(R.string.canvas_from) else stringResource(R.string.canvas_from_named, canvasTitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.text3,
                    )
                }
                val lines = remember(event.id) { canvasLines(event.text) }
                if (lines == null) Text(event.text, style = MaterialTheme.typography.bodyLarge) else CanvasLines(lines)
            }
        }
    }
}

/** The values of an answer, one under the other; the bar and the chat show them the same way. */
@Composable
internal fun CanvasLines(lines: List<CanvasLine>) {
    val colors = LumynoidTheme.colors
    for (line in lines) {
        Column(Modifier.fillMaxWidth()) {
            Text(line.name, style = MaterialTheme.typography.labelSmall, color = colors.text3)
            Text(
                when (val value = line.value) {
                    CanvasValue.Empty -> stringResource(R.string.canvas_value_empty)
                    is CanvasValue.Flag -> stringResource(if (value.on) R.string.canvas_value_yes else R.string.canvas_value_no)
                    is CanvasValue.Text -> value.text
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (line.value == CanvasValue.Empty) colors.text3 else colors.text,
            )
        }
    }
}
