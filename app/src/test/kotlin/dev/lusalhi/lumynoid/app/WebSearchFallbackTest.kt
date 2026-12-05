package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.WebFixture.Companion.FACT
import dev.lusalhi.lumynoid.app.WebFixture.Companion.QUERY
import dev.lusalhi.lumynoid.app.WebFixture.Companion.SEARCH_ENDPOINT
import dev.lusalhi.lumynoid.app.WebFixture.Companion.SOURCE
import dev.lusalhi.lumynoid.app.web.BRAVE_SEARCH_ENDPOINT
import dev.lusalhi.lumynoid.app.web.DuckDuckGoSearch
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.app.web.WebSearchRoute
import dev.lusalhi.lumynoid.app.web.WebSearchSettingsSnapshot
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.WebTransport
import dev.lusalhi.lumynoid.app.web.configuredWebSearchRoutes
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.app.web.searxEndpointOrNull
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.FallbackTool
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.ToolTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException

class WebSearchFallbackTest {
    @Test
    fun primarySuccessAndRecognizedEmptyNeverOfferABackup() {
        for (empty in listOf(false, true)) {
            scenario(
                primary = if (empty) html("<div class='result--no-result'>No results.</div>") else null,
                model = { fixture -> if (empty) searchOnlyModel(expectingEmpty = true) else fixture.answerModel() },
            ) {
                val id = submit()
                approve(awaitSearch(DDG))
                val log = events.finished(id)
                assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
                assertTrue(log.filterIsInstance<TaskEvent.ToolCallRequested>().none { it.auditOnly })
                assertEquals(if (empty) listOf(DDG_URL) else listOf(DDG_URL, SOURCE), urls())
                assertEquals(0, keyReads.get())
                assertTrue(wire.requests.none { it.header(KEY_HEADER) != null })
            }
        }
    }

