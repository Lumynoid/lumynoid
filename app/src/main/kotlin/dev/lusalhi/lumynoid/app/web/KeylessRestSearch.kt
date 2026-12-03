package dev.lusalhi.lumynoid.app.web

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun searchKeylessRest(
    choice: WebSearchChoice,
    query: String,
    transport: KeylessSearchTransport,
): List<SearchResult> = when (choice) {
    WebSearchChoice.FIRECRAWL -> {
        val response = transport.postRestSearch(choice, query, "limit")
        if (response["success"] != JsonPrimitive(true) || response.hasValue("error")) invalidResponse()
        val data = response["data"] as? JsonObject ?: invalidResponse()
        parseRows(data["web"], "description")
    }
    WebSearchChoice.KEENABLE -> {
        val response = transport.postRestSearch(choice, query, "max_results")
        if (response.hasValue("error")) invalidResponse()
        parseRows(response["results"], "snippet", "description")
    }
    WebSearchChoice.TAVILY -> {
        val response = transport.postRestSearch(choice, query, "max_results")
        if (response.hasValue("detail")) invalidResponse()
        parseRows(response["results"], "content")
    }
    else -> invalidResponse()
}

private suspend fun KeylessSearchTransport.postRestSearch(
    choice: WebSearchChoice,
    query: String,
    limitField: String,
): JsonObject = postKeyless(choice, buildJsonObject {
    put("query", query)
    put(limitField, WEB_SEARCH_RESULT_LIMIT)
}).jsonSearchObject()

private fun parseRows(rows: JsonElement?, snippetField: String, fallbackField: String? = null): List<SearchResult> {
    val results = rows as? JsonArray ?: invalidResponse()
    return results.map { row ->
        val result = row as? JsonObject ?: invalidResponse()
        val url = result.stringOrNull("url") ?: invalidResponse()
        val title = result.stringOrNull("title") ?: invalidResponse()
        val snippet = result.stringOrNull(snippetField)?.takeUnless { fallbackField != null && it.isBlank() }
            ?: fallbackField?.let(result::stringOrNull)
            ?: ""
        SearchResult(url, title, snippet)
    }
}

private fun JsonObject.hasValue(field: String): Boolean = get(field)?.let { it != JsonNull } == true

private fun JsonObject.stringOrNull(field: String): String? = when (val value = get(field)) {
    null, JsonNull -> null
    is JsonPrimitive -> if (value.isString) value.content else invalidResponse()
    else -> invalidResponse()
}
