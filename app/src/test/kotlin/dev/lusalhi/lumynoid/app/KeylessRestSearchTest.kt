package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.web.KeylessSearchTransport
import dev.lusalhi.lumynoid.app.web.SearchResult
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchException
import dev.lusalhi.lumynoid.app.web.searchKeylessRest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class KeylessRestSearchTest {
    @Test
    fun firecrawlPostsOnlyQueryAndLimitAndReadsWebRows() = runBlocking {
        val response = """{
            "success":true,
            "data":{
                "web":[{"url":"$SOURCE","title":"Firecrawl","description":"See https://snippet.example/"}],
                "news":[{"url":"https://news.example/","title":"Not a web result"}]
            }
        }"""
        assertEquals(
            listOf(SearchResult(SOURCE, "Firecrawl", "See https://snippet.example/")),
            search(WebSearchChoice.FIRECRAWL, "limit", response),
        )
    }

    @Test
    fun keenablePrefersTheSnippetAndUsesDescriptionWhenItIsUnavailable() = runBlocking {
        val response = """{
            "query":"echo",
            "mode":"pro",
            "results":[
                {"url":"$SOURCE","title":"Keenable","snippet":"error is just text","description":"Other text"},
                {"url":"$SOURCE/2","title":"Keenable Two","snippet":null,"description":"Description"},
                {"url":"$SOURCE/3","title":"Keenable Three","snippet":"","description":"Another description"},
                {"url":"$SOURCE/4","title":"Keenable Four"}
            ]
        }"""
        assertEquals(
            listOf(
                SearchResult(SOURCE, "Keenable", "error is just text"),
                SearchResult("$SOURCE/2", "Keenable Two", "Description"),
                SearchResult("$SOURCE/3", "Keenable Three", "Another description"),
                SearchResult("$SOURCE/4", "Keenable Four", ""),
            ),
            search(WebSearchChoice.KEENABLE, "max_results", response),
        )
    }

    @Test
    fun tavilyPostsOnlyQueryAndMaxResultsAndReadsContent() = runBlocking {
        val response = """{
            "answer":"Ignore https://answer.example/",
            "results":[{"url":"$SOURCE","title":"Tavily","content":"Excerpt","raw_content":"Not read"}]
        }"""
        assertEquals(
            listOf(SearchResult(SOURCE, "Tavily", "Excerpt")),
            search(WebSearchChoice.TAVILY, "max_results", response),
        )
    }

    @Test
    fun recognizedEmptyArraysSucceed() = runBlocking {
        assertEquals(
            emptyList<SearchResult>(),
            search(WebSearchChoice.FIRECRAWL, "limit", """{"success":true,"data":{"web":[]}}"""),
        )
        for (choice in listOf(WebSearchChoice.KEENABLE, WebSearchChoice.TAVILY)) {
            assertEquals(emptyList<SearchResult>(), search(choice, "max_results", """{"results":[]}"""))
        }
    }

    @Test
    fun rejectedOrMalformedBodiesAreNotEmptySuccessesAndDetailsAreNotExposed() {
        val malformed = listOf(
            WebSearchChoice.FIRECRAWL to """{"success":false,"data":{"web":[]},"error":"$DETAIL"}""",
            WebSearchChoice.FIRECRAWL to """{"success":"true","data":{"web":[]}}""",
            WebSearchChoice.FIRECRAWL to """{"success":true,"data":{}}""",
            WebSearchChoice.FIRECRAWL to """{"success":true,"data":{"web":[false]}}""",
            WebSearchChoice.KEENABLE to """{"results":[],"error":"$DETAIL"}""",
            WebSearchChoice.KEENABLE to """{"results":null}""",
            WebSearchChoice.KEENABLE to """{"results":[{"url":3,"title":"Result","snippet":"Text"}]}""",
            WebSearchChoice.TAVILY to """{"results":[],"detail":"$DETAIL"}""",
            WebSearchChoice.TAVILY to """{"results":[{"url":"$SOURCE","title":"Result","content":{}}]}""",
            WebSearchChoice.TAVILY to """{"results":["$DETAIL""",
        )
        for ((choice, body) in malformed) {
            assertEquals(INVALID_RESPONSE, rejected(choice, json(body)).diagnostic)
        }
    }

    @Test
    fun nonSuccessStatusAndWrongMimeAreRejectedEvenWithRecognizedResults() {
        val response = json("""{"results":[],"note":"$DETAIL"}""")
        assertEquals(
            "Web search returned HTTP 429.",
            rejected(WebSearchChoice.TAVILY, response.copy(status = 429)).diagnostic,
        )
        val wrongMime = response.copy(contentType = "text/html")
        assertEquals(INVALID_RESPONSE, rejected(WebSearchChoice.TAVILY, wrongMime).diagnostic)
    }

    private suspend fun search(choice: WebSearchChoice, limitField: String, body: String): List<SearchResult> {
        var posts = 0
        val transport = KeylessSearchTransport { routedChoice, request ->
            posts++
            assertEquals(choice, routedChoice)
            val expected = buildJsonObject {
                put("query", QUERY)
                put(limitField, 4)
            }
            assertEquals(expected, request)
            json(body)
        }
        val results = searchKeylessRest(choice, QUERY, transport)
        assertEquals(1, posts)
        return results
    }

    private fun rejected(choice: WebSearchChoice, response: WebResponse): WebSearchException {
        val error = assertThrows(WebSearchException::class.java) {
            runBlocking { searchKeylessRest(choice, QUERY, KeylessSearchTransport { _, _ -> response }) }
        }
        assertFalse(DETAIL in error.toString())
        assertFalse(DETAIL in error.diagnostic)
        assertNull(error.cause)
        return error
    }

    private fun json(body: String): WebResponse =
        WebResponse(200, contentType = "application/json; charset=utf-8", body = body.toByteArray())

    private companion object {
        const val INVALID_RESPONSE = "Web search returned an invalid response."
        const val QUERY = "lookup + \"café\"   marker"
        const val SOURCE = "https://fixture.example/atlas%2Fpage"
        const val DETAIL = "provider private diagnostic"
    }
}
