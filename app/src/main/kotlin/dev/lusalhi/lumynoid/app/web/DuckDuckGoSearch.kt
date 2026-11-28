package dev.lusalhi.lumynoid.app.web

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder

internal data class SearchResult(val url: String, val title: String, val snippet: String)

internal interface WebSearchBackend {
    val destination: String

    /** A configured provider can check its own fixed destination without rebuilding the backup route. */
    val configurationCheck: (() -> Boolean)? get() = null

    /** Check the approved destination before egress and again after any suspending secret lookup. */
    suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult>
}

internal class DuckDuckGoSearch(private val transport: WebTransport) : WebSearchBackend {
    override val destination = "DuckDuckGo HTML — $ENDPOINT"

    override suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult> {
        requireConfigured()
        val url = endpoint.newBuilder().addQueryParameter("q", query).build().toString()
        val response = transport.get(url)
        if (response.status != 200) {
            throw WebSearchException(WebSearchException.Reason.RESPONSE, httpStatus = response.status)
        }
        if (!isHtml(response.contentType) || response.contentRange != null || response.hasUnsupportedEncoding) {
            throw WebSearchException(WebSearchException.Reason.RESPONSE)
        }
        val html = response.parseHtml()
        val rows = html.select(".result__a[href]")
        if (rows.isEmpty()) {
            if (html.selectFirst(".no-results, .result--no-result") != null) return emptyList()
            throw WebSearchException(WebSearchException.Reason.RESPONSE)
        }
        val results = rows.mapNotNull { anchor ->
            val resultUrl = unwrapDuckDuckGoUrl(anchor.attr("href")) ?: return@mapNotNull null
            val snippet = anchor.closest(".result")?.selectFirst(".result__snippet")?.text().orEmpty()
            SearchResult(resultUrl, anchor.text(), snippet)
        }
        if (results.isEmpty()) throw WebSearchException(WebSearchException.Reason.RESPONSE)
        return results
    }

    private fun unwrapDuckDuckGoUrl(href: String): String? {
        val resolved = try {
            endpointUri.resolve(href)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val host = resolved.host?.lowercase()
        val isWrapper = (host == "duckduckgo.com" || host == "html.duckduckgo.com") && resolved.path == "/l/"
        val url = if (isWrapper) {
            val encoded = resolved.rawQuery?.split('&')?.firstOrNull { it.startsWith("uddg=") } ?: return null
            try {
                URLDecoder.decode(encoded.substringAfter('='), Charsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                return null
            }
        } else {
            // Only actual absolute result URLs, not provider navigation or relative HTML links.
            href
        }
        return url.takeIf { webUri(it) != null }
    }

    private companion object {
        const val ENDPOINT = "https://html.duckduckgo.com/html/"
        val endpoint = ENDPOINT.toHttpUrl()
        val endpointUri = URI(ENDPOINT)
    }
}

internal fun WebResponse.parseHtml(input: InputStream = body.inputStream()): Document {
    val charset = contentType?.toMediaTypeOrNull()?.charset()?.name()
    return input.use { Jsoup.parse(it, charset, "") }
}
