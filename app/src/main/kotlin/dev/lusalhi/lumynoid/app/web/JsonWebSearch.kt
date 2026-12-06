package dev.lusalhi.lumynoid.app.web

import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.CharacterCodingException

internal data class WebSearchConfig(
    val searxEnabled: Boolean = false,
    val searxEndpoint: String = "",
    val braveEnabled: Boolean = false,
    val primary: WebSearchChoice = WebSearchChoice.AUTOMATIC,
)

internal fun searxEndpointOrNull(value: String): String? {
    val endpoint = value.trim()
    val uri = webUri(endpoint) ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawPath != "/search" ||
        uri.rawQuery != null || uri.rawFragment != null
    ) return null
    val url = endpoint.toHttpUrlOrNull() ?: return null
    val host = url.host.removeSuffix(".")
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return null
    return url.toString()
}

internal fun configuredWebSearchBackends(
    config: () -> WebSearchConfig,
    transport: WebJsonTransport,
    braveKey: suspend () -> String?,
): (Int) -> WebSearchBackend? = { slot ->
    val settings = config()
    when (slot) {
        0 -> if (settings.searxEnabled) searxEndpointOrNull(settings.searxEndpoint)?.let { endpoint ->
            SearxSearch(endpoint, transport) {
                val current = config()
                current.searxEnabled && (current.searxEndpoint == endpoint ||
                    searxEndpointOrNull(current.searxEndpoint) == endpoint)
            }
        } else null
        1 -> if (settings.braveEnabled) BraveSearch(transport, braveKey) { config().braveEnabled } else null
        else -> null
    }
}

internal fun isSendableBraveKey(key: String): Boolean = key.isNotEmpty() && key.all { it in '!'..'~' }

internal const val BRAVE_SEARCH_ENDPOINT = "https://api.search.brave.com/res/v1/web/search"

internal class WebSearchException(reason: Reason, httpStatus: Int? = null) : IOException() {
    val diagnostic = if (httpStatus == null) reason.diagnostic else "Web search returned HTTP $httpStatus."

    enum class Reason(val diagnostic: String) {
        RESPONSE("Web search returned an invalid response."),
        BRAVE_KEY("Brave Search needs a valid subscription key."),
    }
}

private class SearxSearch(
    url: String,
    private val transport: WebJsonTransport,
    override val configurationCheck: () -> Boolean,
) : WebSearchBackend {
    private val endpoint = url.toHttpUrl()
    override val destination = "SearXNG — $url"

    override suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult> {
        requireConfigured()
        val url = endpoint.newBuilder().addQueryParameter("q", query).addQueryParameter("format", "json").build()
        return transport.getJson(url.toString(), null).jsonSearchObject().searchResults("content")
    }
}

private class BraveSearch(
    private val transport: WebJsonTransport,
    private val braveKey: suspend () -> String?,
    override val configurationCheck: () -> Boolean,
) : WebSearchBackend {
    override val destination = "Brave Search — $BRAVE_SEARCH_ENDPOINT"

    override suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult> {
        requireConfigured()
        val key = try {
            braveKey()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            requireConfigured()
            throw error
        }
        currentCoroutineContext().ensureActive()
        requireConfigured()
        if (key == null || !isSendableBraveKey(key)) {
            throw WebSearchException(WebSearchException.Reason.BRAVE_KEY)
        }
        val url = endpoint.newBuilder().addQueryParameter("q", query).build()
        val root = transport.getJson(url.toString(), key).jsonSearchObject()
        val web = root["web"]
        if (web == null || web == JsonNull) {
            // Brave can omit its optional web block when there are no web results.
            val original = (root["query"] as? JsonObject)?.stringOrNull("original")
            if (root.stringOrNull("type") == "search" && original == query) return emptyList()
        }
        return (web as? JsonObject ?: invalidResponse()).searchResults("description", braveKey = key)
    }

    private companion object {
        val endpoint = BRAVE_SEARCH_ENDPOINT.toHttpUrl()
    }
}

internal fun WebResponse.jsonSearchObject(): JsonObject {
    if (status == 200 && !isJson(contentType)) invalidResponse()
    return parseToolArguments(searchPayload()) ?: invalidResponse()
}

internal fun WebResponse.requireSearchResponseHeaders() {
    if (status != 200) throw WebSearchException(WebSearchException.Reason.RESPONSE, httpStatus = status)
    if (contentRange != null || hasUnsupportedEncoding) invalidResponse()
}

internal fun WebResponse.searchPayload(): String {
    requireSearchResponseHeaders()
    return body.decodeSearchUtf8()
}

internal fun ByteArray.decodeSearchUtf8(): String = try {
    decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    invalidResponse()
}

private fun JsonObject.searchResults(snippetField: String, braveKey: String? = null): List<SearchResult> {
    val rows = this["results"] as? JsonArray ?: invalidResponse()
    return rows.map { row ->
        val result = row as? JsonObject ?: invalidResponse()
        val url = result.stringOrNull("url") ?: invalidResponse()
        val title = result.stringOrNull("title") ?: invalidResponse()
        val snippet = when (result[snippetField]) {
            null, JsonNull -> ""
            else -> result.stringOrNull(snippetField) ?: invalidResponse()
        }
        if (braveKey != null && (title.containsKey(braveKey) || snippet.containsKey(braveKey) ||
                url.containsUrlKey(braveKey))
        ) invalidResponse()
        SearchResult(url, title, snippet)
    }
}

private fun JsonObject.stringOrNull(field: String): String? =
    (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun String.decodeEntities(): String = if ('&' in this) Parser.unescapeEntities(this, false) else this

private fun String.containsKey(key: String): Boolean = key in this || key in decodeEntities()

private fun String.containsUrlKey(key: String): Boolean {
    if (key in this) return true
    val htmlDecoded = decodeEntities()
    return key in htmlDecoded || containsPercentEncodedKey(key) ||
        (htmlDecoded != this && htmlDecoded.containsPercentEncodedKey(key))
}

private fun String.containsPercentEncodedKey(key: String): Boolean {
    if ('%' !in this) return false
    return try {
        URLDecoder.decode(replace("+", "%2B"), "UTF-8").containsKey(key)
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal fun invalidResponse(): Nothing = throw WebSearchException(WebSearchException.Reason.RESPONSE)
