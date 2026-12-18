package dev.lusalhi.lumynoid.app

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.ProcessStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/*
 * The local server preview (AD-29): a RUNNING background process of the open chat that declared a port opens
 * `http://localhost:<port>/` in a WebView. The WebView lives in the `:serverpreview` process, which keeps INTERNET; the file
 * preview in `:preview` still denies it (AD-18). That process never touches the graph: it learns the port from the main
 * process through [ServerPreviewProvider] and is told to close through a broadcast.
 */

/** True when a top-level navigation to [url] stays on this device's own loopback: `http` or `https`, host `localhost` or `127.0.0.1`, no user-info. */
internal fun isLoopbackNavigation(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return false
    }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return false
    if (uri.rawUserInfo != null) return false
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    return host == "localhost" || host == "127.0.0.1"
}

/** The ids of the processes that are RUNNING in [all]. */
internal fun runningProcessIds(all: List<BackgroundProcess>): Set<String> =
    all.filter { it.status is ProcessStatus.Running }.mapTo(HashSet()) { it.processId }

/** The ids that were RUNNING before ([previouslyRunning]) and no longer are in [current]: they ended, were stopped, or vanished. */
internal fun endedProcessIds(previouslyRunning: Set<String>, current: List<BackgroundProcess>): Set<String> =
    previouslyRunning - runningProcessIds(current)

private const val PROVIDER_SUFFIX = ".serverpreview"
private const val ENDED_ACTION_SUFFIX = ".action.SERVER_PREVIEW_ENDED"
private const val METHOD_PORT = "port"
private const val KEY_PORT = "port"
private const val EXTRA_PROCESS_ID = "processId"

private fun providerUri(context: Context): Uri =
    Uri.Builder().scheme("content").authority(context.packageName + PROVIDER_SUFFIX).build()

/** Main process: tells every open preview of [processId] to close. The broadcast is explicit to this app and nonexported. */
internal fun sendServerPreviewEnded(context: Context, processId: String) {
    context.sendBroadcast(
        Intent(context.packageName + ENDED_ACTION_SUFFIX).setPackage(context.packageName).putExtra(EXTRA_PROCESS_ID, processId),
    )
}

/**
 * `:serverpreview`: the port of [processId], asked of the main process, or null when it is not a RUNNING process with a port,
 * or the main process cannot answer. Blocks: call it off the main thread. It may start the main process, which then answers null.
 */
private fun askServerPreviewPort(context: Context, processId: String): Int? = try {
    context.contentResolver.call(providerUri(context), METHOD_PORT, processId, null)
        ?.takeIf { it.containsKey(KEY_PORT) }
        ?.getInt(KEY_PORT)
} catch (_: RuntimeException) {
    null
}

/**
 * Main process only, not exported. Answers one question: the port of a RUNNING background process. It reads the registry only
 * if the userland runtime already exists, so a call never builds it.
 */
class ServerPreviewProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_PORT || arg == null) return null
        val app = context?.applicationContext as? LumynoidApp ?: return null
        val port = app.graph.runningServerPortOf(arg)
        return Bundle().apply { if (port != null) putInt(KEY_PORT, port) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

private sealed interface ServerPage {
    data object Loading : ServerPage

    data object NotRunning : ServerPage

    data class Open(val port: Int) : ServerPage
}

/** The only host of the local server preview: not exported, in its own process, and given nothing but a process id. */
class ServerPreviewActivity : ComponentActivity() {
    private var page by mutableStateOf<ServerPage>(ServerPage.Loading)
    private var canGoBack by mutableStateOf(false)
    private var webView: WebView? = null
    private var processId: String? = null
    private var receiver: BroadcastReceiver? = null

    // Reads the saved choice from disk, so this process follows a change made in the main one.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        themeOverrideFor(newBase)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(PROCESS_ID)
        if (id == null) {
            finish()
            return
        }
        processId = id
        // Not again when Android recreates the screen: the same intent comes back, and the page has written data since.
        if (savedInstanceState == null && intent.getBooleanExtra(CLEAR_WEB_DATA, false)) clearWebData()
        // Registered before the first ask: a stop after the ask is a broadcast, a stop before it is a null answer.
        val ended = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra(EXTRA_PROCESS_ID) == id) finish()
            }
        }
        receiver = ended
        ContextCompat.registerReceiver(
            this, ended, IntentFilter(packageName + ENDED_ACTION_SUFFIX), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        setContent {
            LumynoidTheme {
                Surface(Modifier.fillMaxSize(), color = LumynoidTheme.colors.bg, contentColor = LumynoidTheme.colors.text) {
                    val current = page
                    BackHandler(enabled = current is ServerPage.Open && canGoBack) { webView?.goBack() }
                    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                        PreviewTopBar(
                            if (current is ServerPage.Open) "localhost:${current.port}" else "",
                            ::finish,
                        ) {
                            if (current is ServerPage.Open) {
                                LumynoidIconButton(
                                    R.drawable.ic_lucide_rotate_cw,
                                    stringResource(R.string.server_preview_reload),
                                    ::reload,
                                )
                            }
                        }
                        when (current) {
                            ServerPage.Loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = LumynoidTheme.colors.signal)
                            }
                            ServerPage.NotRunning -> PreviewUnavailable(
                                R.string.server_preview_not_running,
                                ::finish,
                                Modifier.weight(1f),
                                title = R.string.server_preview_unavailable_title,
                            )
                            is ServerPage.Open -> PreviewContentCard(Modifier.weight(1f)) {
                                AndroidView(
                                    factory = { context ->
                                        createServerPreviewWebView(context, current.port, { canGoBack = it }, ::finish)
                                            .also { webView = it }
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                    onReset = null,
                                    onRelease = {
                                        webView = null
                                        it.destroy()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            val port = askPort()
            page = if (port == null) ServerPage.NotRunning else ServerPage.Open(port)
        }
    }

    // A dead main process sends no broadcast, so coming back to the screen asks again.
    override fun onResume() {
        super.onResume()
        if (page is ServerPage.Open) lifecycleScope.launch { if (askPort() == null) finish() }
    }

    override fun onDestroy() {
        receiver?.let(::unregisterReceiver)
        receiver = null
        super.onDestroy()
    }

    // Every preview shares one WebView data folder and the origin http://localhost:<port> (Vite always picks 5173). The main
    // process decides when another server's data must go and removes the folders on disk before it opens this screen (see
    // ServerPreviewData). Only when that failed does it ask for this clear, which does not reach a service worker.
    private fun clearWebData() {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }

    private fun reload() {
        lifecycleScope.launch { if (askPort() == null) finish() else webView?.reload() }
    }

    private suspend fun askPort(): Int? {
        val id = processId ?: return null
        // This activity runs in the `:serverpreview` process, which never builds the app graph, so it names the dispatcher itself.
        return withContext(Dispatchers.IO) { askServerPreviewPort(applicationContext, id) }
    }

    companion object {
        private const val PROCESS_ID = "processId"
        private const val CLEAR_WEB_DATA = "clearWebData"

        /** The only way to open this screen; [clearWebData] asks it to clear the shared web data itself, the fallback of a failed wipe. */
        internal fun intent(context: Context, processId: String, clearWebData: Boolean = false) =
            Intent(context, ServerPreviewActivity::class.java)
                .putExtra(PROCESS_ID, processId)
                .putExtra(CLEAR_WEB_DATA, clearWebData)
    }
}

/**
 * The WebView of one local server: JavaScript and DOM storage on, no file or content access, no JS bridge, no extra windows,
 * and no download or file-chooser handler. Internet sub-resources load. Only [isLoopbackNavigation] pages open at top level;
 * anything else is refused here and never handed to another app. A render crash calls [onRenderGone].
 */
@SuppressLint("SetJavaScriptEnabled")
private fun createServerPreviewWebView(
    context: Context,
    port: Int,
    onCanGoBack: (Boolean) -> Unit,
    onRenderGone: () -> Unit,
): WebView = fullSizeWebView(context).apply {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        allowUniversalAccessFromFileURLs = false
    }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !isLoopbackNavigation(request.url.toString())

        @Suppress("OVERRIDE_DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !isLoopbackNavigation(url)

        // A redirect or a navigation that skipped the hook: a main-frame request outside loopback gets an empty 403.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (request.isForMainFrame && !isLoopbackNavigation(request.url.toString())) forbiddenResponse() else null

        // Commit-time guard: a POST skips shouldOverrideUrlLoading and a redirect skips shouldInterceptRequest, so a page
        // that left loopback anyway is dropped here and the server's own page is loaded again.
        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (url != null && !isLoopbackNavigation(url)) {
                view.stopLoading()
                view.loadUrl("http://localhost:$port/")
                return
            }
            onCanGoBack(view.canGoBack())
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onRenderGone()
            return true
        }
    }
    loadUrl("http://localhost:$port/")
}

private fun forbiddenResponse() = WebResourceResponse(
    "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
)
