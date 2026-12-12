package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.lusalhi.lumynoid.userland.WorkspacePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only this nonexported, internet-denied process renders untrusted HTML. */
class ArtifactHtmlActivity : ComponentActivity() {
    // Reads the saved choice from disk, so this process follows a change made in the main one.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        themeOverrideFor(newBase)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        var loading by mutableStateOf(true)
        var networkDenied by mutableStateOf(false)
        var published by mutableStateOf<PublishedArtifact?>(null)
        setContent {
            LumynoidTheme {
                Surface(Modifier.fillMaxSize(), color = LumynoidTheme.colors.bg, contentColor = LumynoidTheme.colors.text) {
                    val file = published
                    // The stored place of the file is the one this activity was started with.
                    val export = rememberArtifactExport { intent.getIntExtra(ARTIFACT_INDEX, -1).takeIf { it >= 0 } }
                    if (file != null && networkDenied) {
                        CompositionLocalProvider(LocalArtifactExport provides export) {
                            HtmlFilePreview(file.artifact, file.workspace, ::finish)
                        }
                    } else {
                        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                            PreviewTopBar(file?.artifact?.path.orEmpty(), ::finish)
                            when {
                                loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = LumynoidTheme.colors.signal)
                                }
                                file == null -> PreviewUnavailable(R.string.preview_unavailable, ::finish, Modifier.weight(1f))
                                else -> {
                                    // The file was found, so the user can still take it out even though it cannot be shown here.
                                    CompositionLocalProvider(LocalArtifactExport provides export) {
                                        ExportActions(file.artifact, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                                    }
                                    PreviewUnavailable(R.string.preview_sandbox_unavailable, ::finish, Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            published = lookupArtifact()
            networkDenied = published != null &&
                withContext(Dispatchers.IO) { networkSocketsDenied() } && WebView.getCurrentWebViewPackage() != null
            loading = false
        }
    }

    private suspend fun lookupArtifact(): PublishedArtifact? {
        val conversation = intent.getStringExtra(CONVERSATION) ?: return null
        val resultId = intent.getStringExtra(RESULT) ?: return null
        val index = intent.getIntExtra(ARTIFACT_INDEX, -1)
        return (application as LumynoidApp).graph.previewArtifact(conversation, resultId, index)
            ?.takeIf { it.artifact.isHtml() }
    }

    companion object {
        private const val CONVERSATION = "conversation"
        private const val RESULT = "result"
        private const val ARTIFACT_INDEX = "artifact_index"

        internal fun intent(context: Context, file: ArtifactIdentity, index: Int) =
            Intent(context, ArtifactHtmlActivity::class.java)
                .putExtra(CONVERSATION, file.conversationId)
                .putExtra(RESULT, file.resultEventId)
                .putExtra(ARTIFACT_INDEX, index)
    }
}

// Older or incompatible Android builds may not enforce the manifest permission at process level.
// Do not initialize a WebView if its host can create Internet sockets.
private fun networkSocketsDenied(): Boolean =
    socketDenied(OsConstants.AF_INET) && socketDenied(OsConstants.AF_INET6)

private fun socketDenied(family: Int): Boolean {
    val fd = try {
        Os.socket(family, OsConstants.SOCK_STREAM, 0)
    } catch (error: ErrnoException) {
        return error.errno == OsConstants.EPERM || error.errno == OsConstants.EACCES
    }
    Os.close(fd)
    return false
}

@Composable
private fun HtmlFilePreview(file: ArtifactIdentity, workspace: WorkspacePreview, onClose: () -> Unit) {
    val colors = LumynoidTheme.colors
    // Scripts stay off until turned on, and only for this preview.
    var javascript by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        PreviewTopBar(file.path, onClose)
        ExportActions(file, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
        key(javascript) {
            var unavailable by remember { mutableStateOf(false) }
            if (unavailable) {
                PreviewUnavailable(R.string.preview_unavailable, onClose, Modifier.weight(1f))
            } else {
                PreviewContentCard(Modifier.weight(1f)) {
                    AndroidView(
                        factory = { context ->
                            createOfflinePreviewWebView(context, file.path, javascript, workspace::read) { unavailable = true }
                        },
                        modifier = Modifier.fillMaxSize(),
                        onReset = null,
                        onRelease = { it.destroy() },
                    )
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .clip(LumynoidShapes.card)
                .background(colors.fill)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LucideIcon(R.drawable.ic_lucide_shield_check, contentDescription = null, size = 18.dp, tint = colors.text)
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.preview_open),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = colors.text,
                )
                Text(
                    stringResource(if (javascript) R.string.preview_scripts_on else R.string.preview_scripts_off),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
            LumynoidSwitch(
                checked = javascript,
                onCheckedChange = { javascript = it },
                contentDescription = stringResource(if (javascript) R.string.preview_disable_js else R.string.preview_enable_js),
            )
        }
    }
}