    @Test
    fun approvedJsonSearchUsesTheExactQueryAndSupportsACredentialFreeRead() {
        for (useBrave in listOf(false, true)) {
            scenario(
                primary = html("<p>Challenge, not a DuckDuckGo results page.</p>"),
                searx = {
                    if (useBrave) WebResponse(302, location = REDIRECT_TARGET)
                    else json("""{"results":[${row(SOURCE, "content")},${row(PRIVATE_URL, "content")}]}""")
                },
                model = { fixture -> fixture.answerModel { request ->
                    assertFalse(KEY in request.toString())
                    assertFalse("invalid response" in request.toString())
                    assertFalse(PRIVATE_URL in request.toString())
                } },
            ) {
                val id = submit()
                val primary = awaitSearch(DDG)
                assertTrue(urls().isEmpty())
                approve(primary)
                val searx = awaitSearch(SEARX, primary)
                assertEquals(listOf(DDG_URL), urls())
                assertEquals(0, keyReads.get())
                approve(searx)
                val expected = mutableListOf(DDG_URL, SEARX_URL)
                if (useBrave) {
                    val brave = awaitSearch(BRAVE, searx)
                    assertEquals(expected, urls())
                    assertEquals(0, keyReads.get())
                    approve(brave)
                    expected += BRAVE_URL
                }
                val log = events.finished(id)
                expected += SOURCE
                assertEquals(expected, urls())
                assertEquals(if (useBrave) 1 else 0, keyReads.get())
                assertEquals(expected.map { if (it == BRAVE_URL) KEY else null }, wire.requests.map { it.header(KEY_HEADER) })
                assertEquals(expected.map { if (it in setOf(SEARX_URL, BRAVE_URL)) "application/json" else HTML_ACCEPT },
                    wire.requests.map { it.header("Accept") })
                assertTrue(wire.requests.all { it.method == "GET" && it.header("Authorization") == null && it.header("Cookie") == null })
                assertTrue(log.none { KEY in TaskEventJson.encode(it) })
                assertEquals(if (useBrave) 3 else 2, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
                val attempts = log.filterIsInstance<TaskEvent.ToolCallRequested>().filter { it.calls.single().call.name == "web_search" }
                val searchIds = attempts.map { it.calls.single().call.id }
                assertEquals(searchIds.size, searchIds.toSet().size)
                assertEquals(listOf(false) + List(searchIds.size - 1) { true }, attempts.map { it.auditOnly })
                val results = log.filterIsInstance<TaskEvent.ToolResult>()
                assertEquals(searchIds, results.dropLast(1).map { it.callId })
                assertEquals(List(searchIds.size - 1) { null } + searchIds.first(), results.dropLast(1).map { it.modelCallId })
                assertEquals(List(searchIds.size - 1) { false } + true, results.dropLast(1).map { it.outcome.succeeded })
                assertEquals(listOf(SOURCE), results.last().outcome.sourceUrls)
                assertEquals("$FACT\n\n[Atlas source]($SOURCE)", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
            }
        }
    }

    @Test
    fun aRecognizedEmptyBackupDoesNotAdvanceTheRoute() = scenario(
        searx = { json("""{"results":[]}""") },
        model = { searchOnlyModel(expectingEmpty = true) },
    ) {
        val id = submit()
        val primary = awaitSearch(DDG)
        approve(primary)
        approve(awaitSearch(SEARX, primary))
        val log = events.finished(id)
        assertEquals(2, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        assertEquals(listOf(DDG_URL, SEARX_URL), urls())
        assertEquals(0, keyReads.get())
    }

    @Test
    fun reconfiguredSearxAndDisabledBraveDoNotSendTheApprovedQuery() {
        scenario(model = { searchOnlyModel() }) {
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            val searx = awaitSearch(SEARX, primary)
            config = config.copy(searxEndpoint = "https://replacement.example/search")
            approve(searx)
            assertFailure(id, FailureReason.APPROVAL_CHANGED)
            assertEquals(listOf(DDG_URL), urls())
            assertEquals(0, keyReads.get())
        }
        val keyStarted = CompletableDeferred<Unit>()
        val allowKey = CompletableDeferred<Unit>()
        scenario(
            key = { keyStarted.complete(Unit); allowKey.await(); KEY },
            model = { searchOnlyModel() },
        ) {
            config = config.copy(searxEnabled = false)
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            val brave = awaitSearch(BRAVE, primary)
            assertEquals(0, keyReads.get())
            approve(brave)
            keyStarted.await()
            config = config.copy(braveEnabled = false)
            allowKey.complete(Unit)
            assertFailure(id, FailureReason.APPROVAL_CHANGED)
            assertEquals(listOf(DDG_URL), urls())
        }
    }

    @Test
    fun decliningABackupSkipsTheRemainingRouteAndAllowsOneToolFreeReply() {
        var calls = 0
        scenario(model = {
            LlmPort { request -> flow {
                when (++calls) {
                    1 -> emit(webCall("web_search", "query", QUERY))
                    2 -> {
                        assertTrue(request.tools.isEmpty())
                        val call = request.messages.flatMap { it.toolCalls }.single()
                        assertEquals(call.id, request.messages.single { it.role == Role.TOOL }.toolCallId)
                        emit(LlmChunk.TextDelta("The backup was declined."))
                    }
                    else -> error("Unexpected model reply after decline")
                }
                emit(LlmChunk.Done)
            } }
        }) {
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            decide(awaitSearch(SEARX, primary), ApprovalDecision.DENY)
            val log = events.finished(id)
            assertEquals(listOf(DDG_URL), urls())
            assertEquals(0, keyReads.get())
            assertEquals(2, calls)
            assertEquals(2, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
            assertEquals(primary.call.call.id, log.filterIsInstance<TaskEvent.ToolResult>().single().callId)
        }
    }

    @Test
    fun braveReflectsSettingsChangedWhileSearxApprovalIsPending() {
        for (enableWhileWaiting in listOf(false, true)) scenario(
            model = { fixture -> if (enableWhileWaiting) fixture.answerModel() else searchOnlyModel() },
        ) {
            config = CONFIG.copy(braveEnabled = !enableWhileWaiting)
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            val searx = awaitSearch(SEARX, primary)
            config = config.copy(braveEnabled = enableWhileWaiting)
            approve(searx)
            if (enableWhileWaiting) {
                val brave = awaitSearch(BRAVE, searx)
                assertEquals(listOf(DDG_URL, SEARX_URL), urls())
                approve(brave)
                assertEquals(listOf(DDG_URL, SEARX_URL, BRAVE_URL, SOURCE), urlsAfterFinish(id))
            } else {
                val log = assertFailure(id, FailureReason.WEB_SEARCH_EXHAUSTED)
                assertEquals(2, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
                assertEquals(listOf(DDG_URL, SEARX_URL), urls())
                assertEquals(0, keyReads.get())
            }
        }
    }

    @Test
    fun oversizedMetadataStillLetsTheModelReadTheFirstEligibleResult() {
        val tooLong = "https://fixture.example/" + "x".repeat(1024)
        val title = "t".repeat(40_000)
        val snippet = "\u0001".repeat(40_000)
        val urls = listOf(SOURCE) + List(5) { "https://fixture.example/result-$it" }
        val response = json((listOf(row(tooLong, "content")) + urls.map { row(it, "content", title, snippet) })
            .joinToString(",", """{"results":[""", "]}"))
        scenario(searx = { response }, model = { fixture -> fixture.answerModel { request ->
            val result = request.messages.firstOrNull { it.role == Role.TOOL } ?: return@answerModel
            val rows = Json.parseToJsonElement(result.content.substringAfter('\n')).jsonArray
            assertEquals(urls.take(4), rows.map { it.jsonObject.getValue("url").jsonPrimitive.content })
            assertTrue(rows.all { it.jsonObject.getValue("title").jsonPrimitive.content == title.take(120) })
            assertTrue(rows.all { it.jsonObject.getValue("snippet").jsonPrimitive.content == " ".repeat(240) })
        } }) {
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            approve(awaitSearch(SEARX, primary))
            assertEquals(listOf(DDG_URL, SEARX_URL, SOURCE), urlsAfterFinish(id))
        }
    }

    @Test
    fun aPrimaryFailureWithoutBackupsEndsWithSearchExhaustion() = scenario(model = { searchOnlyModel() }) {
        config = WebSearchConfig(primary = WebSearchChoice.DUCKDUCKGO)
        val id = submit()
        approve(awaitSearch(DDG))
        val log = assertFailure(id, FailureReason.WEB_SEARCH_EXHAUSTED)
        assertEquals(listOf(DDG_URL), urls())
        assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        assertEquals("Web search returned HTTP 503.", log.filterIsInstance<TaskEvent.ToolResult>().single().outcome.output)
    }

    @Test
    fun searchTransportFailuresExposeOnlySafeCategories() = runBlocking {
        val failures = listOf(
            UnknownHostException(KEY) to "Web search DNS failed or returned an unusable address.",
            SSLHandshakeException(KEY) to "Web search TLS connection failed.",
            SocketTimeoutException(KEY) to "Web search request timed out or was interrupted.",
            ConnectException(KEY) to "Web search could not connect or lost the connection.",
        )
        for ((error, diagnostic) in failures) {
            val transport = WebTransport { throw error }
            val search = WebTools(transport) { WebSearchRoute(DuckDuckGoSearch(transport)) }
                .tools(TOOL_TASK).single { it.name == "web_search" }
            val outcome = search.execute(QUERY_ARGS, TOOL_TASK.context)
            assertEquals(false, outcome.succeeded)
            assertEquals(diagnostic, outcome.output)
        }
    }

    @Test
    fun automaticRouteRequiresSeparateApprovalThroughTheLastConfiguredBackup() = scenario(
        brave = { WebResponse(429) }, model = { searchOnlyModel() },
    ) {
        config = CONFIG.copy(primary = WebSearchChoice.AUTOMATIC)
        val providers = listOf(WebSearchChoice.EXA, WebSearchChoice.PARALLEL, WebSearchChoice.FIRECRAWL, WebSearchChoice.KEENABLE)
        val destinations = providers.map { "${it.label} — ${it.endpoint}" } + listOf(SEARX, BRAVE)
        val endpoints = providers.map { checkNotNull(it.endpoint) } + listOf(SEARX_URL, BRAVE_URL)
        val id = submit()
        var previous: ToolApproval? = null
        for ((index, destination) in destinations.withIndex()) {
            val approval = awaitSearch(destination, previous)
            assertEquals(endpoints.take(index), urls())
            assertEquals(0, keyReads.get())
            approve(approval)
            previous = approval
        }
        val log = assertFailure(id, FailureReason.WEB_SEARCH_EXHAUSTED)
        assertEquals(endpoints, urls())
        assertEquals(destinations.size, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        for ((choice, request) in providers.zip(wire.requests)) {
            assertEquals("POST", request.method)
            assertNull(request.header("Authorization"))
            assertNull(request.header(KEY_HEADER))
            assertNull(request.header("Cookie"))
            val body = Buffer().apply { checkNotNull(request.body).writeTo(this) }.readUtf8()
            val payload = Json.parseToJsonElement(body).jsonObject
            val args = if (choice.usesMcp) payload.getValue("params").jsonObject.getValue("arguments").jsonObject else payload
            val sentQuery = if (choice == WebSearchChoice.PARALLEL) args.getValue("search_queries").jsonArray.single()
            else args.getValue("query")
            assertEquals(QUERY, sentQuery.jsonPrimitive.content)
            if (choice == WebSearchChoice.KEENABLE) assertEquals("Lumynoid", request.header("X-Keenable-Title"))
        }
        assertEquals(KEY, wire.requests.last().header(KEY_HEADER))
    }

    @Test
    fun changingPrimaryInvalidatesAnOutstandingApprovalEvenIfRestored() {
        for (restore in listOf(false, true)) scenario(model = { searchOnlyModel() }) {
            val id = submit()
            val old = awaitSearch(DDG)
            config = config.copy(primary = WebSearchChoice.TAVILY)
            if (restore) config = CONFIG
            approve(old)
            assertFailure(id, FailureReason.APPROVAL_CHANGED)
            assertTrue(urls().isEmpty())
        }
    }

    @Test
    fun fixedTavilySendsNoCredentialsAndItsTypedResultCanBeRead() = scenario(
        keyless = json("""{"results":[${row(SOURCE, "content")}]}"""),
    ) {
        config = WebSearchConfig(primary = WebSearchChoice.TAVILY)
        val endpoint = checkNotNull(WebSearchChoice.TAVILY.endpoint)
        val id = submit()
        val card = awaitSearch("Tavily — $endpoint")
        assertTrue(urls().isEmpty())
        approve(card)
        val log = events.finished(id)
        assertEquals(listOf(endpoint, SOURCE), urls())
        assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        assertEquals("$FACT\n\n[Atlas source]($SOURCE)", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        val searchRequest = wire.requests.first()
        assertEquals("keyless", searchRequest.header("X-Tavily-Access-Mode"))
        assertNull(searchRequest.header("Authorization"))
        assertNull(searchRequest.header(KEY_HEADER))
        assertNull(wire.requests.last().header("X-Tavily-Access-Mode"))
    }

    @Test
    fun exaTypedResultIsReadableWithoutRepeatingApproval() = scenario(
        keyless = json(
            """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":${JsonPrimitive(
                """{"results":[{"title":"Atlas","url":"$SOURCE","highlights":["Research notes."]}]}""",
            )}}]}}""",
        ),
    ) {
        config = WebSearchConfig()
        val endpoint = checkNotNull(WebSearchChoice.EXA.endpoint)
        val id = submit()
        val search = awaitSearch("Exa — $endpoint")
        approve(search)
        val log = events.finished(id)
        assertEquals(listOf(endpoint, SOURCE), urls())
        assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        assertEquals("$FACT\n\n[Atlas source]($SOURCE)", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun credentialEchoAndTransportErrorsNeverReachTheEventLogOrModel() {
        val replies: List<() -> WebResponse> = listOf(
            { throw IOException("Do not expose $KEY or $REDIRECT_TARGET") },
            { json("""{"web":{"results":[${row(SOURCE, "description", title = KEY)}]}}""") },
            { json("""{"web":{"results":[${row(SOURCE, "description", title = "&#x66;${KEY.drop(1)}")}]}}""") },
            { json("""{"web":{"results":[${row(SOURCE, "description", snippet = KEY)}]}}""") },
            { json("""{"web":{"results":[${row(SOURCE, "description", snippet = "&#102;${KEY.drop(1)}")}]}}""") },
            { json("""{"web":{"results":[${row("$SOURCE&token=%66${KEY.drop(1)}", "description")}]}}""") },
            { json("""{"web":{"results":[${row("$SOURCE&token=%26%23x66%3B${KEY.drop(1)}", "description")}]}}""") },
            { json("""{"web":{"results":[${row("$SOURCE&token=&#37;66${KEY.drop(1)}", "description")}]}}""") },
            { WebResponse(302, location = "$REDIRECT_TARGET?key=$KEY") },
        )
        for (reply in replies) scenario(brave = reply, model = { searchOnlyModel() }) {
            config = config.copy(searxEnabled = false)
            val id = submit()
            val primary = awaitSearch(DDG)
            approve(primary)
            val brave = awaitSearch(BRAVE, primary)
            assertEquals(0, keyReads.get())
            approve(brave)
            val log = assertFailure(id, FailureReason.WEB_SEARCH_EXHAUSTED)
            assertTrue(log.none { KEY in TaskEventJson.encode(it) || REDIRECT_TARGET in TaskEventJson.encode(it) })
            assertEquals(listOf(DDG_URL, BRAVE_URL), urls())
            assertEquals(KEY, wire.requests.last().header(KEY_HEADER))
        }
    }

    @Test
    fun skillDiscoveryDoesNotSendBraveQueryWhenApprovalExpiresDuringKeyLookup() = runBlocking {
        withTimeout(5_000) {
            coroutineScope {
                val keyRequested = CompletableDeferred<Unit>()
                val key = CompletableDeferred<String>()
                val elapsed = AtomicLong()
                val events = MemoryWebEvents()
                WireWeb { WebResponse(503) }.use { wire ->
                    val settings = WebSearchSettingsSnapshot(CONFIG.copy(searxEnabled = false))
                    val tools = makeTools(wire.transport, { settings }) {
                        keyRequested.complete(Unit)
                        key.await()
                    }
                    val runner = TaskRunner(
                        LlmPort { error("Discovery must not ask a model") }, events, this,
                        elapsedMillis = elapsed::get, resolveWorkspace = { ConversationWorkspace.Plain },
                        skillSearch = tools::skillSearch,
                    )
                    try {
                        val scenario = Scenario(runner, events, wire, MutableStateFlow(settings), AtomicInteger())
                        val id = runner.submitSkillSearch(TOOL_TASK.request.conversationId, QUERY)
                        scenario.approve(scenario.awaitSearch(DDG))
                        scenario.approve(scenario.awaitSearch(BRAVE))
                        keyRequested.await()
                        elapsed.set(12 * 60 * 60 * 1_000L)
                        key.complete(KEY)
                        scenario.assertFailure(id, FailureReason.APPROVAL_EXPIRED)
                        assertEquals(listOf(DDG_URL), scenario.urls())
                    } finally {
                        coroutineContext.cancelChildren()
                    }
                }
            }
        }
    }

    @Test
    fun parsesOnlyProviderShapedJsonAndGrantsOnlyExactPublicResultUrls() = runBlocking {
        val results = """{"results":[${row(SOURCE, "content")},${row(PRIVATE_URL, "content")},${row("https://user@fixture.example/", "content")},${row("not a URL", "content")}]}"""
        var response = json(results)
        WireWeb { response }.use { wire ->
            val settings = WebSearchSettingsSnapshot(CONFIG)
            val tools = makeTools(wire.transport, { settings }) { KEY }.tools(TOOL_TASK)
            val read = tools.single { it.name == "web_read" }
            val search = tools.single { it.name == "web_search" } as FallbackTool
            val searx = requireNotNull(search.fallbackAttempt(0))
            val brave = requireNotNull(search.fallbackAttempt(1))
            val found = searx.execute(QUERY_ARGS, TOOL_TASK.context)
            assertEquals(true, found.succeeded)
            assertTrue("\"url\":\"$SOURCE\"" in found.output)
            assertTrue("\"snippet\":\"Fixture snippet\"" in found.output)
            val tooLong = "https://fixture.example/" + "x".repeat(1024)
            val hidden = "https://fixture.example/hidden"
            val urls = listOf(tooLong, SOURCE, "https://fixture.example/2", "https://fixture.example/3", "https://fixture.example/4", hidden)
            response = json(urls.joinToString(",", """{"results":[""", "]}") { row(it, "content") })
            val bounded = searx.execute(QUERY_ARGS, TOOL_TASK.context)
            assertFalse(hidden in bounded.output)
            assertEquals(RiskAssessment.EGRESS, read.assess(urlArgs(hidden)))
            assertEquals(RiskAssessment.EGRESS, read.assess(urlArgs(tooLong)))
            assertEquals(RiskAssessment.EGRESS, read.assess(urlArgs(tooLong.take(1024))))
            assertFalse(PRIVATE_URL in found.output)
            assertFalse("user@" in found.output)
            assertEquals(RiskAssessment.READ_ONLY, read.assess(urlArgs(SOURCE)))
            assertEquals(RiskAssessment.EGRESS, read.assess(urlArgs(SOURCE.replace("%2F", "%2f"))))
            assertEquals(RiskAssessment.DENIED, read.assess(urlArgs(PRIVATE_URL)))
            response = json("""{"web":{"results":[${row(SOURCE, "description")}]}}""")
            val braveResult = brave.execute(QUERY_ARGS, TOOL_TASK.context)
            assertEquals(true, braveResult.succeeded)
            assertTrue("\"snippet\":\"Fixture snippet\"" in braveResult.output)
            val emptyBrave = listOf("""{"web":{"results":[]}}""", """{"type":"search","query":{"original":${JsonPrimitive(QUERY)}}}""")
            for (body in emptyBrave) {
                response = json(body)
                val outcome = brave.execute(QUERY_ARGS, TOOL_TASK.context)
                assertEquals(true, outcome.succeeded)
                assertTrue(outcome.output.endsWith("\n[]"))
            }
            val failures = listOf(
                WebResponse(429), WebResponse(206, contentType = "application/json"), html(results),
                json("{}"), json("""{"results":null}"""), json("""{"results":{}}"""),
                json("""{"results":[{"url":"$SOURCE","title":3}]}"""),
                json("""{"results":[{"url":"$SOURCE","title":"Atlas","content":secret}]}"""),
                json("""{"results":[${row(PRIVATE_URL, "content")}]}"""),
            )
            for (failure in failures) {
                response = failure
                val outcome = searx.execute(QUERY_ARGS, TOOL_TASK.context)
                assertEquals(false, outcome.succeeded)
                val diagnostic = if (failure.status == 200) "Web search returned an invalid response."
                else "Web search returned HTTP ${failure.status}."
                assertEquals(diagnostic, outcome.output)
            }
            for (body in listOf("{}", """{"type":"search","query":{"original":"wrong"}}""", """{"web":{"results":{}}}""")) {
                response = json(body)
                assertEquals(false, brave.execute(QUERY_ARGS, TOOL_TASK.context).succeeded)
            }
        }
    }

    @Test
    fun searxRequiresAnExactPublicHttpsSearchEndpointAndTransportRejectsMisroutedCredentials() {
        assertEquals(SEARX_ENDPOINT, searxEndpointOrNull(" HTTPS://SEARX.FIXTURE.EXAMPLE:443/search "))
        val invalid = listOf(
            "http://searx.fixture.example/search", "https://searx.fixture.example/search/",
            "https://searx.fixture.example/a/../search", "https://searx.fixture.example/%73earch",
            "$SEARX_ENDPOINT?", "$SEARX_ENDPOINT#", "https://user:password@searx.fixture.example/search",
            "https://127.0.0.1/search", "https://localhost/search", "https://[::1]/search",
        )
        for (endpoint in invalid) assertNull(endpoint, searxEndpointOrNull(endpoint))
        WireWeb { error("Rejected requests must not enter the client") }.use { wire ->
            for (url in listOf(SEARX_URL, "${BRAVE_SEARCH_ENDPOINT}/elsewhere?q=hello", "http://api.search.brave.com/res/v1/web/search?q=hello")) {
                assertThrows(IOException::class.java) { runBlocking { wire.transport.getJson(url, KEY) } }
            }
            assertTrue(wire.requests.isEmpty())
        }
    }

    private fun scenario(
        primary: WebResponse? = WebResponse(503),
        searx: () -> WebResponse = { WebResponse(503) },
        brave: () -> WebResponse = { json("""{"web":{"results":[${row(SOURCE, "description")} ]}}""") },
        keyless: WebResponse = WebResponse(500),
        key: suspend () -> String? = { KEY },
        model: (WebFixture) -> LlmPort = { it.answerModel() },
        block: suspend Scenario.() -> Unit,
    ) = runBlocking {
        withTimeout(5_000) {
            coroutineScope {
                val fixture = WebFixture()
                WireWeb { request ->
                    when (val url = request.url.toString()) {
                        DDG_URL -> primary ?: fixture.response(url)
                        SEARX_URL -> searx()
                        BRAVE_URL -> brave()
                        SOURCE -> fixture.response(url)
                        else -> keyless
                    }
                }.use { wire ->
                    val settings = MutableStateFlow(WebSearchSettingsSnapshot(CONFIG))
                    val keyReads = AtomicInteger()
                    val events = MemoryWebEvents()
                    val tools = makeTools(wire.transport, { settings.value }) { keyReads.incrementAndGet(); key() }
                    val runner = TaskRunner(
                        model(fixture), events, this, tools = ToolRegistry(listOf(tools)),
                        resolveWorkspace = { ConversationWorkspace.Plain },
                    )
                    try {
                        Scenario(runner, events, wire, settings, keyReads).block()
                    } finally {
                        coroutineContext.cancelChildren()
                    }
                }
            }
        }
    }

    private class Scenario(
        private val runner: TaskRunner,
        val events: MemoryWebEvents,
        val wire: WireWeb,
        private val settings: MutableStateFlow<WebSearchSettingsSnapshot>,
        val keyReads: AtomicInteger,
    ) {
        var config: WebSearchConfig
            get() = settings.value.config
            set(value) { settings.value = settings.value.withConfig(value) }

        suspend fun submit() = runner.submit(TOOL_TASK.request)
        fun urls() = wire.requests.map { it.url.toString() }

        suspend fun urlsAfterFinish(id: String): List<String> {
            events.finished(id)
            return urls()
        }

        suspend fun awaitSearch(destination: String, previous: ToolApproval? = null): ToolApproval {
            val approval = runner.pendingApprovals.mapNotNull { map ->
                map.values.map { it.event.approval }.firstOrNull { it.id != previous?.id }
            }.first()
            assertEquals("web_search", approval.call.description.key)
            assertEquals(RiskAssessment.EGRESS, approval.risk)
            assertEquals(QUERY, approval.call.description.args.getValue("query").content)
            assertEquals(destination, approval.call.description.args.getValue("destination").content)
            return approval
        }

        suspend fun approve(approval: ToolApproval) = decide(approval, ApprovalDecision.APPROVE)

        suspend fun decide(approval: ToolApproval, decision: ApprovalDecision) {
            assertTrue(runner.resolve(approval.id, decision))
        }

        suspend fun assertFailure(id: String, reason: FailureReason): List<TaskEvent> {
            val log = events.terminal(id)
            assertEquals(reason, (log.last() as TaskEvent.TaskFailed).reason)
            assertTrue(log.none { it is TaskEvent.AssistantMessage })
            return log
        }
    }

    private class WireWeb(reply: (Request) -> WebResponse) : Closeable {
        val requests = CopyOnWriteArrayList<Request>()
        private val client = publicWebClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val response = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(response.status).message("Fixture response").body(response.body.toResponseBody()).apply {
                    response.contentType?.let { header("Content-Type", it) }
                    response.location?.let { header("Location", it) }
                }.build()
        }.build()
        val transport = PublicWebTransport(client)

        override fun close() {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private companion object {
        const val KEY = "fixture-only-brave-key-not-a-credential"
        const val KEY_HEADER = "X-Subscription-Token"
        const val SEARX_ENDPOINT = "https://searx.fixture.example/search"
        const val REDIRECT_TARGET = "https://redirect.fixture.example/search"
        const val PRIVATE_URL = "http://127.0.0.1/resource"
        const val HTML_ACCEPT = "text/html, application/xhtml+xml"
        const val ENCODED_QUERY = "q=lookup%20%2B%20caf%C3%A9%20%20%20marker"
        const val DDG_URL = SEARCH_ENDPOINT + "lookup%20%2B%20caf%C3%A9%20%20%20marker"
        const val SEARX_URL = "$SEARX_ENDPOINT?$ENCODED_QUERY&format=json"
        const val BRAVE_URL = "$BRAVE_SEARCH_ENDPOINT?$ENCODED_QUERY"
        const val DDG = "DuckDuckGo HTML — https://html.duckduckgo.com/html/"
        const val SEARX = "SearXNG — $SEARX_ENDPOINT"
        const val BRAVE = "Brave Search — $BRAVE_SEARCH_ENDPOINT"
        val CONFIG = WebSearchConfig(
            searxEnabled = true, searxEndpoint = SEARX_ENDPOINT, braveEnabled = true, primary = WebSearchChoice.DUCKDUCKGO,
        )
        val TOOL_TASK = ToolTask(ToolContext("task", "chat", null), TaskRequest(Origin.User, "chat", "Find the atlas marker."))
        val QUERY_ARGS = buildJsonObject { put("query", QUERY) }

        fun urlArgs(url: String) = buildJsonObject { put("url", url) }
        fun makeTools(transport: PublicWebTransport, settings: () -> WebSearchSettingsSnapshot, key: suspend () -> String?) =
            WebTools(transport, configuredWebSearchRoutes(settings, transport, key))

        fun json(body: String) = WebResponse(200, contentType = "application/json; charset=utf-8", body = body.toByteArray())
        fun html(body: String) = WebResponse(200, contentType = "text/html", body = body.toByteArray())
        fun row(url: String, field: String, title: String = "Atlas", snippet: String = "Fixture snippet") =
            buildJsonObject { put("url", url); put("title", title); put(field, snippet) }.toString()

        fun searchOnlyModel(expectingEmpty: Boolean = false) = LlmPort { request -> flow {
            val result = request.messages.singleOrNull { it.role == Role.TOOL }
            if (result == null) {
                emit(webCall("web_search", "query", QUERY))
            } else {
                check(expectingEmpty && result.content.endsWith("\n[]"))
                val search = request.messages.flatMap { it.toolCalls }.single { it.name == "web_search" }
                assertEquals(search.id, result.toolCallId)
                emit(LlmChunk.TextDelta("No results."))
            }
            emit(LlmChunk.Done)
        } }
    }
}
