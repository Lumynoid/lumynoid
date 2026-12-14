package dev.lusalhi.lumynoid.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.Locale

/** The object a canvas page posts its answer to: `lumynoid.postMessage(JSON.stringify({...}))`. */
private const val BRIDGE = "lumynoid"
private const val CANVAS_PATH = "/canvas"

/** Whether this device's WebView can pass a canvas answer to the app; without it a canvas is shown but cannot send (AD-36). */
internal fun canvasCanSend(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

/**
 * The WebView of one canvas (AD-36): the offline page of AD-18 with scripts on, which serves [html] and nothing else. Each canvas
 * has a host of its own, because its origin is a real one: pages that share a host could leave data for each other.
 *
 * Every message of the main frame goes to [onMessage]: its text, or null for a message that is not text. A null [onMessage] gives
 * the page no way to send. The messages are the page's, not the user's: they only fill the native bar.
 */
@SuppressLint("RequiresFeature") // canvasCanSend() is the check.
internal fun createCanvasWebView(
    context: Context,
    canvasId: String,
    html: String,
    onMessage: ((String?) -> Unit)?,
    onNavigationBlocked: ((String) -> Unit)? = null,
    onUnavailable: () -> Unit,
): WebView {
    CookieManager.getInstance().setAcceptCookie(false)
    WebStorage.getInstance().deleteAllData()
    val host = "${canvasId.lowercase(Locale.ROOT)}.lumynoid-canvas.invalid"
    val origin = "https://$host"
    val document = Uri.parse("$origin$CANVAS_PATH")
    val bytes = html.encodeToByteArray()
    // allow-same-origin gives the page its host as origin; with an opaque one the message listener would never match.
    val headers = offlineHeaders(
        offlinePolicy("$origin/", sandbox = "sandbox allow-scripts allow-same-origin allow-forms", scripts = "'unsafe-inline'"),
    )
    val view = createOfflineWebView(context, document, javascript = true, onNavigationBlocked, onUnavailable) { url ->
        if (url != document) null else {
            WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, ByteArrayInputStream(bytes))
        }
    }
    if (onMessage != null && canvasCanSend()) {
        WebViewCompat.addWebMessageListener(view, BRIDGE, setOf(origin)) { _, message, source, isMainFrame, _ ->
            if (isMainFrame && source.toString() == origin) {
                onMessage(if (message.type == WebMessageCompat.TYPE_STRING) message.data else null)
            }
        }
    }
    return view
}
