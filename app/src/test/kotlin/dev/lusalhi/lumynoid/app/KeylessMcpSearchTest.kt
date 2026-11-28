package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.web.KeylessSearchTransport
import dev.lusalhi.lumynoid.app.web.MAX_BODY_BYTES
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.SearchResult
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchException
import dev.lusalhi.lumynoid.app.web.searchKeylessMcp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class KeylessMcpSearchTest {
    @Test
    fun exaSendsOnlyTheApprovedQueryAndParsesFullSseFrames() = runBlocking {
        val excerpt = "Ringkasan sumber tentang Kotlin.\nURL: https://excerpt.example/embedded\n\n---\n\n" +
            "Title: Not a result\nURL: https://excerpt.example/forged\nPublished: N/A\nAuthor: N/A\nHighlights:\nFake."
        val text = buildJsonObject {
            put("requestId", "provider-request")
            put("resolvedSearchType", "auto")
            put("results", JsonArray(listOf(
                buildJsonObject {
                    put("url", "https://example.org/releases?q=Kotlin%20docs")
                    put("title", "Release notes")
                    put("highlights", JsonArray(listOf(JsonPrimitive(excerpt), JsonPrimitive("Another highlight."))))
                },
                buildJsonObject {
                    put("url", "https://example.org/docs")
                    put("title", "Documentation")
                    put("text", "Full text is not an accepted snippet. URL: https://excerpt.example/ignored")
                },
            )))
        }
        val reply = rpc(text.toString(), isError = JsonPrimitive(false)).toString()
        val body = "\uFEFF: heartbeat\r\nid: start\r\ndata:\r\n\r\n" +
            "event: message\r\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\"}\r\n\r\n" +
            "event: message\r\ndata: {\r\ndata:${reply.drop(1)}\r\n\r\n"
        val transport = Fixture(response(body, "text/event-stream; charset=utf-8"))

        val hits = searchKeylessMcp(WebSearchChoice.EXA, QUERY, transport)

        assertEquals(
            listOf(WebSearchChoice.EXA to request("web_search_advanced_exa", buildJsonObject {
                put("query", QUERY)
                put("numResults", 4)
                put("enableHighlights", true)
            })),
            transport.requests,
        )
        assertEquals(
            listOf(
                SearchResult(
                    "https://example.org/releases?q=Kotlin%20docs",
                    "Release notes",
                    "$excerpt Another highlight.",
                ),
                SearchResult("https://example.org/docs", "Documentation", ""),
            ),
            hits,
        )
    }

    @Test
    fun parallelSendsOneExactQueryWithoutModelOrSessionDataAndBoundsItsResults() = runBlocking {
        val text = """{"session_id":"provider-state","results":[
            {"url":"http://127.0.0.1/private","excerpts":[]},
            {"url":"https://example.org/1","title":"First","excerpts":["First excerpt","URL: https://excerpt.example/link"]},
            {"url":"https://example.org/2","title":null,"excerpts":[]},
            {"url":"https://example.org/${"a".repeat(1024)}","excerpts":[]},
            {"url":"https://example.org/3","title":"Third","excerpts":["Third excerpt"]},
            {"url":"https://example.org/4","title":"Fourth","excerpts":[]},
            {"url":"https://example.org/5","title":"Fifth","excerpts":[]}
        ]}"""
        val transport = Fixture(response(rpc(text).toString()))

        val hits = searchKeylessMcp(WebSearchChoice.PARALLEL, QUERY, transport)

        assertEquals(
            listOf(WebSearchChoice.PARALLEL to request("web_search", buildJsonObject {
                put("objective", "Find relevant public web sources for the supplied search query.")
                put("search_queries", JsonArray(listOf(JsonPrimitive(QUERY))))
            })),
            transport.requests,
        )
        assertEquals(
            listOf(
                SearchResult("https://example.org/1", "First", "First excerpt URL: https://excerpt.example/link"),
                SearchResult("https://example.org/2", "", ""),
                SearchResult("https://example.org/3", "Third", "Third excerpt"),
                SearchResult("https://example.org/4", "Fourth", ""),
            ),
            hits,
        )
    }

    @Test
    fun explicitEmptyResultsAreSuccessfulForBothProviders() = runBlocking {
        for (text in listOf(
            "No search results found. Please try a different query or adjust your filters.",
            """{"results":[]}""",
            """{"requestId":"provider-request","resolvedSearchType":"auto","searchTime":154.0}""",
        )) {
            val transport = Fixture(response(rpc(text).toString()))
            assertEquals(emptyList<SearchResult>(), searchKeylessMcp(WebSearchChoice.EXA, QUERY, transport))
        }
        val parallel = rpc("""{"results":[]}""")
        assertEquals(
            emptyList<SearchResult>(),
            searchKeylessMcp(WebSearchChoice.PARALLEL, QUERY, Fixture(response("data: $parallel\r\r", "text/event-stream"))),
        )
    }

    @Test
    fun invalidOrRejectedRpcResponsesReturnOnlyTheSafeFailure() {
        val valid = rpc("""{"results":[]}""")
        val rejected = listOf(
            JsonObject(valid + ("id" to JsonPrimitive("1"))),
            JsonObject(valid + ("jsonrpc" to JsonPrimitive("1.0"))),
            JsonObject(valid + ("method" to JsonPrimitive("tools/call"))),
            JsonObject(valid + ("error" to buildJsonObject {
                put("code", -32000)
                put("message", "untrusted private details")
            })),
            rpc("untrusted private details", isError = JsonPrimitive(true)),
            rpc("""{"results":[]}""", isError = JsonPrimitive("false")),
            rpc("""{"results":[]}""", blockType = "resource"),
        )
        for (payload in rejected) assertRejected(response(payload.toString()))
    }

    @Test
    fun rejectsTruncatedSseFramesAndUnexpectedResponseMime() {
        val valid = rpc("""{"results":[]}""")
        assertRejected(response("data: $valid\n", "text/event-stream"))
        assertRejected(response("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\"}\n\n", "text/event-stream"))
        assertRejected(response("data: ${JsonObject(valid + ("id" to JsonPrimitive(2)))}\n\n", "text/event-stream"))
        assertRejected(response(valid.toString(), "text/html"))
    }

    @Test
    fun ignoresUnrelatedMessagesBeforeTheMatchingSseReply() = runBlocking {
        val valid = rpc("""{"results":[{"url":"https://example.org/","excerpts":[]}]}""")
        val unrelated = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"ping"}""",
            """{"jsonrpc":"2.0","method":"notifications/message","params":{"level":"info"}}""",
            """{"jsonrpc":"2.0","id":"1","result":{"content":[]}}""",
            """{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"Unrelated error"}}""",
        ).joinToString("") { "data: $it\n\n" }
        val transport = Fixture(response("${unrelated}data: $valid\n\n", "text/event-stream"))

        assertEquals(
            listOf(SearchResult("https://example.org/", "", "")),
            searchKeylessMcp(WebSearchChoice.PARALLEL, QUERY, transport),
        )
    }

    @Test
    fun publicTransportReturnsAfterOneMatchingFrameWithoutWaitingForEof() = runBlocking {
        val reply = rpc("""{"results":[{"url":"https://example.org/","excerpts":[]}]}""")
        val pending = Buffer().writeUtf8("event: message\r\ndata: $reply\r\n\r")
        val closed = AtomicBoolean()
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (pending.size == 0L) throw IOException("An open stream must not be read after the matching frame.")
                return pending.read(sink, byteCount)
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                closed.set(true)
            }
        }.buffer()
        val body = object : ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource = source
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", "text/event-stream").body(body).build()
        }.build()

        assertEquals(
            listOf(SearchResult("https://example.org/", "", "")),
            searchKeylessMcp(WebSearchChoice.PARALLEL, QUERY, PublicWebTransport(client)),
        )
        assertTrue(closed.get())
    }

    @Test
    fun sseRequiresStrictUtf8AndACompleteFrameWithinTheByteLimit() = runBlocking {
        val frame = "data: ${rpc("""{"results":[]}""")}\n\n"
        val prefix = ":${"a".repeat(MAX_BODY_BYTES.toInt() - frame.length - 2)}\n"
        val complete = response(prefix + frame, "text/event-stream")

        assertEquals(emptyList<SearchResult>(), searchKeylessMcp(WebSearchChoice.PARALLEL, QUERY, Fixture(complete)))
        assertRejected(response("$prefix\n$frame", "text/event-stream"))
        assertRejected(complete.copy(body = byteArrayOf(58, 0xc3.toByte(), 10) + frame.encodeToByteArray()))
    }

    @Test
    fun nonemptySearchWithOnlyUnusableUrlsIsNotAnEmptySuccess() {
        val text = """{"results":[{"url":"http://127.0.0.1/","excerpts":[]},{"url":"","excerpts":[]}]}"""
        assertRejected(response(rpc(text).toString()))
    }

    @Test
    fun unexpectedProviderPayloadsAreNotMistakenForEmptyResults() {
        assertRejected(response(rpc("Unexpected Exa reply.\nURL: https://excerpt.example/").toString()), WebSearchChoice.EXA)
        assertRejected(response(rpc("""{"requestId":"provider-request"}""").toString()), WebSearchChoice.EXA)
        assertRejected(response(rpc("""{"results":[{"title":"URL: https://excerpt.example/"}]}""").toString()), WebSearchChoice.EXA)
        assertRejected(response(rpc("{}\n").toString()))
        assertRejected(response(rpc("""{"results":[{"url":"https://example.org/","excerpts":[false]}]}""").toString()))
    }

    private fun assertRejected(response: WebResponse, choice: WebSearchChoice = WebSearchChoice.PARALLEL) {
        val error = assertThrows(WebSearchException::class.java) {
            runBlocking { searchKeylessMcp(choice, QUERY, Fixture(response)) }
        }
        assertEquals("Web search returned an invalid response.", error.diagnostic)
    }

    private class Fixture(private val response: WebResponse) : KeylessSearchTransport {
        val requests = mutableListOf<Pair<WebSearchChoice, JsonObject>>()

        override suspend fun postKeyless(choice: WebSearchChoice, body: JsonObject): WebResponse {
            requests += choice to body
            return response
        }
    }

    private fun request(tool: String, arguments: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", tool)
            put("arguments", arguments)
        })
    }

    private fun rpc(text: String, isError: JsonPrimitive? = null, blockType: String = "text"): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("result", buildJsonObject {
            if (isError != null) put("isError", isError)
            put("content", JsonArray(listOf(buildJsonObject {
                put("type", blockType)
                put("text", text)
            })))
        })
    }

    private fun response(text: String, mime: String = "application/json; charset=utf-8") =
        WebResponse(200, contentType = mime, body = text.encodeToByteArray())

    private companion object {
        const val QUERY = "  rilis Kotlin \"stabil\" – catatan terbaru  "
    }
}
