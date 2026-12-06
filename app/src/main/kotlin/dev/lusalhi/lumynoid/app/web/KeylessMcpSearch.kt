package dev.lusalhi.lumynoid.app.web

import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okio.Buffer
import okio.BufferedSource
import okio.ByteString

private val searchRequestId = JsonPrimitive(1)
private val jsonRpcVersion = JsonPrimitive("2.0")
private val jsonFalse = JsonPrimitive(false)
private const val PARALLEL_SEARCH_OBJECTIVE = "Find relevant public web sources for the supplied search query."
private const val EXA_NO_RESULTS = "No search results found. Please try a different query or adjust your filters."
private const val CR: Byte = 13
private const val LF: Byte = 10
private val sseLineEndBytes = ByteString.of(CR, LF)

internal suspend fun searchKeylessMcp(
    choice: WebSearchChoice,
    query: String,
    transport: KeylessSearchTransport,
): List<SearchResult> {
    val toolName = when (choice) {
        WebSearchChoice.EXA -> "web_search_advanced_exa"
        WebSearchChoice.PARALLEL -> "web_search"
        else -> error("Not an MCP search provider.")
    }
    val request = buildJsonObject {
        put("jsonrpc", jsonRpcVersion)
        put("id", searchRequestId)
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", toolName)
            put("arguments", buildJsonObject {
                if (choice == WebSearchChoice.EXA) {
                    put("query", query)
                    put("numResults", WEB_SEARCH_RESULT_LIMIT)
                    put("enableHighlights", true)
                } else {
                    put("objective", PARALLEL_SEARCH_OBJECTIVE)
                    put("search_queries", JsonArray(listOf(JsonPrimitive(query))))
                }
            })
        })
    }
    val text = transport.postKeyless(choice, request).mcpSearchText()
    return mcpSearchResults(text, isExa = choice == WebSearchChoice.EXA)
}

private fun WebResponse.mcpSearchText(): String {
    val reply = if (isJson(contentType)) {
        jsonSearchObject()
    } else {
        requireSearchResponseHeaders()
        if (!isEventStream(contentType)) invalidResponse()
        mcpReply ?: Buffer().write(body).readMcpReply()
    }
    if (reply["jsonrpc"] != jsonRpcVersion || reply["id"] != searchRequestId || "method" in reply || "error" in reply) {
        invalidResponse()
    }
    val result = reply["result"] as? JsonObject ?: invalidResponse()
    val isError = result["isError"]
    if (isError != null && isError != jsonFalse) invalidResponse()
    val block = (result["content"] as? JsonArray)?.singleOrNull() as? JsonObject ?: invalidResponse()
    if (block["type"].stringOrNull() != "text") invalidResponse()
    return block["text"].stringOrNull() ?: invalidResponse()
}

internal fun BufferedSource.readMcpReply(): JsonObject {
    val chunk = Buffer()
    val lineBytes = Buffer()
    val data = StringBuilder()
    var remaining = MAX_BODY_BYTES
    var firstLine = true
    var afterCr = false
    while (true) {
        if (chunk.size == 0L) {
            if (remaining == 0L) invalidResponse()
            val bytesRead = read(chunk, remaining)
            if (bytesRead <= 0L) invalidResponse()
            remaining -= bytesRead
        }
        if (afterCr) {
            afterCr = false
            if (chunk[0] == LF) {
                chunk.skip(1)
                continue
            }
        }
        val lineEnd = chunk.indexOfElement(sseLineEndBytes)
        if (lineEnd < 0) {
            lineBytes.write(chunk, chunk.size)
            continue
        }
        val line = if (lineBytes.size == 0L) {
            chunk.readByteArray(lineEnd)
        } else {
            lineBytes.write(chunk, lineEnd)
            lineBytes.readByteArray()
        }
        // Treat CR as a terminator now; never wait for an optional LF after a matching frame.
        afterCr = chunk.readByte() == CR
        val decoded = line.decodeSearchUtf8()
        val text = if (firstLine) decoded.removePrefix("\uFEFF") else decoded
        firstLine = false
        if (text.isEmpty()) {
            // An empty data field can prime an MCP stream; it is not a message.
            if (data.length > 1) {
                val envelope = parseToolArguments(data.toString()) ?: invalidResponse()
                if (envelope.matchesSearchReply()) return envelope
            }
            data.setLength(0)
        } else if (text == "data" || text.startsWith("data:")) {
            val valueStart = if (text.getOrNull(5) == ' ') 6 else minOf(5, text.length)
            data.append(text, valueStart, text.length).append('\n')
        }
    }
}

/** Distinguish server requests/notifications from replies, even if a request reuses our ID. */
private fun JsonObject.matchesSearchReply(): Boolean {
    if (this["jsonrpc"] != jsonRpcVersion) invalidResponse()
    val id = this["id"]
    val hasResult = "result" in this
    val hasError = "error" in this
    if ("method" in this) {
        val params = this["params"]
        if (this["method"].stringOrNull().isNullOrEmpty() || hasResult || hasError ||
            (id != null && !id.isRpcId()) || (params != null && params !is JsonObject && params !is JsonArray)
        ) invalidResponse()
        return false
    }
    if (hasResult == hasError || (!id.isRpcId() && !(hasError && id == JsonNull))) invalidResponse()
    if (hasError) {
        val error = this["error"] as? JsonObject ?: invalidResponse()
        val code = error["code"] as? JsonPrimitive ?: invalidResponse()
        if (code.isString || code.intOrNull == null || error["message"].stringOrNull() == null) invalidResponse()
    }
    return id == searchRequestId
}

private fun JsonElement?.isRpcId(): Boolean = this is JsonPrimitive &&
    (isString || content.firstOrNull()?.let { it == '-' || it in '0'..'9' } == true)

private fun mcpSearchResults(text: String, isExa: Boolean): List<SearchResult> {
    if (isExa && text == EXA_NO_RESULTS) return emptyList()
    val root = parseToolArguments(text) ?: invalidResponse()
    if ("error" in root) invalidResponse()
    val results = root["results"]
    // Exa's MCP sanitizer drops an empty results array but preserves successful search metadata.
    if (results == null && isExa &&
        root["requestId"].stringOrNull()?.isNotBlank() == true &&
        root["resolvedSearchType"].stringOrNull()?.isNotBlank() == true
    ) return emptyList()
    val rows = results as? JsonArray ?: invalidResponse()
    val excerptField = if (isExa) "highlights" else "excerpts"
    return buildList {
        for (element in rows) {
            val row = element as? JsonObject ?: invalidResponse()
            val url = row["url"].stringOrNull() ?: invalidResponse()
            if (!isUsableSearchUrl(url)) continue
            val title = when (val value = row["title"]) {
                null, JsonNull -> ""
                else -> value.stringOrNull() ?: invalidResponse()
            }
            val excerpts = row[excerptField]
            val snippet = if (excerpts == null && isExa) "" else {
                (excerpts as? JsonArray ?: invalidResponse())
                    .joinToString(" ") { it.stringOrNull() ?: invalidResponse() }
            }
            add(SearchResult(url, title, snippet))
            if (size == WEB_SEARCH_RESULT_LIMIT) break
        }
        if (isEmpty() && rows.isNotEmpty()) invalidResponse()
    }
}

private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
