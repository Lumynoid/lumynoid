package dev.lusalhi.lumynoid.app

import android.app.Activity
import android.os.Bundle
import android.webkit.WebView

/** Debug builds only. Holds one WebView in `:serverpreview`, which takes that process's WebView data lock the way a server preview does. */
class ServerPreviewLockTestActivity : Activity() {
    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).also {
            setContentView(it)
            it.loadUrl("about:blank")
        }
    }

    override fun onDestroy() {
        webView?.destroy()
        webView = null
        super.onDestroy()
    }
}
