package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderSwitch
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.TaskEvent
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LlmRouterTest {
    @Test
    fun routerAnnouncesTheActiveProviderAndModelThenPassesThrough() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        admin(store).save(draft(url = "https://example.test/v1", model = "chosen/model"))
        val router = LlmRouter(adaptersFor(engine), store, store)

        val chunks = router.stream(request).toList()

        assertEquals(
            listOf(LlmChunk.Routed("p1", "chosen/model"), LlmChunk.TextDelta("ok"), LlmChunk.Done),
            chunks,
        )
        assertTrue(engine.requestHistory.single().body.toByteArray().decodeToString().contains("\"model\":\"chosen/model\""))
    }

    @Test
    fun routerWithoutAnActiveProviderFailsWithoutCallingTheNetwork() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond("never") }
        val chunks = LlmRouter(adaptersFor(engine), store, store).stream(request).toList()

        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.RouteExhausted)), chunks)
        assertTrue(engine.requestHistory.isEmpty())
    }

    @Test
    fun switchingTheActiveModelChangesTheVeryNextStream() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val admin = admin(store)
        admin.save(draft(url = "https://one.test/v1", model = "m1")) // first provider: active
        admin.save(draft(url = "https://two.test/v1", model = "m2", key = "sk-two"))
        val router = LlmRouter(adaptersFor(engine), store, store)

        router.stream(request).toList()
        admin.select("p2", "m2")
        router.stream(request).toList()

        val urls = engine.requestHistory.map { it.url.toString() }
        assertEquals(listOf("https://one.test/v1/chat/completions", "https://two.test/v1/chat/completions"), urls)
        assertEquals("Bearer sk-two", engine.requestHistory[1].headers[HttpHeaders.Authorization])
    }

    @Test
    fun anAnswerAlreadyStreamingFinishesOnTheProviderItStartedWith() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val admin = admin(store)
        admin.save(draft(url = "https://one.test/v1", model = "m1"))
        admin.save(draft(url = "https://two.test/v1", model = "m2", key = "sk-two"))
        val router = LlmRouter(adaptersFor(engine), store, store)

        val seen = mutableListOf<LlmChunk>()
        router.stream(request).collect {
            seen += it
            if (it is LlmChunk.Routed) admin.select("p2", "m2") // the user switches while this answer streams
        }

        assertEquals(listOf(LlmChunk.Routed("p1", "m1"), LlmChunk.TextDelta("ok"), LlmChunk.Done), seen)
        assertEquals(listOf("https://one.test/v1/chat/completions"), engine.requestHistory.map { it.url.toString() })
        assertEquals(ActiveModel("p2", "m2"), store.active())
    }

    @Test
    fun theRouterUsesTheAdapterOfTheActiveProvidersKind() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { request ->
            respond(if (request.url.host == "api.anthropic.com") anthropicStream else okStream)
        }
        val admin = admin(store)
        admin.save(draft(url = "https://one.test/v1", model = "m1")) // OpenAI-compatible, first: active
        admin.save(draft(url = "https://api.anthropic.com/v1", model = "claude-x", key = "sk-ant", kind = ProviderKind.ANTHROPIC))
        val router = LlmRouter(adaptersFor(engine), store, store)

        val first = router.stream(request).toList()
        admin.select("p2", "claude-x")
        val second = router.stream(request).toList()

        assertEquals(listOf(LlmChunk.Routed("p1", "m1"), LlmChunk.TextDelta("ok"), LlmChunk.Done), first)
        assertEquals(
            listOf(LlmChunk.Routed("p2", "claude-x"), LlmChunk.TextDelta("hey"), LlmChunk.Usage(3, 0), LlmChunk.Done),
            second,
        )
        val sent = engine.requestHistory
        assertEquals("https://one.test/v1/chat/completions", sent[0].url.toString())
        assertEquals("Bearer $SECRET", sent[0].headers[HttpHeaders.Authorization])
        assertEquals("https://api.anthropic.com/v1/messages", sent[1].url.toString())
        assertEquals("sk-ant", sent[1].headers["x-api-key"])
        assertEquals(null, sent[1].headers[HttpHeaders.Authorization])
    }

    @Test
    fun backupsUseSavedOrderModelsAndKeysAndThePrimaryIsRetriedAfterCooldown() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            when (sent.url.host) {
                "primary.test" -> if (testScheduler.currentTime == 7_000L) respond(okStream) else respond(
                    "private error", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "7"),
                )
                "second.test" -> respond("private error", HttpStatusCode.PaymentRequired)
                "first.test" -> respond(anthropicStream)
                else -> error("A disabled backup received the request")
            }
        }) { testScheduler.currentTime }
        fixture.configure()

        val first = fixture.router.stream(request).toList()
        assertEquals(
            listOf(
                LlmChunk.Routed("p1", "primary-model"),
                LlmChunk.Routed("p3", "second-model", switch(ProviderSwitchReason.RATE_LIMITED, "Second")),
                LlmChunk.Routed("p2", "backup-selected", switch(ProviderSwitchReason.RATE_LIMITED)),
            ),
            first.filterIsInstance<LlmChunk.Routed>(),
        )
        assertEquals(LlmChunk.Done, first.last())
        assertEquals(ProviderBlock(ProviderSwitchReason.RATE_LIMITED, 7_000), fixture.router.state.value.blocks["p1"])
        assertEquals(ProviderBlock(ProviderSwitchReason.QUOTA_EXHAUSTED), fixture.router.state.value.blocks["p3"])
        assertEquals(LlmChunk.Routed("p2", "backup-selected", switch(ProviderSwitchReason.RATE_LIMITED)),
            fixture.router.stream(request.copy(maxAttempts = 1)).toList().first())
        testScheduler.advanceTimeBy(7_000)
        assertEquals(LlmChunk.Routed("p1", "primary-model"), fixture.router.stream(request).toList().first())
        assertEquals(ActiveModel("p1", "primary-model"), fixture.store.active())
        assertEquals(
            listOf("primary.test", "second.test", "first.test", "first.test", "primary.test"),
            fixture.engine.requestHistory.map { it.url.host },
        )
        assertEquals("Bearer second-secret", fixture.engine.requestHistory[1].headers[HttpHeaders.Authorization])
        assertEquals("first-secret", fixture.engine.requestHistory[2].headers["x-api-key"])
        assertEquals("backup-selected", fixture.engine.requestJson(2).getValue("model").jsonPrimitive.content)
        assertEquals(setOf("p3"), fixture.router.state.value.blocks.keys)
    }

    @Test
    fun rateLimitWithoutAValidRetryAfterUsesSixtySeconds() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond(
                "private error", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "-1"),
            ) else respond(okStream)
        }) { testScheduler.currentTime }
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))

        fixture.router.stream(request).toList()
        assertEquals(60_000L, fixture.router.state.value.blocks["p1"]?.retryAtElapsedMillis)
        testScheduler.advanceTimeBy(59_999)
        assertEquals("p3", assertIs<LlmChunk.Routed>(fixture.router.stream(request).toList().first()).providerId)
        testScheduler.advanceTimeBy(1)
        assertEquals("p1", assertIs<LlmChunk.Routed>(fixture.router.stream(request).toList().first()).providerId)
    }

    @Test
    fun retryAfterParsesSecondsAndHttpDatesWithoutOverflow() {
        val now = Instant.parse("2015-10-21T07:27:55Z").toEpochMilli()
        assertEquals(9_000L, retryAfterMillis(" 9 ", now))
        assertEquals(5_000L, retryAfterMillis("Wed, 21 Oct 2015 07:28:00 GMT", now))
        assertEquals(5_000L, retryAfterMillis("Wednesday, 21-Oct-15 07:28:00 GMT", now))
        assertEquals(5_000L, retryAfterMillis("Wed Oct 21 07:28:00 2015", now))
        assertEquals(0L, retryAfterMillis("Wed, 21 Oct 2015 07:27:00 GMT", now))
        assertEquals(Long.MAX_VALUE, retryAfterMillis("9223372036854775808", now))
        for (invalid in listOf(null, "", "-1", "+1", "Wed, 99 Oct 2015 07:28:00 GMT", "Wed, 21 Oct 2015 07:28 GMT")) {
            assertEquals(null, retryAfterMillis(invalid, now))
        }
    }

    @Test
    fun aRateLimitAfterTextOrToolDeltaIsPassedThroughWithoutReplaying() = runTest {
        val deltas = listOf(
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial"}}""" to
                LlmChunk.TextDelta("partial"),
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","name":"test","input":{}}}""" to
                LlmChunk.ToolCallDelta(0, nameFragment = "test"),
        )
        for ((payload, expectedDelta) in deltas) {
            val fixture = Fixture(MockEngine {
                respond(sse("data: $payload", """data: {"type":"error","error":{"type":"rate_limit_error"}}"""))
            })
            fixture.configure(primaryKind = ProviderKind.ANTHROPIC)

            assertEquals(
                listOf(LlmChunk.Routed("p1", "primary-model"), expectedDelta, LlmChunk.Failed(LlmError.RateLimited(null))),
                fixture.router.stream(request).toList(),
            )
            assertEquals(1, fixture.engine.requestHistory.size)
            assertTrue(fixture.router.state.value.blocks.isEmpty())
        }
    }

    @Test
    fun unrelatedFailureDoesNotRotateOrBlockTheProvider() = runTest {
        val fixture = Fixture(MockEngine { respond("private error", HttpStatusCode.BadGateway) })
        fixture.configure()
        assertEquals(
            listOf(LlmChunk.Routed("p1", "primary-model"), LlmChunk.Failed(LlmError.Server)),
            fixture.router.stream(request).toList(),
        )
        assertEquals(1, fixture.engine.requestHistory.size)
        assertTrue(fixture.router.state.value.blocks.isEmpty())
    }

    @Test
    fun missingSecretsAndBlockedProvidersDoNotSpendAttempts() = runTest {
        val fixture = Fixture(MockEngine { respond("private error", HttpStatusCode.Unauthorized) })
        fixture.configure()
        fixture.store.secrets.remove(fixture.store.configs.getValue("p1").apiKey.value)
        fixture.store.secrets.remove(fixture.store.configs.getValue("p3").apiKey.value)

        assertEquals(
            listOf(
                LlmChunk.Routed("p2", "backup-selected", switch(ProviderSwitchReason.AUTH_FAILED)),
                LlmChunk.Failed(LlmError.RouteExhausted),
            ),
            fixture.router.stream(request.copy(maxAttempts = 1)).toList(),
        )
        assertEquals(listOf(LlmChunk.Failed(LlmError.RouteExhausted)), fixture.router.stream(request).toList())
        assertEquals(listOf("first.test"), fixture.engine.requestHistory.map { it.url.host })
        assertEquals(
            setOf("p1", "p2", "p3"),
            fixture.router.state.value.blocks.filterValues { it.reason == ProviderSwitchReason.AUTH_FAILED }.keys,
        )
    }

    @Test
    fun disablingABackupDuringThePrimaryAttemptStillTriesTheNextBackup() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure()
        val second = BackupModel("p3", "second-model")
        fixture.admin.setBackups(listOf(BackupModel("p2", "backup-selected"), second))

        val chunks = mutableListOf<LlmChunk>()
        fixture.router.stream(request).collect { chunk ->
            chunks += chunk
            if (chunk is LlmChunk.Routed && chunk.providerId == "p1") {
                fixture.admin.setBackups(listOf(second))
            }
        }

        assertEquals(
            listOf(
                LlmChunk.Routed("p1", "primary-model"),
                LlmChunk.Routed("p3", "second-model", switch(ProviderSwitchReason.RATE_LIMITED, "Second")),
                LlmChunk.TextDelta("ok"), LlmChunk.Done,
            ),
            chunks,
        )
        assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun backupIsAlreadyOpenedWhenDownstreamSeesItsAttempt() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))

        fixture.router.stream(request).collect { chunk ->
            if (chunk is LlmChunk.Routed && chunk.providerId == "p3") {
                assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
                fixture.admin.setBackups(emptyList())
            }
        }
    }

    @Test
    fun okHttpDoesNotReplayAProviderPostOn503RetryAfterZero() = runTest {
        val posts = ConcurrentLinkedQueue<Triple<String?, String?, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                posts += Triple(
                    exchange.requestHeaders.getFirst(HttpHeaders.ContentType),
                    exchange.requestHeaders.getFirst(HttpHeaders.ContentLength),
                    exchange.requestBody.readBytes().decodeToString(),
                )
                exchange.responseHeaders.set(HttpHeaders.RetryAfter, "0")
                exchange.sendResponseHeaders(503, -1)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            HttpClient(OkHttp).use { client ->
                val store = MemoryStore()
                val adapters = ProviderAdapters(client)
                val router = LlmRouter(adapters, store, store)
                val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
                admin.save(draft(url = "http://127.0.0.1:${server.address.port}/v1"))

                assertEquals(
                    listOf(LlmChunk.Routed("p1", "m"), LlmChunk.Failed(LlmError.Server)),
                    router.stream(request.copy(maxAttempts = 1)).toList(),
                )
                val (type, length, json) = posts.single()
                assertEquals("application/json", type)
                assertEquals(json.encodeToByteArray().size.toString(), length)
                assertTrue(json.contains("\"model\":\"m\""))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun budgetExhaustionStopsAnOtherwiseEligibleAttempt() = runTest {
        val fixture = Fixture(MockEngine { respond("private error", HttpStatusCode.TooManyRequests) })
        fixture.configure()
        assertEquals(
            listOf(LlmChunk.Routed("p1", "primary-model"), LlmChunk.Failed(LlmError.BudgetExhausted)),
            fixture.router.stream(request.copy(maxAttempts = 1)).toList(),
        )
        assertEquals(listOf("primary.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun mockHttpFailoverRecordsASwitchBeforeEachCompletedRunnerReply() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("error contains $SECRET", HttpStatusCode.TooManyRequests)
            else respond(anthropicStream)
        }) { testScheduler.currentTime }
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p2", "backup-selected")))
        val tasks = ToolRunnerFixture(backgroundScope, fixture.router)
        repeat(2) {
            val log = tasks.run("message $it")
            val event = assertIs<TaskEvent.ProviderSwitched>(log[log.size - 3])
            assertEquals("Primary", event.primaryName)
            assertEquals("First", event.backupName)
            assertEquals(ProviderSwitchReason.RATE_LIMITED, event.reason)
            assertEquals("hey", assertIs<TaskEvent.AssistantMessage>(log[log.size - 2]).text)
            assertIs<TaskEvent.TaskFinished>(log.last())
        }
        assertEquals(listOf("primary.test", "first.test", "first.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun legacyEndpointAuthoritiesAreRedactedInPersistedSwitchActivity() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure()
        val primaryAuthority = "account:old-secret@primary.test:8443"
        val backupAuthority = "second.test:8080"
        fixture.store.save(fixture.store.configs.getValue("p1").copy(
            name = primaryAuthority,
            baseUrl = "https://$primaryAuthority/v1",
        ))
        fixture.store.save(fixture.store.configs.getValue("p3").copy(
            name = backupAuthority,
            baseUrl = "https://$backupAuthority/v1",
        ))
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))

        val log = ToolRunnerFixture(backgroundScope, fixture.router).run("hello")
        val switched = log.filterIsInstance<TaskEvent.ProviderSwitched>().single()
        assertEquals(providerReference("p1"), switched.primaryName)
        assertEquals(providerReference("p3"), switched.backupName)
        assertFalse(switched.primaryName == switched.backupName)
        assertFalse(switched.toString().contains("old-secret"))
        assertFalse(switched.toString().contains("primary.test"))
        assertFalse(switched.toString().contains("second.test"))
    }

    private class Fixture(val engine: MockEngine, elapsedMillis: () -> Long = { 0L }) {
        val store = MemoryStore()
        private val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store, elapsedMillis)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())

        suspend fun configure(primaryKind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE) {
            admin.save(draft(url = "https://primary.test/v1", name = "Primary", model = "primary-model", kind = primaryKind))
            admin.save(draft(url = "https://first.test/v1", name = "First", key = "first-secret",
                model = "first-model", kind = ProviderKind.ANTHROPIC))
            admin.save(draft(url = "https://first.test/v1", name = "First", key = "", id = "p2",
                model = "backup-selected", kind = ProviderKind.ANTHROPIC))
            admin.save(draft(url = "https://second.test/v1", name = "Second", key = "second-secret", model = "second-model"))
            admin.save(draft(url = "https://disabled.test/v1", name = "Disabled", key = "disabled-secret"))
            admin.setBackups(listOf(BackupModel("p3", "second-model"), BackupModel("p2", "backup-selected")))
        }
    }

    private fun switch(reason: ProviderSwitchReason, backupName: String = "First") = ProviderSwitch("Primary", backupName, reason)
}
