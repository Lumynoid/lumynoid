package dev.lusalhi.lumynoid.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.userland.ExportCopy
import dev.lusalhi.lumynoid.userland.ExportRejection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the export sheet of the open chat offers, only ever by the user's tap (AD-33). */
internal class ChatExport(val share: () -> Unit = {}, val save: () -> Unit = {})

private val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

/** The name of an exported chat: a time and never the title, which can say what the chat is about. */
internal fun chatExportName(atMillis: Long): String = "lumynoid-chat-${FILE_TIME.format(Instant.ofEpochMilli(atMillis))}.txt"

private const val WRITE_CHARS = 8 * 1024

/**
 * Gives [text] as a file. Null, a chat that is gone or cannot be read, is refused. The text is measured and written in parts, so a
 * long chat is not in memory a second time as bytes.
 */
internal fun textSource(text: String?) = ExportSource { _, limit, out ->
    if (text == null) return@ExportSource ExportCopy.Refused(ExportRejection.UNAVAILABLE)
    val size = text.utf8Size()
    if (size > limit) return@ExportSource ExportCopy.Refused(ExportRejection.TOO_BIG)
    val writer = out.writer()
    text.chunkedSequence(WRITE_CHARS).forEach(writer::write)
    writer.flush()
    ExportCopy.Copied(size)
}

private fun String.utf8Size(): Long = sumOf { char ->
    when {
        char.code < 0x80 -> 1L
        // Each half of a surrogate pair stands for two of its four bytes.
        char.code < 0x800 || char.isSurrogate() -> 2L
        else -> 3L
    }
}

/** Reads the chat from its log and not from the screen, so the file is the same whatever the screen shows. Null when it cannot be read. */
private suspend fun transcriptOf(context: Context, graph: AppGraph, conversationId: String): String? = withContext(graph.io) {
    try {
        val conversation = graph.data.conversations.observeAll().first().firstOrNull { it.id == conversationId } ?: return@withContext null
        val info = TranscriptInfo(
            env = CrashHandler.environment(context),
            exportedAtMillis = System.currentTimeMillis(),
            conversationId = conversationId,
            title = conversation.title,
            providerNames = graph.data.providerConfigs.providers().associate { it.id to it.name },
        )
        chatTranscript(info, graph.data.events.history(conversationId))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/** The Share and Save of the chat [conversationId]. A Save's target survives the activity being recreated, as that of a file does. */
@Composable
internal fun rememberChatExport(conversationId: String?): ChatExport {
    val context = LocalContext.current
    val graph = remember(context) { (context.applicationContext as LumynoidApp).graph }
    val scope = rememberCoroutineScope()
    // The chat being saved while the picker is open; the chat on the screen may be another one when it returns.
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(CreateDocumentOfType()) { uri: Uri? ->
        val target = saving
        saving = null
        if (uri != null && target != null) {
            graph.exportScope.launch {
                val text = transcriptOf(context.applicationContext, graph, target)
                // The user may have named the document anything, so the source gets no path.
                saveCopy(context.applicationContext, graph, path = "", uri, isAvailable = { text != null }, source = textSource(text))
            }
        }
    }
    return remember(graph, scope, picker, conversationId) {
        if (conversationId == null) return@remember ChatExport()
        ChatExport(
            share = {
                scope.launch {
                    val text = transcriptOf(context, graph, conversationId)
                    shareCopy(context, graph, chatExportName(System.currentTimeMillis()), textSource(text))
                }
            },
            save = {
                if (saving == null) {
                    saving = conversationId
                    try {
                        picker.launch(chatExportName(System.currentTimeMillis()) to "text/plain")
                    } catch (_: ActivityNotFoundException) {
                        saving = null
                        scope.launch { toast(context, R.string.export_save_failed) }
                    }
                }
            },
        )
    }
}

/** Says what the file holds before it can leave the app, then offers Save and Share. */
@Composable
internal fun ChatExportSheet(export: ChatExport, onDismiss: () -> Unit) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(R.string.chat_export_title),
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                color = colors.text,
            )
            Text(stringResource(R.string.chat_export_body), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text2)
            Text(stringResource(R.string.chat_export_warning), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SecondaryButton(
                    stringResource(R.string.preview_save), { close { onDismiss(); export.save() } }, Modifier.weight(1f),
                    icon = R.drawable.ic_lucide_download,
                )
                PrimaryButton(
                    stringResource(R.string.preview_share), { close { onDismiss(); export.share() } }, Modifier.weight(1f),
                    icon = R.drawable.ic_lucide_share_2,
                )
            }
        }
    }
}
