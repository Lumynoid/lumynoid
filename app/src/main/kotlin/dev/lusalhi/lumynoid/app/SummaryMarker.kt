package dev.lusalhi.lumynoid.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lusalhi.lumynoid.core.TaskEvent

/**
 * The chat's marker for one summary (AD-31): where the app summarized the older part of the conversation to make room. It is a
 * note like the others, and a tap opens the summary as Markdown, so the user can read what the model is carrying instead of
 * those messages. The messages themselves stay in the chat.
 */
@Composable
internal fun SummaryMarker(event: TaskEvent.ContextCompacted) {
    val colors = LumynoidTheme.colors
    var open by rememberSaveable(event.id) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { open = true }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        LucideIcon(R.drawable.ic_lucide_scroll_text, contentDescription = null, size = 13.dp, tint = colors.text3)
        Text(
            stringResource(R.string.chat_summary_marker), style = MaterialTheme.typography.labelSmall,
            color = colors.text2, textAlign = TextAlign.Center,
        )
    }
    if (open) SummaryDialog(event.summary) { open = false }
}

@Composable
private fun SummaryDialog(summary: String, onClose: () -> Unit) {
    val colors = LumynoidTheme.colors
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = colors.bg, contentColor = colors.text) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    LumynoidIconButton(R.drawable.ic_lucide_x, stringResource(R.string.preview_close), onClose, iconSize = 22.dp)
                    Text(
                        stringResource(R.string.chat_summary_title), Modifier.weight(1f).padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleLarge, color = colors.text,
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
                    SelectionContainer {
                        CompositionLocalProvider(LocalContentColor provides colors.text) {
                            AssistantMarkdown(summary, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}
