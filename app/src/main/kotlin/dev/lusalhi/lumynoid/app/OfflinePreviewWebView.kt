package dev.lusalhi.lumynoid.app

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.util.Locale

private const val HOST = "lumynoid-preview.invalid"
private const val PREFIX = "/workspace/"
private const val SOURCE = "https://$HOST$PREFIX"

/** Only ArtifactHtmlActivity calls this in production, after verifying its Internet permission is denied. */
internal fun createOfflinePreviewWebView(
    context: Context,
    path: String,
    javascript: Boolean,
    read: (String) -> ByteArray?,
    onNavigationBlocked: ((String) -> Unit)? = null,
    onUnavailable: () -> Unit,
): WebView {
    val document = Uri.Builder().scheme("https").authority(HOST).appendPath("workspace").apply {
        for (component in path.split('/')) appendPath(component)
    }.build()
    val policy = offlinePolicy(
        SOURCE,
        sandbox = if (javascript) "sandbox allow-scripts" else "sandbox",
        scripts = if (javascript) "$SOURCE 'unsafe-inline'" else "'none'",
    )
    // The sandbox has an opaque origin; local module scripts and fonts still need CORS.
    val headers = offlineHeaders(policy) + ("Access-Control-Allow-Origin" to "*")
    val loader = WebViewAssetLoader.Builder().setDomain(HOST).addPathHandler(PREFIX) { relative ->
        val mime = if (relative == path) "text/html" else resourceMime(relative)
        val bytes = if (mime == null) null else read(relative)
        if (mime == null || bytes == null) blockedResponse() else WebResourceResponse(
            mime, if (mime.startsWith("text/") || mime == "image/svg+xml") "UTF-8" else null,
            200, "OK", headers, ByteArrayInputStream(bytes),
        )
    }.build()
    return createOfflineWebView(context, document, javascript, onNavigationBlocked, onUnavailable, loader::shouldInterceptRequest)
}

/**
 * The WebView every preview starts from. Compose gives a view without layout params a height of WRAP_CONTENT, and a WebView then
 * lays its page out with a viewport height of 0: `100vh` is 0, and what a page centers in it starts above the top, out of reach.
 */
internal fun fullSizeWebView(context: Context): WebView = WebView(context).apply {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
}

/**
 * The offline WebView of `:preview` (AD-18): it shows [document] and answers every request itself, from [respond] or with "not
 * found", so nothing reaches the network. Only GETs to the document's own host are passed to [respond], and no page can navigate
 * away or open another app.
 */
@Suppress("SetJavaScriptEnabled", "DEPRECATION")
internal fun createOfflineWebView(
    context: Context,
    document: Uri,
    javascript: Boolean,
    onNavigationBlocked: ((String) -> Unit)?,
    onUnavailable: () -> Unit,
    respond: (Uri) -> WebResourceResponse?,
): WebView = fullSizeWebView(context).apply {
    settings.apply {
        javaScriptEnabled = javascript
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(true) // There is no WebChromeClient to create a window.
        blockNetworkLoads = true
        allowFileAccess = false
        allowContentAccess = false
        allowFileAccessFromFileURLs = false
        allowUniversalAccessFromFileURLs = false
        domStorageEnabled = false
        safeBrowsingEnabled = false // No network lookups; all resource responses belong to this preview.
        disabledActionModeMenuItems =
            WebSettings.MENU_ITEM_SHARE or WebSettings.MENU_ITEM_WEB_SEARCH or WebSettings.MENU_ITEM_PROCESS_TEXT
    }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (onNavigationBlocked != null) onNavigationBlocked(request.url.toString())
            return true
        }
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            onNavigationBlocked?.invoke(url)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val url = request.url
            if (request.method != "GET" || url.scheme != "https" || url.encodedAuthority != document.encodedAuthority ||
                (request.isForMainFrame && (url.path != document.path || url.query != null))
            ) return blockedResponse()
            return respond(url) ?: blockedResponse()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) onUnavailable()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onUnavailable()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onUnavailable()
            return true
        }
    }
    loadUrl(document.toString())
}

private fun blockedResponse() = WebResourceResponse(
    "text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf()),
)

internal fun offlineHeaders(policy: String) = mapOf(
    "Content-Security-Policy" to policy,
    "X-Content-Type-Options" to "nosniff",
    "X-DNS-Prefetch-Control" to "off",
    "Referrer-Policy" to "no-referrer",
    "Cache-Control" to "no-store",
)

/** The policy of every page in `:preview`: only [source] may be loaded, and no connection, frame, worker or form target exists (AD-18). */
internal fun offlinePolicy(source: String, sandbox: String, scripts: String): String =
    "$sandbox; default-src 'none'; connect-src 'none'; script-src $scripts; " +
        "style-src $source 'unsafe-inline'; img-src $source data:; font-src $source; " +
        "object-src 'none'; frame-src 'none'; worker-src 'none'; frame-ancestors 'none'; " +
        "form-action 'none'; base-uri 'none'"

private fun resourceMime(path: String): String? = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    "css" -> "text/css"
    "js", "mjs" -> "text/javascript"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "svg" -> "image/svg+xml"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    else -> null
}
