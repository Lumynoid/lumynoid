package dev.lusalhi.lumynoid.app

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The bordered row that opens a published file's offline preview: eye, "Offline preview · file name", then "Open". */
@Composable
internal fun PreviewCard(artifact: ArtifactIdentity, onOpen: (ArtifactIdentity) -> Unit) {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, colors.borderStrong, shape)
            .clickable(role = Role.Button) { onOpen(artifact) }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_eye, contentDescription = null, size = 14.dp, tint = colors.text2)
        Text(
            stringResource(R.string.preview_open_row, artifact.path),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(R.string.preview_open_action),
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, textDecoration = TextDecoration.Underline),
            color = colors.text,
        )
    }
}

@Composable
internal fun ArtifactTextDialog(artifact: ArtifactIdentity, index: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    val graph = (context.applicationContext as LumynoidApp).graph
    var loaded by remember(artifact, index) { mutableStateOf(false) }
    val text by produceState<String?>(null, graph, artifact, index) {
        value = withContext(Dispatchers.IO) {
            try {
                val published = graph.previewArtifact(artifact.conversationId, artifact.resultEventId, index)
                published?.takeIf { it.artifact == artifact }?.let {
                    it.workspace.read(it.artifact.path)?.decodeToString(throwOnInvalidSequence = true)
                }
            } catch (_: CharacterCodingException) {
                null
            }
        }
        loaded = true
    }
    val content = text
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = LumynoidTheme.colors.bg, contentColor = LumynoidTheme.colors.text) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                PreviewTopBar(artifact.path, onClose) {
                    if (!content.isNullOrEmpty()) {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        LumynoidIconButton(
                            R.drawable.ic_lucide_copy, stringResource(R.string.preview_copy_file),
                            { clipboard?.setPrimaryClip(ClipData.newPlainText(artifact.path, content)) },
                        )
                    }
                }
                when {
                    !loaded -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = LumynoidTheme.colors.signal)
                    }
                    content == null -> PreviewUnavailable(R.string.preview_unavailable, onClose, Modifier.weight(1f))
                    else -> PreviewContentCard(Modifier.weight(1f).padding(bottom = 16.dp)) {
                        if (content.isEmpty()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { PreviewMessage(R.string.preview_empty) }
                        } else {
                            val chunks = remember(content) { outputChunks(content) }
                            SelectionContainer(Modifier.fillMaxSize()) {
                                LazyColumn(contentPadding = PaddingValues(16.dp), modifier = Modifier.fillMaxSize()) {
                                    items(chunks.size) { index ->
                                        Text(chunks[index], style = LumynoidTheme.mono, color = LumynoidTheme.colors.text)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The preview's top bar: a close X, a centred "Preview" title over the file path in mono, and room for one action.
 * The X is labelled "Close" for screen readers.
 */
@Composable
internal fun PreviewTopBar(path: String, onClose: () -> Unit, action: @Composable () -> Unit = {}) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LumynoidIconButton(R.drawable.ic_lucide_x, stringResource(R.string.preview_close), onClose, iconSize = 22.dp)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.preview_title), style = MaterialTheme.typography.titleLarge, color = colors.text)
            Text(
                path,
                style = LumynoidTheme.mono.copy(fontSize = 12.sp),
                color = colors.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { action() }
    }
}

/** The bordered card, radius 14 and 16 dp from the sides, that holds the file itself. */
@Composable
internal fun PreviewContentCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(LumynoidShapes.card)
            .border(1.dp, LumynoidTheme.colors.border, LumynoidShapes.card),
    ) { content() }
}

/** The file cannot be shown here: a file-x tile, a title, why ([message]) and a way back. */
@Composable
internal fun PreviewUnavailable(
    message: Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    title: Int = R.string.preview_unavailable_title,
) {
    val colors = LumynoidTheme.colors
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(56.dp).clip(LumynoidShapes.card).background(colors.fill),
            contentAlignment = Alignment.Center,
        ) {
            LucideIcon(R.drawable.ic_lucide_file_x, contentDescription = null, size = 24.dp, tint = colors.text)
        }
        Text(
            stringResource(title),
            Modifier.padding(top = 20.dp),
            style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp, lineHeight = 24.sp),
            color = colors.text,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(message),
            Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.text2,
            textAlign = TextAlign.Center,
        )
        SecondaryButton(stringResource(R.string.preview_back), onBack, Modifier.padding(top = 20.dp))
    }
}

@Composable
internal fun PreviewMessage(message: Int) {
    Text(
        stringResource(message),
        modifier = Modifier.padding(24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = LumynoidTheme.colors.text2,
        textAlign = TextAlign.Center,
    )
}
