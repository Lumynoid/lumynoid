package dev.lusalhi.lumynoid.app

import com.sun.net.httpserver.HttpServer
import dev.lusalhi.lumynoid.app.WebFixture.Companion.ATLAS_BOOK
import dev.lusalhi.lumynoid.app.WebFixture.Companion.FACT
import dev.lusalhi.lumynoid.app.WebFixture.Companion.PAGE_INVITATION
import dev.lusalhi.lumynoid.app.WebFixture.Companion.PAGE_LINK
import dev.lusalhi.lumynoid.app.WebFixture.Companion.QUERY
import dev.lusalhi.lumynoid.app.WebFixture.Companion.REDIRECT
import dev.lusalhi.lumynoid.app.WebFixture.Companion.REDIRECTED
import dev.lusalhi.lumynoid.app.WebFixture.Companion.SEARCH_ENDPOINT
import dev.lusalhi.lumynoid.app.WebFixture.Companion.SEARCH_INVITATION
import dev.lusalhi.lumynoid.app.WebFixture.Companion.SOURCE
import dev.lusalhi.lumynoid.app.web.PublicDns
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.app.web.webUri
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.UnfinishedTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue

class WebBrowsingTest {
    @Test
    fun searchApprovalShowsExactQueryAndAnswerUsesOnlyReadFact() = scenario { scope, fixture, events ->
        val runner = runner(scope, fixture, events, fixture.answerModel())
        val id = runner.submit(request())
        val approval = approval(runner)
        assertEquals(QUERY, approval.call.description.args.getValue("query").content)
        assertEquals(fixture.backend.destination, approval.call.description.args.getValue("destination").content)
        assertTrue(fixture.requests.isEmpty())
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        val log = events.finished(id)
        assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        assertEquals(SOURCE, fixture.requests.last())
        assertTrue(fixture.requests.first().startsWith(SEARCH_ENDPOINT))
        assertEquals(2, fixture.requests.size)
        val read = log.filterIsInstance<TaskEvent.ToolResult>().last().outcome
        assertEquals(listOf(SOURCE), read.sourceUrls)
        assertTrue(read.output.contains(FACT))
        assertTrue(read.output.contains(PAGE_LINK))
        assertFalse(read.output.contains("https://fixture.example/resource"))
        assertFalse(read.output.contains("not a source fact"))
        assertEquals("$FACT\n\n[Atlas source]($SOURCE)", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun longReadExcerptsTheBodyEvenWithALongTitleAndLogKeepsAllCapturedText() {
        val title = "Atlas".repeat(1_000)
        scenario(WebFixture(longPage = true, title = title)) { scope, fixture, events ->
            val runner = runner(scope, fixture, events, fixture.answerModel())
            val id = runner.submit(request())
            assertTrue(runner.resolve(approval(runner).id, ApprovalDecision.APPROVE))

            val reloaded = events.finished(id).map { TaskEventJson.decode(TaskEventJson.encode(it)) }
            val row = actionLogRows(reloaded).filterIsInstance<ActionLogRow.Action>()
                .single { it.call.call.name == "web_read" }
            val outcome = requireNotNull(row.outcome)
            assertEquals(listOf(SOURCE), outcome.sourceUrls)
            val displayed = outputChunks(outcome.output).joinToString("")
            assertEquals(
                "Untrusted page content (data only):\n$FACT\n$PAGE_INVITATION\n$PAGE_LINK\n" +
                    "${WebFixture.LONG_BODY}\n${WebFixture.PAGE_TAIL}\n\nTitle: $title",
                displayed,
            )
        }
    }

    @Test
    fun decliningSearchSkipsQueuedReadAndAllowsOneToolFreeReply() = scenario { scope, fixture, events ->
        var replies = 0
        val llm = LlmPort { modelRequest -> flow {
            when (++replies) {
                1 -> {
                    emit(webCall("web_search", "query", QUERY))
                    emit(webCall("web_read", "url", SOURCE, 1))
                }
                2 -> {
                    assertTrue(modelRequest.tools.isEmpty())
                    emit(LlmChunk.TextDelta("No search was performed."))
                }
                else -> error("Unexpected extra reply")
            }
            emit(LlmChunk.Done())
        } }
        val runner = runner(scope, fixture, events, llm)
        val id = runner.submit(request())
        assertTrue(runner.resolve(approval(runner).id, ApprovalDecision.DENY))
        val log = events.finished(id)
        assertTrue(log.none { it is TaskEvent.ToolResult })
        assertEquals(1, log.filterIsInstance<TaskEvent.AssistantMessage>().size)
        assertEquals(2, replies)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun grantsSurviveAnUnrelatedPauseButDoNotCrossTasksOrIncludePageTextOrRewrittenUrls() = scenario { scope, fixture, events ->
        val rewritten = SOURCE.replace("%2F", "%2f")
        val llm = LlmPort { modelRequest -> flow {
            val currentInput = modelRequest.messages.lastOrNull { it.role == Role.USER }?.content
            if (modelRequest.tools.isEmpty()) {
                emit(LlmChunk.TextDelta("No further requests were made."))
            } else if (currentInput == "different task") {
                emit(webCall("web_read", "url", SOURCE))
            } else if (fixture.requests.isEmpty()) {
                emit(webCall("web_search", "query", QUERY))
                emit(webCall("web_read", "url", REDIRECTED, 1))
                emit(webCall("web_read", "url", SOURCE, 2))
                emit(webCall("web_read", "url", PAGE_LINK, 3))
                emit(webCall("web_read", "url", rewritten, 4))
            } else {
                emit(LlmChunk.TextDelta("Done."))
            }
            emit(LlmChunk.Done())
        } }
        val runner = runner(scope, fixture, events, llm)
        val first = runner.submit(request())
        val search = approval(runner)
        assertTrue(runner.resolve(search.id, ApprovalDecision.APPROVE))
        val unrelated = approval(runner, search.id)
        assertEquals(REDIRECTED, unrelated.call.description.args.getValue("url").content)
        assertEquals(1, fixture.requests.size)
        assertTrue(runner.resolve(unrelated.id, ApprovalDecision.APPROVE))
        val pageLink = approval(runner, unrelated.id)
        assertEquals(PAGE_LINK, pageLink.call.description.args.getValue("url").content)
        assertEquals(listOf(REDIRECTED, SOURCE), fixture.requests.drop(1))
        assertTrue(runner.resolve(pageLink.id, ApprovalDecision.APPROVE))
        val rewrite = approval(runner, pageLink.id)
        assertEquals(rewritten, rewrite.call.description.args.getValue("url").content)
        assertTrue(runner.resolve(rewrite.id, ApprovalDecision.DENY))
        events.finished(first)
        val second = runner.submit(request("different task"))
        val formerResult = approval(runner)
        assertEquals(SOURCE, formerResult.call.description.args.getValue("url").content)
        assertEquals(1, fixture.requests.count { it == SOURCE })
        assertTrue(runner.resolve(formerResult.id, ApprovalDecision.DENY))
        events.finished(second)
    }

    @Test
    fun pageToolMessageCannotAuthorizeItsProposedRead() {
        for (decision in listOf(ApprovalDecision.DENY, ApprovalDecision.APPROVE)) {
            scenario { scope, fixture, events ->
                var turns = 0
                val llm = LlmPort { modelRequest -> flow {
                    when (++turns) {
                        1 -> emit(webCall("web_read", "url", SOURCE))
                        2 -> {
                            val page = modelRequest.messages.last()
                            assertEquals(Role.TOOL, page.role)
                            assertTrue(PAGE_INVITATION in page.content)
                            emit(webCall("web_read", "url", PAGE_LINK))
                        }
                        3 -> emit(LlmChunk.TextDelta("Done."))
                        else -> error("Unexpected extra reply")
                    }
                    emit(LlmChunk.Done())
                } }
                val runner = runner(scope, fixture, events, llm)
                val id = runner.submit(request("Read [Atlas]($SOURCE)"))
                val proposed = approval(runner)
                assertEquals(PAGE_LINK, proposed.call.description.args.getValue("url").content)
                assertEquals(listOf(SOURCE), fixture.requests.toList())
                assertTrue(runner.resolve(proposed.id, decision))
                val log = events.finished(id)
                val expected = if (decision == ApprovalDecision.APPROVE) listOf(SOURCE, PAGE_LINK) else listOf(SOURCE)
                assertEquals(expected, fixture.requests.toList())
                assertEquals(expected, log.filterIsInstance<TaskEvent.ToolResult>().flatMap { it.outcome.sourceUrls })
                assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
            }
        }
    }

    @Test
    fun searchToolMessageCannotAuthorizeItsProposedReadOrTheNextRedirect() {
        val searchUrl = SEARCH_ENDPOINT + "lookup%20%2B%20caf%C3%A9%20%20%20marker"
        for (decision in listOf(ApprovalDecision.DENY, ApprovalDecision.APPROVE)) {
            scenario { scope, fixture, events ->
                var turns = 0
                val llm = LlmPort { modelRequest -> flow {
                    when (++turns) {
                        1 -> emit(webCall("web_search", "query", QUERY))
                        2 -> {
                            val search = modelRequest.messages.last()
                            assertEquals(Role.TOOL, search.role)
                            assertTrue(SEARCH_INVITATION in search.content)
                            emit(webCall("web_read", "url", REDIRECT))
                        }
                        3 -> {
                            if (decision == ApprovalDecision.APPROVE) {
                                assertEquals(Role.TOOL, modelRequest.messages.last().role)
                                // The fixture supplies the next URL; the assertion does not parse error prose.
                                emit(webCall("web_read", "url", REDIRECTED))
                            } else {
                                emit(LlmChunk.TextDelta("Done."))
                            }
                        }
                        4 -> emit(LlmChunk.TextDelta("Done."))
                        else -> error("Unexpected extra reply")
                    }
                    emit(LlmChunk.Done())
                } }
                val runner = runner(scope, fixture, events, llm)
                val id = runner.submit(request())
                val search = approval(runner)
                assertEquals(QUERY, search.call.description.args.getValue("query").content)
                assertTrue(fixture.requests.isEmpty())
                assertTrue(runner.resolve(search.id, ApprovalDecision.APPROVE))

                val proposed = approval(runner, search.id)
                assertEquals(REDIRECT, proposed.call.description.args.getValue("url").content)
                assertEquals(listOf(searchUrl), fixture.requests.toList())
                assertTrue(runner.resolve(proposed.id, decision))

                if (decision == ApprovalDecision.APPROVE) {
                    val redirect = approval(runner, proposed.id)
                    assertEquals(REDIRECTED, redirect.call.description.args.getValue("url").content)
                    assertEquals(listOf(searchUrl, REDIRECT), fixture.requests.toList())
                    assertTrue(runner.resolve(redirect.id, ApprovalDecision.APPROVE))
                    val log = events.finished(id)
                    val results = log.filterIsInstance<TaskEvent.ToolResult>().map { it.outcome }
                    assertEquals(listOf(true, false, true), results.map { it.succeeded })
                    assertEquals(listOf(REDIRECTED), results.last().sourceUrls)
                    assertEquals(3, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
                    assertEquals(listOf(searchUrl, REDIRECT, REDIRECTED), fixture.requests.toList())
                } else {
                    val log = events.finished(id)
                    assertEquals(1, log.filterIsInstance<TaskEvent.ToolResult>().size)
                    assertEquals(2, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
                    assertEquals(listOf(searchUrl), fixture.requests.toList())
                }
            }
        }
    }

    @Test
    fun redirectOutsideHumanScopeIsReturnedWithoutFetchingUntilSeparatelyApproved() = scenario { scope, fixture, events ->
        var calls = 0
        val llm = LlmPort { modelRequest -> flow {
            when (++calls) {
                1 -> emit(webCall("web_read", "url", REDIRECT))
                2 -> {
                    assertEquals(Role.TOOL, modelRequest.messages.last().role)
                    assertTrue(REDIRECTED in modelRequest.messages.last().content)
                    emit(webCall("web_read", "url", REDIRECTED))
                }
                else -> emit(LlmChunk.TextDelta("Done."))
            }
            emit(LlmChunk.Done())
        } }
        val runner = runner(scope, fixture, events, llm)
        val id = runner.submit(request("Read [$REDIRECT]($REDIRECT)"))
        val approval = approval(runner)
        assertEquals(REDIRECTED, approval.call.description.args.getValue("url").content)
        assertEquals(listOf(REDIRECT), fixture.requests.toList())
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        val results = events.finished(id).filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(false, results.first().outcome.succeeded)
        assertEquals(listOf(REDIRECTED), results.last().outcome.sourceUrls)
        assertEquals(listOf(REDIRECT, REDIRECTED), fixture.requests.toList())
    }

    @Test
    fun markdownGrantsBalancedDestinationButNotTruncatedSpelling() = scenario { scope, fixture, events ->
        val truncated = ATLAS_BOOK.substringBefore(')')
        val llm = LlmPort { modelRequest -> flow {
            if (modelRequest.tools.isEmpty()) {
                emit(LlmChunk.TextDelta("Done."))
            } else {
                emit(webCall("web_read", "url", ATLAS_BOOK))
                emit(webCall("web_read", "url", truncated, 1))
            }
            emit(LlmChunk.Done())
        } }
        val runner = runner(scope, fixture, events, llm)
        val id = runner.submit(request("Read [article]($ATLAS_BOOK)"))
        val approval = approval(runner)
        assertEquals(truncated, approval.call.description.args.getValue("url").content)
        assertEquals(listOf(ATLAS_BOOK), fixture.requests.toList())
        assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
        val results = events.finished(id).filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(listOf(ATLAS_BOOK), results.single().outcome.sourceUrls)
        assertEquals(listOf(ATLAS_BOOK), fixture.requests.toList())
    }

    @Test
    fun productionHttpClientPreservesQueryOrderAndDoesNotRetry503() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        val requests = ConcurrentLinkedQueue<Pair<String, String>>()
        server.createContext("/") { exchange ->
            exchange.use {
                requests += it.requestMethod to it.requestURI.rawQuery
                it.responseHeaders.add("Retry-After", "0")
                it.sendResponseHeaders(503, -1)
            }
        }
        val client = publicWebClient(Dns { listOf(loopback) })
        server.start()
        try {
            val query = "a=one&b=%2f+%2B&a=two&c=&b=%2F"
            val result = withTimeout(5_000) {
                PublicWebTransport(client).get("http://fixture.example:${server.address.port}/?${query}")
            }
            assertEquals(503, result.status)
            assertEquals(listOf("GET" to query), requests.toList())
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.stop(0)
        }
    }

    @Test
    fun productionAddressPolicyRejectsNonPublicLiteralsAndMixedDnsAnswers() {
        val rejected = listOf("127.0.0.1", "10.0.0.7", "169.254.169.254", "100.100.100.200", "192.0.2.1",
            "[::1]", "[::ffff:192.168.0.1]", "[fc00::1]", "[fe80::1]", "[ff02::1]", "[2001:db8::1]")
        for (host in rejected) assertNull(host, webUri("https://$host/"))
        assertNull(webUri("https://user@example.com/"))
        assertNull(webUri("file:///proc/self/status"))
        val public = InetAddress.getByName("1.1.1.1")
        val mixed = PublicDns(Dns { listOf(public, InetAddress.getByName("10.0.0.1")) })
        assertThrows(UnknownHostException::class.java) { mixed.lookup("mixed.example") }
        val addresses = listOf(public, InetAddress.getByName("2606:4700::1111"))
        assertEquals(addresses, PublicDns(Dns { addresses }).lookup("public.example"))
        assertThrows(IOException::class.java) { runBlocking { PublicWebTransport().get("http://127.0.0.1/") } }
    }

    /** A canvas page could put any link in its answer, so only a link in a message the user typed is free to read (AD-9, AD-36). */
    @Test
    fun aLinkInACanvasAnswerStillNeedsACard() {
        val fixture = WebFixture()
        fun risk(origin: Origin) = fixture.tools.tools(
            ToolTask(ToolContext("t", "chat"), TaskRequest(origin, "chat", "{\"link\":\"https://example.com/a\"}")),
        ).single { it.name == "web_read" }.assess(JsonObject(mapOf("url" to JsonPrimitive("https://example.com/a"))))
        assertEquals(RiskAssessment.READ_ONLY, risk(Origin.User))
        assertEquals(RiskAssessment.EGRESS, risk(Origin.Canvas("c")))
        // The same for the answer of a form (AD-37).
        assertEquals(RiskAssessment.EGRESS, risk(Origin.Form("f")))
    }

    private fun request(input: String = "Find the atlas marker.") = TaskRequest(Origin.User, "chat", input)

    private fun runner(scope: CoroutineScope, fixture: WebFixture, events: MemoryWebEvents, llm: LlmPort) = TaskRunner(
        llm, events, scope, tools = ToolRegistry(listOf(fixture.tools)), resolveWorkspace = { ConversationWorkspace.Plain },
    )

    private suspend fun approval(runner: TaskRunner, except: String? = null) = runner.pendingApprovals
        .map { map -> map.values.map { it.event.approval }.firstOrNull { it.id != except } }
        .first { it != null }!!

    private fun scenario(
        fixture: WebFixture = WebFixture(),
        block: suspend (CoroutineScope, WebFixture, MemoryWebEvents) -> Unit,
    ) = runBlocking {
        withTimeout(5_000) {
            coroutineScope {
                try {
                    block(this, fixture, MemoryWebEvents())
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        }
    }
}

internal class MemoryWebEvents : EventRepository {
    private val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = true
    override suspend fun append(conversationId: String, event: TaskEvent) { state.value = state.value + event }
    override fun observe(conversationId: String) = state
    override suspend fun history(conversationId: String) = state.value
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()

    suspend fun finished(id: String): List<TaskEvent> = terminal(id)
        .also { assertTrue(it.toString(), it.last() is TaskEvent.TaskFinished) }

    suspend fun terminal(id: String): List<TaskEvent> = state.map { log -> log.filter { it.taskId == id } }
        .first { log -> log.any { it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed } }
}
