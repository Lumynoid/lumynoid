package dev.lusalhi.lumynoid.app.connector

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import dev.lusalhi.lumynoid.app.LumynoidApp
import dev.lusalhi.lumynoid.app.MainActivity
import dev.lusalhi.lumynoid.app.R

/**
 * Brings the app back to the front after a sign-in in the browser (AD-38). The link carries nothing: the answer itself has already gone
 * to [SignInReturn]. Any app can open it, and all that does is show the app.
 */
class ConnectorLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = (application as LumynoidApp).graph
        graph.connectorReturned = graph.connectors.state.value != null
        // Clears the browser tab that sits on top of the app.
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}

/**
 * The page the browser shows after a sign-in. It opens the app by itself; a browser that allows this only after a tap has the button.
 * The manifest has the same link.
 */
internal fun signInReturnPage(context: Context): String {
    val link = "${context.packageName}://connectors"
    val text = TextUtils.htmlEncode(context.getString(R.string.connector_return_text))
    val button = TextUtils.htmlEncode(context.getString(R.string.connector_return_button))
    return """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>Lumynoid</title><style>:root{color-scheme:light dark}body{font:17px/1.5 system-ui,sans-serif;margin:0;padding:18vh 24px;text-align:center}
a{display:inline-block;margin-top:16px;padding:12px 24px;border-radius:24px;background:#d81f68;color:#fff;text-decoration:none;font-weight:600}</style></head>
<body><p>$text</p><a href="$link">$button</a><script>location.href="$link"</script></body></html>"""
}

/**
 * Opens a sign-in page in the browser, as a tab over the app when the browser can: then coming back closes it. Never in a WebView,
 * where the app could read what the user types. False when the phone has no browser.
 */
internal fun openSignInPage(context: Context, page: String): Boolean {
    // The one extra that asks for a tab; without a session its value is null.
    val tab = Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) }
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)).putExtras(tab))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
