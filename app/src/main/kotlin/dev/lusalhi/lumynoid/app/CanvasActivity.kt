package dev.lusalhi.lumynoid.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.StoredCanvas
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface CanvasPage {
    data object Loading : CanvasPage

    /** The canvas cannot be shown; [message] says why. */
    data class Unavailable(val message: Int) : CanvasPage

    data class Open(val canvas: StoredCanvas) : CanvasPage
}

/** What to show: the canvas only when it exists and [sandboxed] says this process cannot open sockets, asked before any WebView exists. */
internal suspend fun canvasPage(find: suspend () -> StoredCanvas?, sandboxed: suspend () -> Boolean): CanvasPage {
    val canvas = try {
        find()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return CanvasPage.Unavailable(R.string.canvas_unavailable)
    return if (sandboxed()) CanvasPage.Open(canvas) else CanvasPage.Unavailable(R.string.canvas_sandbox_unavailable)
}

/**
 * Shows one canvas in the nonexported, internet-denied `:preview` process (AD-18, AD-36). It is given only a canvas ID and reads the
 * page from the stored event. The bar under the page belongs to the app: the page fills it, and only the user's tap sends it.
 */
class CanvasActivity : ComponentActivity() {
    private var page by mutableStateOf<CanvasPage>(CanvasPage.Loading)
    private var bar by mutableStateOf(CanvasBarState())
    private var agentBound = false
    private val agentConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    // Reads the saved choice from disk, so this process follows a change made in the main one.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        themeOverrideFor(newBase)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LumynoidTheme {
                Surface(Modifier.fillMaxSize(), color = LumynoidTheme.colors.bg, contentColor = LumynoidTheme.colors.text) {
                    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                        val current = page
                        PreviewTopBar(
                            (current as? CanvasPage.Open)?.canvas?.event?.title.orEmpty(), ::finish, title = R.string.canvas_title,
                        )
                        when (current) {
                            CanvasPage.Loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = LumynoidTheme.colors.signal)
                            }
                            is CanvasPage.Unavailable -> PreviewUnavailable(
                                current.message, ::finish, Modifier.weight(1f), title = R.string.canvas_unavailable_title,
                            )
                            is CanvasPage.Open -> Canvas(current.canvas, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        lifecycleScope.launch { page = load() }
    }

    private suspend fun load(): CanvasPage {
        val graph = (application as LumynoidApp).graph
        val found = canvasPage(
            find = { intent.getStringExtra(CANVAS_ID)?.let { canvasId -> withContext(graph.io) { graph.data.canvas(canvasId) } } },
            sandboxed = { withContext(graph.io) { networkSocketsDenied() } && WebView.getCurrentWebViewPackage() != null },
        )
        if (found !is CanvasPage.Open) return found
        if (found.canvas.answered) {
            bar = CanvasBarState(result = CanvasSend.ALREADY_SENT)
        } else if (found.canvas.event.expects.isNotEmpty()) {
            // The answer starts a task in the main process, also when the user leaves right after Send: the service must be there to
            // go foreground for it (AD-2). Only the binding is used here; the runner is never reached from this process.
            agentBound = bindService(Intent(this, AgentService::class.java), agentConnection, Context.BIND_AUTO_CREATE)
        }
        return found
    }

    override fun onDestroy() {
        if (agentBound) unbindService(agentConnection)
        super.onDestroy()
    }

    @Composable
    private fun Canvas(canvas: StoredCanvas, modifier: Modifier) {
        val expects = canvas.event.expects
        PreviewContentCard(modifier) {
            AndroidView(
                factory = { context ->
                    createCanvasWebView(
                        context, canvas.event.id, canvas.event.html,
                        onMessage = if (expects.isEmpty()) null else { message ->
                            bar = bar.received(message, expects, SystemClock.elapsedRealtime())
                        },
                        onUnavailable = { page = CanvasPage.Unavailable(R.string.canvas_unavailable) },
                    )
                },
                modifier = Modifier.fillMaxSize(),
                onReset = null,
                onRelease = { it.destroy() },
            )
        }
        if (expects.isNotEmpty()) CanvasBar(bar, canSendHere = remember { canvasCanSend() }) { send(canvas.event) }
    }

    private fun send(canvas: TaskEvent.CanvasShown) {
        val shown = bar
        val json = shown.answer?.toString() ?: return
        if (!shown.canSend(SystemClock.elapsedRealtime())) return
        bar = shown.copy(sending = true)
        lifecycleScope.launch {
            val result = withContext((application as LumynoidApp).graph.io) { sendCanvasAnswer(applicationContext, canvas.id, json) }
            bar = bar.sent(result, canvas.expects, SystemClock.elapsedRealtime())
            // Back to the chat, which keeps the agent's service alive while it answers.
            if (result == CanvasSend.SENT) finish()
        }
    }

    companion object {
        private const val CANVAS_ID = "canvasId"

        internal fun intent(context: Context, canvasId: String) =
            Intent(context, CanvasActivity::class.java).putExtra(CANVAS_ID, canvasId)
    }
}

/** The app's own bar under a canvas: the values the page offers, exactly as they will be sent, and Send. */
@Composable
private fun CanvasBar(state: CanvasBarState, canSendHere: Boolean, onSend: () -> Unit) {
    val colors = LumynoidTheme.colors
    var now by remember(state) { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        while (state.waitMillis(now) > 0) {
            delay(state.waitMillis(now))
            now = SystemClock.elapsedRealtime()
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(16.dp).clip(LumynoidShapes.card).background(colors.fill).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(R.string.canvas_answer_title),
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            color = colors.text,
        )
        val answer = state.answer
        if (answer != null) {
            val scroll = rememberScrollState()
            Column(
                // On a phone lying down the page needs the room more; the values scroll.
                Modifier.fillMaxWidth().heightIn(max = if (LocalConfiguration.current.screenHeightDp < 480) 48.dp else 160.dp)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { CanvasLines(remember(answer) { canvasLines(answer) }) }
            // Send takes every value, so the user is told when some are out of view.
            if (scroll.canScrollForward) {
                Text(stringResource(R.string.canvas_more_values), style = MaterialTheme.typography.bodySmall, color = colors.text2)
            }
        }
        canvasNote(state, canSendHere)?.let { note ->
            Text(
                stringResource(note),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.refused || state.result == CanvasSend.FAILED) colors.error else colors.text2,
            )
        }
        if (canSendHere && !state.closed) {
            PrimaryButton(
                stringResource(if (state.sending) R.string.canvas_sending else R.string.canvas_send), onSend,
                Modifier.fillMaxWidth(), enabled = state.canSend(now),
            )
        }
    }
}

/** The line under the values that says what the bar is waiting for or what went wrong; null when the values speak for themselves. */
internal fun canvasNote(state: CanvasBarState, canSendHere: Boolean): Int? = when {
    state.result == CanvasSend.SENT || state.result == CanvasSend.ALREADY_SENT -> R.string.canvas_sent
    state.result == CanvasSend.GONE -> R.string.canvas_unavailable
    !canSendHere -> R.string.canvas_cannot_send
    state.refused -> R.string.canvas_refused
    state.result == CanvasSend.FAILED -> R.string.canvas_failed
    state.answer == null -> R.string.canvas_waiting
    else -> null
}
