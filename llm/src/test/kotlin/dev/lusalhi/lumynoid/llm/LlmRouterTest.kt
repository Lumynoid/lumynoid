package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextBudget
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderSwitch
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.InstalledSkill
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFile
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolChoice
import dev.lusalhi.lumynoid.core.ToolDefinition
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.headers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
            listOf(LlmChunk.Routed("p1", "chosen/model"), LlmChunk.TextDelta("ok"), LlmChunk.Done()),
            chunks,
        )
        assertTrue(engine.requestHistory.single().body.toByteArray().decodeToString().contains("\"model\":\"chosen/model\""))
    }

    @Test
    fun routerWithoutAnActiveProviderFailsWithoutCallingTheNetwork() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond("never") }
        val chunks = LlmRouter(adaptersFor(engine), store, store).stream(request).toList()

        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.RouteExhausted())), chunks)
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
    fun aConversationPickUsesThatModelInsteadOfTheActiveOne() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val admin = admin(store)
        admin.save(draft(url = "https://one.test/v1", model = "m1"))
        admin.save(draft(url = "https://two.test/v1", model = "m2", key = "sk-two"))
        val router = LlmRouter(adaptersFor(engine), store, store)
        val context = ContextAssembler.capture(
            listOf(TaskEvent.UserMessage("u", "t", 0L, Origin.User, "x")), "t",
        )

        val picked = router.stream(context.copy(target = ModelRef("p2", "m2"))).toList()
        assertEquals(ModelRef("p2", "m2"), router.limits(ModelRef("p2", "m2")).model)
        assertEquals(listOf(LlmChunk.Routed("p2", "m2"), LlmChunk.TextDelta("ok"), LlmChunk.Done()), picked)
        assertEquals("https://two.test/v1/chat/completions", engine.requestHistory.single().url.toString())

        // A pick that is no longer saved falls back to the active model.
        val fallback = router.stream(context.copy(target = ModelRef("p2", "gone"))).toList()
        assertEquals(listOf(LlmChunk.Routed("p1", "m1"), LlmChunk.TextDelta("ok"), LlmChunk.Done()), fallback)
        assertEquals(ModelRef("p1", "m1"), router.limits(ModelRef("p2", "gone")).model)
    }

    @Test
    fun aRefusedModelLeavesTheOtherModelsOfItsProviderAndSaysWhyWithoutABackup() = runTest {
        for ((status, reason) in listOf(
            HttpStatusCode.TooManyRequests to ProviderSwitchReason.RATE_LIMITED,
            HttpStatusCode.PaymentRequired to ProviderSwitchReason.QUOTA_EXHAUSTED,
            HttpStatusCode.Forbidden to ProviderSwitchReason.AUTH_FAILED,
        )) {
            var refuses = true
            val asked = mutableListOf<String>()
            val engine = MockEngine { sent ->
                val model = wireJson.parseToJsonElement(sent.body.toByteArray().decodeToString()).jsonObject.getValue("model").jsonPrimitive.content
                asked += model
                if (refuses && model == "second") respond("private error", status) else respond(okStream)
            }
            val store = MemoryStore()
            admin(store).save(draft(url = "https://one.test/v1", model = "first"))
            store.saveModel(ModelProfile("p1", "second"))
            val router = LlmRouter(adaptersFor(engine), store, store) { testScheduler.currentTime }
            val context = ContextAssembler.capture(listOf(TaskEvent.UserMessage("u", "t", 0L, Origin.User, "x")), "t")
            suspend fun ask(model: String) = router.stream(context.copy(target = ModelRef("p1", model))).toList().last()

            assertEquals(LlmChunk.Done(), ask("first"))
            assertEquals(LlmChunk.Failed(LlmError.RouteExhausted(reason)), ask("second"))
            assertEquals(setOf(ModelRef("p1", "second")), router.state.value.blocks.keys)
            assertEquals(LlmChunk.Done(), ask("first"))

            // A rate limit holds until it ends. Credit or a key may be fine again at any time, so those are asked again.
            refuses = false
            if (reason == ProviderSwitchReason.RATE_LIMITED) {
                assertEquals(LlmChunk.Failed(LlmError.RouteExhausted(reason)), ask("second"))
                testScheduler.advanceTimeBy(60_000)
            }
            assertEquals(LlmChunk.Done(), ask("second"))
            assertTrue(router.state.value.blocks.isEmpty())
            assertEquals(listOf("first", "second", "first", "second"), asked)
        }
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

        assertEquals(listOf(LlmChunk.Routed("p1", "m1"), LlmChunk.TextDelta("ok"), LlmChunk.Done()), seen)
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

        assertEquals(listOf(LlmChunk.Routed("p1", "m1"), LlmChunk.TextDelta("ok"), LlmChunk.Done()), first)
        assertEquals(
            listOf(LlmChunk.Routed("p2", "claude-x"), LlmChunk.Usage(3, null), LlmChunk.TextDelta("hey"), LlmChunk.Done()),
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
    fun rateLimitHeadersAreProviderScopedAndNeverBecomeChatLogEntries() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "first.test") respond(anthropicStream, headers = headers {
                append("anthropic-ratelimit-requests-remaining", "0")
                append("anthropic-ratelimit-requests-limit", "20")
                append("anthropic-ratelimit-input-tokens-limit", "3000")
                append("anthropic-ratelimit-output-tokens-limit", "not_numeric_$SECRET")
            }) else respond(okStream, headers = headers {
                append("x-ratelimit-remaining-requests", "7")
                append("x-ratelimit-limit-requests", "40")
                append("x-ratelimit-remaining-tokens", "-1")
                append("x-ratelimit-limit-tokens", "sk-header-$SECRET")
            })
        })
        fixture.configure()

        val taskLog = ToolRunnerFixture(backgroundScope, fixture.router).run("hello")
        assertEquals("ok", taskLog.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertFalse(taskLog.toString().contains(SECRET))
        assertFalse(taskLog.toString().contains("rateLimit", ignoreCase = true))
        fixture.admin.select("p2", "backup-selected")
        assertEquals(LlmChunk.Done(), fixture.router.stream(request).toList().last())

        val quota = fixture.router.state.value.quota
        assertEquals(listOf(RateLimitQuota(RateLimitUnit.REQUESTS, 7, 40)), quota["p1"]?.rateLimits)
        assertEquals(
            listOf(RateLimitQuota(RateLimitUnit.REQUESTS, 0, 20), RateLimitQuota(RateLimitUnit.INPUT_TOKENS, null, 3000)),
            quota["p2"]?.rateLimits,
        )
        assertFalse(quota.toString().contains(SECRET))
    }

    @Test
    fun rotatingTheKeyClearsOldHeadersAndRejectsAnInflightSample() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var oldKeyRequests = 0
        val fixture = Fixture(MockEngine { sent ->
            val value = when (sent.headers[HttpHeaders.Authorization]) {
                "Bearer new-key" -> "4"
                else -> if (oldKeyRequests++ == 0) "2" else {
                    waiting.complete(Unit)
                    release.await()
                    "1"
                }
            }
            respond(okStream, headers = headersOf("x-ratelimit-remaining-requests", value))
        })
        fixture.configure()
        fixture.router.stream(request).toList()
        assertEquals(2L, fixture.router.state.value.quota["p1"]?.rateLimits?.single()?.remaining)

        val older = async { fixture.router.stream(request).toList() }
        waiting.await()
        fixture.admin.save(draft(id = "p1", url = "https://primary.test/v1", model = "primary-model", key = "new-key"))
        assertEquals(null, fixture.router.state.value.quota["p1"])
        fixture.router.stream(request).toList()
        release.complete(Unit)
        assertEquals(LlmChunk.Done(), older.await().last())
        assertEquals(4L, fixture.router.state.value.quota["p1"]?.rateLimits?.single()?.remaining)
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
        assertEquals(LlmChunk.Done(), first.last())
        assertEquals(ProviderBlock(ProviderSwitchReason.RATE_LIMITED, 7_000), fixture.router.state.value.providerBlocks["p1"])
        assertEquals(ProviderBlock(ProviderSwitchReason.QUOTA_EXHAUSTED), fixture.router.state.value.providerBlocks["p3"])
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
        assertEquals(setOf("p3"), fixture.router.state.value.providerBlocks.keys)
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
        assertEquals(60_000L, fixture.router.state.value.providerBlocks["p1"]?.retryAtElapsedMillis)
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
            assertTrue(fixture.router.state.value.providerBlocks.isEmpty())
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
        assertTrue(fixture.router.state.value.providerBlocks.isEmpty())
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
                LlmChunk.Failed(LlmError.RouteExhausted()),
            ),
            fixture.router.stream(request.copy(maxAttempts = 1)).toList(),
        )
        assertEquals(listOf(LlmChunk.Failed(LlmError.RouteExhausted())), fixture.router.stream(request).toList())
        assertEquals(listOf("first.test"), fixture.engine.requestHistory.map { it.url.host })
        assertEquals(
            setOf("p1", "p2", "p3"),
            fixture.router.state.value.providerBlocks.filterValues { it.reason == ProviderSwitchReason.AUTH_FAILED }.keys,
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
                LlmChunk.TextDelta("ok"), LlmChunk.Done(),
            ),
            chunks,
        )
        assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun anAttemptIsAnnouncedEvenWhenTheProviderNeverAnswersAndTheCollectorIsCancelled() = runTest {
        val fixture = Fixture(MockEngine { awaitCancellation() })
        fixture.configure()

        // `first` cancels the collection once the announcement is seen; the adapter has emitted nothing.
        val chunk = withTimeout(5_000) { fixture.router.stream(request).first() }

        assertEquals(LlmChunk.Routed("p1", "primary-model"), chunk)
    }

    @Test
    fun anAttemptIsAnnouncedBeforeItsRequestGoesOutAndThenCarriedOut() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))

        fixture.router.stream(request).collect { chunk ->
            if (chunk is LlmChunk.Routed && chunk.providerId == "p3") {
                // The runner learns of the attempt first, so a cancel while the provider is slow to answer is still recorded.
                assertEquals(listOf("primary.test"), fixture.engine.requestHistory.map { it.url.host })
                fixture.admin.setBackups(emptyList())
            }
        }
        // What was announced is carried out.
        assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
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

    @Test
    fun openRouterCatalogFiltersToolRequestsButNotTextRequests() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.encodedPath.endsWith("/models")) {
                respond("""{"data":[{"id":"text","supported_parameters":[],"context_length":8000}]}""")
            } else {
                respond(okStream)
            }
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
        val primary = draft(url = "https://openrouter.ai/api/v1", name = "OpenRouter", model = "text")
        admin.save(primary)
        admin.save(draft(url = "https://backup.test/v1", name = "Backup", model = "unknown"))
        admin.setBackups(listOf(BackupModel("p2", "unknown")))
        admin.listModels(primary.copy(id = "p1", apiKey = ""))

        val chunks = router.stream(toolRequest).toList()
        assertEquals(
            LlmChunk.Routed("p2", "unknown", ProviderSwitch("OpenRouter", "Backup", ProviderSwitchReason.TOOLS_UNSUPPORTED)),
            chunks.first(),
        )
        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(LlmChunk.Done(), router.stream(request).toList().last())
        assertEquals(listOf("openrouter.ai", "backup.test", "openrouter.ai"), engine.requestHistory.map { it.url.host })
        assertTrue("tools" in engine.requestJson(1))
        assertFalse("tools" in engine.requestJson(2))
        assertEquals(ModelProfile("p1", "text", false, 8000), store.model("p1", "text"))
    }

    @Test
    fun rejectionIsLearnedForTheModelAcrossRepliesAndRouterInstances() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond(toolRejectionBody, HttpStatusCode.NotFound) else respond(okStream)
        })
        fixture.configure()

        val first = fixture.router.stream(toolRequest).toList()
        val reloaded = LlmRouter(adaptersFor(fixture.engine), fixture.store, fixture.store)
        val second = reloaded.stream(toolRequest).toList()
        val routed = LlmChunk.Routed("p3", "second-model", switch(ProviderSwitchReason.TOOLS_UNSUPPORTED, "Second"))
        assertEquals(listOf(LlmChunk.Routed("p1", "primary-model"), routed), first.filterIsInstance<LlmChunk.Routed>())
        assertEquals(listOf(routed, LlmChunk.TextDelta("ok"), LlmChunk.Done()), second)
        assertEquals(listOf("primary.test", "second.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
        assertEquals(false, fixture.store.model("p1", "primary-model")?.supportsTools)
        assertTrue(reloaded.state.value.providerBlocks.isEmpty())
    }

    @Test
    fun allTextModelsReplyWithPersistedNoticeAndCleanTranscript() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsTools = false))
        fixture.store.updateModelMetadata(ModelProfile("p3", "second-model", supportsTools = false))

        val log = ToolRunnerFixture(backgroundScope, fixture.router).run("hello")
        val answer = assertIs<TaskEvent.AssistantMessage>(log[log.size - 2])
        assertEquals("ok", answer.text)
        assertTrue(answer.textOnlyFallback)
        assertIs<TaskEvent.TaskFinished>(log.last())
        assertFalse("tools" in fixture.engine.requestJson(0))

        val history = listOf(
            LlmMessage(Role.USER, "find a result"),
            LlmMessage(Role.ASSISTANT, "checking", toolCalls = listOf(ToolCall("call", "lookup", """{"n":2}"""))),
            LlmMessage(Role.TOOL, "fixture result", toolCallId = "call"),
        )
        val chunks = fixture.router.stream(toolRequest.copy(messages = history, maxAttempts = 1)).toList()
        assertEquals(LlmChunk.Routed("p1", "primary-model", textOnlyFallback = true), chunks.first())
        assertEquals(LlmChunk.Done(), chunks.last())
        val body = fixture.engine.requestJson(1)
        val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertFalse("tools" in body)
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(messages.none { "tool_calls" in it || "tool_call_id" in it })
        assertTrue(messages[1].getValue("content").jsonPrimitive.content.contains("lookup"))
        assertTrue(messages[2].getValue("content").jsonPrimitive.content.contains("fixture result"))
        assertEquals(listOf("primary.test", "primary.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun primaryAndBackupEachReceiveContextBoundedToTheirOwnLimitWithCorrelatedTools() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 8_000))
        val backupLimit = windowFor(480, toolRequest.tools)
        fixture.store.updateModelMetadata(ModelProfile("p3", "second-model", contextLimit = backupLimit))
        val events = lookupTurn("old", "old question", "a".repeat(1_180)) +
            lookupTurn("recent", "recent question", "recent result") +
            TaskEvent.UserMessage("now-u", "now", 4L, Origin.User, "current question")
        val skills = listOf(
            skill("alpha", "First skill."),
            skill("zeta", "Second skill."),
        )
        val withoutSkills = ContextAssembler.capture(events, "now", "project rules").copy(tools = toolRequest.tools)
        assertTrue(withoutSkills.fit(backupLimit)?.messages.orEmpty().any { it.content == "old question" })
        val context = ContextAssembler.capture(events, "now", "project rules", skills).copy(tools = toolRequest.tools)

        val chunks = fixture.router.stream(context).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
        val primary = fixture.engine.requestJson(0)
        val backup = fixture.engine.requestJson(1)
        // Each model gets a request fitted to its own limit (AD-30): the primary's window holds the old turn, the backup's does not.
        assertTrue("old question" in primary.getValue("messages").toString())
        assertFalse("old question" in backup.getValue("messages").toString())
        assertEquals(primary.getValue("tools"), backup.getValue("tools"))
        assertTrue(backup.toString().length <= ContextBudget.requestChars(backupLimit))
        val messages = backup.getValue("messages").jsonArray.map { it.jsonObject }
        // Since 6.13 one pinned skill index follows the project rules; SKILL.md bodies are read with skill_read (AD-21).
        assertEquals(List(3) { "system" }, messages.take(3).map { it.getValue("role").jsonPrimitive.content })
        val contents = messages.map { it.getValue("content").jsonPrimitive.content }
        assertTrue(contents[0].startsWith("You are Lumy"), contents[0])
        assertEquals("project rules", contents[1])
        assertTrue("- alpha (/skills/alpha): First skill.\n- zeta (/skills/zeta): Second skill." in contents[2], contents[2])
        assertTrue("Skill body" !in contents[2], contents[2])
        assertEquals(
            listOf("recent question", "checking", "recent result", "answer", "current question"),
            contents.drop(3),
        )
        val call = messages[4].getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals(call.getValue("id"), messages[5].getValue("tool_call_id"))
    }

    @Test
    fun irreducibleContextOnTheDefault400kWindowDoesNotStartAnAttempt() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        val context = ContextAssembler.capture(
            listOf(TaskEvent.UserMessage("now-u", "now", 1L, Origin.User, "x".repeat(1_568_000))),
            "now",
        )

        assertEquals(listOf(LlmChunk.Failed(LlmError.ContextLimitExceeded)), fixture.router.stream(context).toList())
        assertTrue(fixture.engine.requestHistory.isEmpty())
    }

    @Test
    fun pinnedSkillsThatExceedTheConfiguredWindowDoNotStartAnAttempt() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 240))
        fixture.store.updateModelMetadata(ModelProfile("p3", "second-model", contextLimit = 240))
        fixture.store.updateModelMetadata(ModelProfile("p2", "backup-selected", contextLimit = 240))
        val events = listOf(TaskEvent.UserMessage("now-u", "now", 1L, Origin.User, "current question"))
        val skills = listOf(skill("alpha", "a".repeat(360)), skill("zeta", "b".repeat(360)))
        val context = ContextAssembler.capture(events, "now", "project rules", skills)

        assertEquals(listOf(LlmChunk.Failed(LlmError.ContextLimitExceeded)), fixture.router.stream(context).toList())
        assertTrue(fixture.engine.requestHistory.isEmpty())
    }

    @Test
    fun textFallbackSizesTheConvertedTranscriptAndDoesNotBudgetUnusedDefinitions() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        // The base prompt takes its share of the window: a reply without tools names none, so its prompt is the shorter one.
        val limit = windowFor(204, emptyList())
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsTools = false, contextLimit = limit))
        val events = lookupTurn("old", "escaped output", "\"".repeat(260)) +
            TaskEvent.UserMessage("recent-u", "recent", 4L, Origin.User, "recent question") +
            TaskEvent.AssistantMessage("recent-a", "recent", 5L, "recent answer") +
            TaskEvent.UserMessage("now-u", "now", 6L, Origin.User, "current question")
        val context = ContextAssembler.capture(events, "now", "rules")
        assertTrue(
            context.copy(tools = toolRequest.tools).fit(windowFor(204, toolRequest.tools))?.messages.orEmpty()
                .any { it.role == Role.TOOL },
        )
        val tool = ToolDefinition("lookup", "search", JsonObject(mapOf("description" to JsonPrimitive("x".repeat(900)))))

        val chunks = fixture.router.stream(context.copy(tools = listOf(tool))).toList()

        assertEquals(LlmChunk.Routed("p1", "primary-model", textOnlyFallback = true), chunks.first())
        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(1, fixture.engine.requestHistory.size)
        val body = fixture.engine.requestJson(0)
        assertFalse("tools" in body)
        assertEquals(
            listOf("rules", "recent question", "recent answer", "current question"),
            body.getValue("messages").jsonArray.map { it.jsonObject.getValue("content").jsonPrimitive.content }.drop(1),
        )
    }

    /** The smallest window whose request budget (`W - O`) holds the base prompt of a request with [tools] and [room] tokens more. */
    private fun windowFor(room: Int, tools: List<ToolDefinition>): Int {
        val context = ContextAssembler.capture(listOf(TaskEvent.UserMessage("u", "t", 0L, Origin.User, "x")), "t")
        val chars = 32 + checkNotNull(context.copy(tools = tools).fit()).messages.first().content.length
        return ContextBudget.smallestWindowFor(room + (chars + 3) / 4)
    }

    private fun skill(id: String, description: String): InstalledSkill {
        val document = "---\nname: $id\ndescription: $description\nmetadata:\n  version: 1\n---\nSkill body for $id.\n"
        val artifact = SkillArtifact.fromFolder(SkillFolder.of(listOf(SkillFile.of("SKILL.md", document.encodeToByteArray()))))
        return InstalledSkill(artifact.id, artifact.description, artifact.version, artifact.manifest, null, null, null)
    }

    private fun lookupTurn(task: String, input: String, output: String): List<TaskEvent> {
        val call = ToolCall("$task-call", "lookup", "{}")
        return listOf(
            TaskEvent.UserMessage("$task-u", task, 0L, Origin.User, input),
            TaskEvent.ToolCallRequested(
                "$task-req", task, 1L, "checking", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup"))),
            ),
            TaskEvent.ToolResult("$task-result", task, 2L, call.id, ToolOutcome(output)),
            TaskEvent.AssistantMessage("$task-a", task, 3L, "answer"),
        )
    }

    @Test
    fun rejectionConsumesBudgetBeforeTextFallback() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if ("\"tools\"" in sent.body.toByteArray().decodeToString()) respond(toolRejectionBody, HttpStatusCode.NotFound)
            else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        val limited = fixture.router.stream(toolRequest.copy(maxAttempts = 1)).toList()
        assertEquals(LlmChunk.Failed(LlmError.BudgetExhausted), limited.last())
        assertEquals(1, fixture.engine.requestHistory.size)

        val fallback = fixture.router.stream(toolRequest.copy(maxAttempts = 1)).toList()
        assertEquals(listOf(LlmChunk.Routed("p1", "primary-model", textOnlyFallback = true),
            LlmChunk.TextDelta("ok"), LlmChunk.Done()), fallback)
        assertFalse("tools" in fixture.engine.requestJson(1))
    }

    @Test
    fun toolRejectionAfterADeltaIsNotReplayed() = runTest {
        val textChoice = """{"delta":{"content":"partial"}}"""
        val toolChoice = """{"delta":{"tool_calls":[{"index":0,"function":{"name":"lookup","arguments":"{}"}}]}}"""
        val error = toolRejectionBody.removePrefix("{").removeSuffix("}")
        val partialStreams = listOf(
            sse("""data: {"choices":[$textChoice]}""", "data: $toolRejectionBody") to LlmChunk.TextDelta("partial"),
            sse("""data: {"choices":[$textChoice],$error}""") to LlmChunk.TextDelta("partial"),
            sse("""data: {"choices":[$toolChoice],$error}""") to LlmChunk.ToolCallDelta(0, "lookup", "{}"),
        )
        for ((stream, delta) in partialStreams) {
            val fixture = Fixture(MockEngine { respond(stream) })
            fixture.configure()
            assertEquals(
                listOf(LlmChunk.Routed("p1", "primary-model"), delta, LlmChunk.Failed(LlmError.ToolsUnsupported)),
                fixture.router.stream(toolRequest).toList(),
            )
            assertEquals(1, fixture.engine.requestHistory.size)
            assertEquals(false, fixture.store.model("p1", "primary-model")?.supportsTools)
        }
    }

    @Test
    fun changedProviderDoesNotInheritAnInflightToolRejection() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.headers[HttpHeaders.Authorization] == "Bearer $SECRET") {
                respond(toolRejectionBody, HttpStatusCode.NotFound)
            } else {
                respond(okStream)
            }
        })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))

        fixture.router.stream(toolRequest).collect { chunk ->
            if (chunk is LlmChunk.Routed && chunk.providerId == "p1") {
                fixture.admin.save(draft(
                    url = "https://primary.test/v1", name = "Primary", model = "primary-model",
                    id = "p1", key = "replacement-key",
                ))
            }
        }

        val next = fixture.router.stream(toolRequest).toList()
        assertEquals(LlmChunk.Routed("p1", "primary-model"), next.first())
        assertEquals(LlmChunk.Done(), next.last())
        assertTrue("tools" in fixture.engine.requestJson(2))
        assertEquals(null, fixture.store.model("p1", "primary-model")?.supportsTools)
    }

    @Test
    fun renamingAProviderDoesNotDiscardAnInflightToolRejection() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond(toolRejectionBody, HttpStatusCode.NotFound) else respond(okStream)
        })
        fixture.configure()

        fixture.router.stream(toolRequest).collect { chunk ->
            if (chunk is LlmChunk.Routed && chunk.providerId == "p1") {
                fixture.admin.save(draft(
                    url = "https://primary.test/v1", name = "Renamed", model = "primary-model", id = "p1", key = "",
                ))
            }
        }

        val next = fixture.router.stream(toolRequest).toList()
        assertEquals(LlmChunk.Routed(
            "p3", "second-model", ProviderSwitch("Renamed", "Second", ProviderSwitchReason.TOOLS_UNSUPPORTED),
        ), next.first())
        assertEquals(LlmChunk.Done(), next.last())
        assertEquals(listOf("primary.test", "second.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
    }

    @Test
    fun truncatedTextFallbackDoesNotRecordAnAssistantReply() = runTest {
        val fixture = Fixture(MockEngine {
            respond(sse(
                """data: {"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}""",
                "data: [DONE]",
            ))
        })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsTools = false))

        val log = ToolRunnerFixture(backgroundScope, fixture.router).run("hello")
        assertIs<TaskEvent.TaskFailed>(log.last())
        assertTrue(log.none { it is TaskEvent.AssistantMessage })
        assertFalse("tools" in fixture.engine.requestJson(0))
    }

    @Test
    fun rateLimitedUnknownModelDoesNotJustifyTextFallback() = runTest {
        val fixture = Fixture(MockEngine { respond("", HttpStatusCode.TooManyRequests) })
        fixture.configure()
        fixture.admin.setBackups(listOf(BackupModel("p3", "second-model")))
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsTools = false))

        assertEquals(LlmChunk.Failed(LlmError.RouteExhausted()), fixture.router.stream(toolRequest).toList().last())
        assertEquals(listOf("second.test"), fixture.engine.requestHistory.map { it.url.host })
        assertEquals(null, fixture.store.model("p3", "second-model")?.supportsTools)
    }

    private val refusedChoiceBody = """{"error":{"message":"Unknown parameter: tool_choice"}}"""

    private val toolHistory = listOf(
        LlmMessage(Role.USER, "hi"),
        LlmMessage(Role.ASSISTANT, "checking", toolCalls = listOf(ToolCall("c1", "lookup", "{}"))),
        LlmMessage(Role.TOOL, "found", toolCallId = "c1"),
    )

    @Test
    fun aRefusedToolChoiceSendsTheSameModelTheTranscriptFormAsOneMoreAttemptAndNeverBlocksTools() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if ("tool_choice" in sent.body.toByteArray().decodeToString()) respond(refusedChoiceBody, HttpStatusCode.BadRequest)
            else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        val asked = toolRequest.copy(messages = toolHistory, toolChoice = ToolChoice.NONE, maxAttempts = 4)

        val chunks = fixture.router.stream(asked).toList()

        assertEquals(
            listOf(
                LlmChunk.Routed("p1", "primary-model"),
                LlmChunk.Routed("p1", "primary-model"),
                LlmChunk.TextDelta("ok"),
                LlmChunk.Done(),
            ),
            chunks,
        )
        assertEquals(2, fixture.engine.requestHistory.size)
        val first = fixture.engine.requestJson(0)
        assertEquals(JsonPrimitive("none"), first["tool_choice"])
        assertTrue("tools" in first)
        val second = fixture.engine.requestJson(1)
        assertFalse("tool_choice" in second)
        assertFalse("tools" in second)
        // The tool history is plain text now, so no message of the second request carries a call.
        assertTrue(second.getValue("messages").jsonArray.none { it.jsonObject.containsKey("tool_calls") || it.jsonObject["role"]?.jsonPrimitive?.content == "tool" })
        // Nothing was learned against the model.
        assertEquals(null, fixture.store.model("p1", "primary-model")?.supportsTools)
    }

    @Test
    fun aRefusedToolChoiceFitsTheTranscriptFormToTheWindowAgain() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if ("tool_choice" in sent.body.toByteArray().decodeToString()) respond(refusedChoiceBody, HttpStatusCode.BadRequest)
            else respond(okStream)
        })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        // Quotes double in size once the result is quoted inside the transcript, so the old turn fits only the first form.
        val output = "\"".repeat(1_000)
        val events = lookupTurn("old", "old question", output) +
            TaskEvent.UserMessage("now-u", "now", 4L, Origin.User, "current question")
        val context = ContextAssembler.capture(events, "now", "rules").copy(tools = toolRequest.tools, toolChoice = ToolChoice.NONE)
        val limit = (200..20_000).first { size ->
            context.fit(size)?.messages.orEmpty().any { it.role == Role.TOOL }
        }
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = limit))

        val chunks = fixture.router.stream(context.copy(maxAttempts = 4)).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(2, fixture.engine.requestHistory.size)
        suspend fun contents(index: Int) = fixture.engine.requestJson(index).getValue("messages").jsonArray
            .map { it.jsonObject.getValue("content").jsonPrimitive.content }
        assertTrue(output in contents(0))
        assertEquals(listOf("rules", "current question"), contents(1).drop(1))
        assertTrue(fixture.engine.requestJson(1).toString().length <= limit * 16 / 5)
    }

    @Test
    fun theTranscriptFormAfterARefusedToolChoiceCountsAsAnAttempt() = runTest {
        val fixture = Fixture(MockEngine { respond(refusedChoiceBody, HttpStatusCode.BadRequest) })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        val asked = toolRequest.copy(messages = toolHistory, toolChoice = ToolChoice.NONE, maxAttempts = 1)

        val chunks = fixture.router.stream(asked).toList()

        assertEquals(LlmChunk.Failed(LlmError.BudgetExhausted), chunks.last())
        assertEquals(1, fixture.engine.requestHistory.size)
        assertEquals(null, fixture.store.model("p1", "primary-model")?.supportsTools)
    }

    @Test
    fun aCandidateThatRefusesToolChoiceInTheTranscriptFormTooFailsLikeAnyOtherError() = runTest {
        val fixture = Fixture(MockEngine { respond(refusedChoiceBody, HttpStatusCode.BadRequest) })
        fixture.configure()
        fixture.admin.setBackups(emptyList())
        val asked = toolRequest.copy(messages = toolHistory, toolChoice = ToolChoice.NONE, maxAttempts = 4)

        val chunks = fixture.router.stream(asked).toList()

        assertIs<LlmChunk.Failed>(chunks.last())
        assertEquals(2, fixture.engine.requestHistory.size)
        assertEquals(null, fixture.store.model("p1", "primary-model")?.supportsTools)
    }

    private val toolRequest = request.copy(tools = listOf(ToolDefinition("lookup", "Look up a value", JsonObject(emptyMap()))))
    private val toolRejectionBody = """{"error":{"message":"No endpoints found that support tool use."}}"""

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
