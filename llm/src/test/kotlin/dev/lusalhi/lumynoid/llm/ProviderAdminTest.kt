package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ConnectionTestResult
import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.ContextLimitSource
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProviderAdminTest {
    private val openRouter = "https://openrouter.ai/api/v1"

    @Test
    fun quotaFetchUsesOnlyTheRealOpenRouterEndpointAndNeverPublishesTheKeyLabel() = runTest {
        val store = MemoryStore()
        val engine = MockEngine {
            respond("""{"data":{"limit":10,"limit_remaining":0.0125,"label":"masked-$SECRET"}}""")
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
        for (url in listOf("$openRouter/", "https://openrouter.ai.example/api/v1", "http://openrouter.ai/api/v1",
            "$openRouter?proxy=true", "https://openrouter.ai:8443/api/v1", "https://example.test/api/v1")) {
            admin.save(draft(url = url).copy(presetId = "openrouter"))
        }
        admin.save(draft(url = openRouter, kind = ProviderKind.ANTHROPIC))
        for (provider in admin.overview().providers) admin.fetchQuota(provider.id)

        val sent = engine.requestHistory.single()
        assertEquals(HttpMethod.Get, sent.method)
        assertEquals("$openRouter/key", sent.url.toString())
        assertEquals("Bearer $SECRET", sent.headers[HttpHeaders.Authorization])
        val snapshot = router.state.value
        assertEquals(mapOf("p1" to ProviderQuota(credits = OpenRouterCredits(0.0125, 10.0))), snapshot.quota)
        assertFalse(snapshot.toString().contains(SECRET))
        assertFalse(admin.overview().toString().contains(SECRET))
    }

    @Test
    fun quotaProbeDoesNotFollowRedirectsOrAcceptTheirBody() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.host == "openrouter.ai") respond(
                "", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.test/api/v1/key"),
            ) else respond("""{"data":{"limit":5,"limit_remaining":4}}""")
        }
        val settings = admin(store, engine)
        settings.save(draft(url = openRouter))
        settings.fetchQuota("p1")
        assertEquals(listOf("$openRouter/key"), engine.requestHistory.map { it.url.toString() })
    }

    @Test
    fun probeFailuresShowOnTheirOwnProviderWithoutChangingChatEligibility() = runTest {
        var now = 2_000L
        val store = MemoryStore()
        val adapters = adaptersFor(MockEngine { sent ->
            if (sent.method == HttpMethod.Post) respond(okStream) else when (sent.headers[HttpHeaders.Authorization]) {
                "Bearer limited" -> respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "7"))
                "Bearer exhausted" -> respond("", HttpStatusCode.PaymentRequired)
                "Bearer rejected" -> respond("""{"error":"$SECRET"}""", HttpStatusCode.Unauthorized)
                else -> error("Unexpected fixture key")
            }
        })
        val router = LlmRouter(adapters, store, store, elapsedMillis = { now })
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
        for (key in listOf("limited", "exhausted", "rejected")) {
            admin.save(draft(url = openRouter, key = key))
        }
        for (provider in admin.overview().providers) admin.fetchQuota(provider.id)

        val snapshot = router.state.value
        assertEquals(ProviderBlock(ProviderSwitchReason.RATE_LIMITED, 9_000L), snapshot.activeBlock("p1", "m", now))
        assertEquals(ProviderSwitchReason.QUOTA_EXHAUSTED, snapshot.activeBlock("p2", "m", now)?.reason)
        assertEquals(ProviderSwitchReason.AUTH_FAILED, snapshot.activeBlock("p3", "m", now)?.reason)
        assertFalse(snapshot.toString().contains(SECRET))
        assertEquals(LlmChunk.Done(), router.stream(request).toList().last())
        now = 9_000L
        assertNull(router.state.value.activeBlock("p1", "m", now))
        assertEquals(ProviderSwitchReason.QUOTA_EXHAUSTED, router.state.value.activeBlock("p2", "m", now)?.reason)
    }

    @Test
    fun quotaRefreshKeepsOnlyReportedNumbersAndClearsItsOwnErrorAfterRecovery() = runTest {
        val store = MemoryStore()
        val responses = listOf(
            """{"data":{"limit":10,"limit_remaining":2}}""" to HttpStatusCode.OK,
            "unavailable" to HttpStatusCode.ServiceUnavailable,
            "rejected" to HttpStatusCode.Forbidden,
            """{"data":{"limit":"not-a-number","limit_remaining":0}}""" to HttpStatusCode.OK,
            """{"data":{"limit":null,"limit_remaining":null}}""" to HttpStatusCode.OK,
        ).iterator()
        val adapters = adaptersFor(MockEngine { val (body, status) = responses.next(); respond(body, status) })
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
        admin.save(draft(url = openRouter))

        admin.fetchQuota("p1")
        admin.fetchQuota("p1")
        assertEquals(OpenRouterCredits(2.0, 10.0), router.state.value.quota["p1"]?.credits)
        admin.fetchQuota("p1")
        assertEquals(ProviderSwitchReason.AUTH_FAILED, router.state.value.activeBlock("p1", "m", 0)?.reason)
        admin.fetchQuota("p1")
        assertEquals(ProviderQuota(credits = OpenRouterCredits(0.0, null)), router.state.value.quota["p1"])
        assertNull(router.state.value.activeBlock("p1", "m", 0))
        admin.fetchQuota("p1")
        assertNull(router.state.value.quota["p1"])
    }

    @Test
    fun oldQuotaResponseCannotSurviveAKeyOrEndpointChange() = runTest {
        val original = draft(url = openRouter)
        for (change in listOf(original.copy(apiKey = "new-key"), original.copy(baseUrl = "https://other.test/v1"))) {
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val store = MemoryStore()
            val adapters = adaptersFor(MockEngine {
                if (!waiting.isCompleted) {
                    waiting.complete(Unit)
                    release.await()
                    respond("old credential", HttpStatusCode.Unauthorized)
                } else {
                    respond("""{"data":{"limit":10,"limit_remaining":8}}""")
                }
            })
            val router = LlmRouter(adapters, store, store)
            val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
            admin.save(original)
            val inFlight = async { admin.fetchQuota("p1") }
            waiting.await()
            admin.save(change.copy(id = "p1"))
            release.complete(Unit)
            inFlight.await()
            assertNull(router.state.value.quota["p1"])
            admin.fetchQuota("p1")
            val expected = if (change.baseUrl == openRouter) OpenRouterCredits(8.0, 10.0) else null
            assertEquals(expected, router.state.value.quota["p1"]?.credits)
        }
    }

    @Test
    fun lateQuotaResultDoesNotOverwriteANewerCheckOnTheSameConnection() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val adapters = adaptersFor(MockEngine {
            if (waiting.complete(Unit)) {
                release.await()
                respond("""{"data":{"limit":10,"limit_remaining":9}}""")
            } else {
                respond("""{"data":{"limit":10,"limit_remaining":3}}""")
            }
        })
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())
        admin.save(draft(url = openRouter))

        val older = async { admin.fetchQuota("p1") }
        waiting.await()
        admin.fetchQuota("p1")
        release.complete(Unit)
        older.await()
        assertEquals(OpenRouterCredits(3.0, 10.0), router.state.value.quota["p1"]?.credits)
    }

    @Test
    fun theFirstSavedProviderBecomesActiveAndLaterOnesDoNotTakeOver() = runTest {
        val store = MemoryStore()
        val admin = admin(store)

        admin.save(draft(url = "https://one.test/v1", model = "m1"))
        admin.save(draft(url = "https://two.test/v1", model = "m2"))
        assertEquals(ActiveModel("p1", "m1"), store.active())

        admin.save(draft(url = "https://two.test/v1", model = "m2", id = "p2", key = "", makeActive = true))
        assertEquals(ActiveModel("p2", "m2"), store.active())

        // Editing the active provider's model moves the active model with it.
        admin.save(draft(url = "https://two.test/v1", model = "m3", id = "p2", key = ""))
        assertEquals(ActiveModel("p2", "m3"), store.active())
        assertEquals(listOf("m2", "m3"), admin.overview().providers.single { it.id == "p2" }.models)
    }

    @Test
    fun backupSettingsKeepOrderAndSavedModelsWithoutChangingTheActiveSelection() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.save(draft(model = "active"))
        settings.save(draft(model = "m1"))
        settings.save(draft(model = "m2", id = "p2", key = ""))
        settings.save(draft(model = "m3"))
        assertTrue(settings.overview().backups.isEmpty())

        val ordered = listOf(BackupModel("p3", "m3"), BackupModel("p2", "m1"))
        settings.setBackups(ordered)
        assertEquals(ordered, settings.overview().backups)
        assertEquals(0, store.provider("p3")?.backupRank)
        assertEquals("m1", store.provider("p2")?.backupModelId)
        assertFailsWith<IllegalArgumentException> { settings.setBackups(listOf(BackupModel("p2", "m3"))) }
        assertFailsWith<IllegalArgumentException> { settings.setBackups(ordered + ordered.first()) }
        assertEquals(ordered, settings.overview().backups)

        settings.save(draft(model = "m4", id = "p2", key = ""))
        assertEquals(ordered, settings.overview().backups)
        val reordered = listOf(BackupModel("p2", "m2"), BackupModel("p3", "m3"))
        settings.setBackups(reordered)
        assertEquals(reordered, settings.overview().backups)
        settings.setBackups(reordered.take(1))
        assertEquals(reordered.take(1), settings.overview().backups)
        assertEquals(null, store.provider("p3")?.backupRank)
        assertEquals(null, store.provider("p3")?.backupModelId)
        assertEquals(ActiveModel("p1", "active"), settings.overview().active)
    }

    @Test
    fun onlyTheProviderWhoseSettingsChangedIsUnblocked() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            when {
                sent.headers[HttpHeaders.Authorization] == "Bearer rotated" -> respond(okStream)
                sent.url.host == "one.test" -> respond("", HttpStatusCode.Unauthorized)
                else -> respond("", HttpStatusCode.PaymentRequired)
            }
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        val one = draft(url = "https://one.test/v1")
        val two = draft(url = "https://two.test/v1")
        settings.save(one)
        settings.save(two)
        settings.setBackups(listOf(BackupModel("p2", "m")))
        router.stream(request).toList()
        assertEquals(ProviderSwitchReason.AUTH_FAILED, router.state.value.providerBlocks["p1"]?.reason)
        assertEquals(ProviderSwitchReason.QUOTA_EXHAUSTED, router.state.value.providerBlocks["p2"]?.reason)
        settings.save(one.copy(id = "p1", apiKey = ""))
        assertEquals(setOf("p1", "p2"), router.state.value.providerBlocks.keys)
        settings.save(one.copy(id = "p1", apiKey = "rotated"))
        assertEquals(setOf("p2"), router.state.value.providerBlocks.keys)
        router.stream(request).toList()
        assertEquals("Bearer rotated", engine.requestHistory.last().headers[HttpHeaders.Authorization])
        settings.setBackups(emptyList())
        assertTrue(router.state.value.providerBlocks.isEmpty())
    }

    @Test
    fun promotingABlockedBackupRetriesItsNewPrimaryModelButReselectingItDoesNotResetARejection() = runTest {
        for (promoteBySaving in listOf(false, true)) {
            val store = MemoryStore()
            val engine = MockEngine { respond("", HttpStatusCode.Unauthorized) }
            val adapters = adaptersFor(engine)
            val router = LlmRouter(adapters, store, store)
            val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
            val second = draft(url = "https://two.test/v1", name = "Two", model = "backup-model")
            settings.save(draft(url = "https://one.test/v1"))
            settings.save(second)
            settings.save(second.copy(id = "p2", model = "primary-model"))
            // Each is the other's backup: a rejected key is only asked again when there is no backup.
            settings.setBackups(listOf(BackupModel("p2", "backup-model"), BackupModel("p1", "m")))
            router.stream(request).toList()
            assertEquals(setOf("p1", "p2"), router.state.value.providerBlocks.keys)

            if (promoteBySaving) {
                settings.save(second.copy(id = "p2", model = "primary-model", makeActive = true))
            } else {
                settings.select("p2", "primary-model")
            }
            assertEquals(ActiveModel("p2", "primary-model"), settings.overview().active)
            assertEquals(setOf("p1"), router.state.value.providerBlocks.keys)
            assertEquals(LlmChunk.Routed("p2", "primary-model"), router.stream(request).toList().first())
            assertEquals(setOf("p1", "p2"), router.state.value.providerBlocks.keys)

            settings.select("p2", "primary-model")
            settings.save(second.copy(id = "p2", model = "primary-model", makeActive = true))
            assertEquals(setOf("p1", "p2"), router.state.value.providerBlocks.keys)
            assertEquals(listOf(LlmChunk.Failed(LlmError.RouteExhausted())), router.stream(request).toList())
            assertEquals(listOf("one.test", "two.test", "two.test"), engine.requestHistory.map { it.url.host })
        }
    }

    @Test
    fun failedBackupOrPrimarySelectionWritesLeaveExistingBlocksAndSettingsUntouched() = runTest {
        val store = MemoryStore()
        var fail = false
        val configs = object : ProviderConfigStore by store {
            override suspend fun setBackups(backups: List<BackupModel>) {
                if (fail) throw IOException("Save failed")
                store.setBackups(backups)
            }

            override suspend fun setActive(active: ActiveModel) {
                if (fail) throw IOException("Save failed")
                store.setActive(active)
            }
        }
        val adapters = adaptersFor(MockEngine { respond("", HttpStatusCode.Unauthorized) })
        val router = LlmRouter(adapters, configs, store)
        val settings = ProviderAdmin(adapters, configs, store, router, CountingIds())
        val second = draft(url = "https://two.test/v1")
        settings.save(draft(url = "https://one.test/v1"))
        settings.save(second)
        settings.setBackups(listOf(BackupModel("p2", "m")))
        router.stream(request).toList()
        val before = router.state.value
        val selection = settings.overview()

        fail = true
        assertFailsWith<IOException> { settings.setBackups(emptyList()) }
        assertFailsWith<IOException> { settings.select("p2", "m") }
        assertFailsWith<IOException> { settings.save(second.copy(id = "p2", makeActive = true)) }
        assertEquals(setOf("p1", "p2"), before.providerBlocks.keys)
        assertEquals(before, router.state.value)
        assertEquals(selection, settings.overview())
    }

    @Test
    fun anOldInFlightFailureCannotReblockAnEditedKey() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.headers[HttpHeaders.Authorization] == "Bearer $SECRET") {
                entered.complete(Unit)
                release.await()
                respond("", HttpStatusCode.Unauthorized)
            } else {
                respond(okStream)
            }
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.save(draft())

        val old = async { router.stream(request).toList() }
        entered.await()
        settings.save(draft(id = "p1", key = "rotated"))
        release.complete(Unit)
        old.await()

        assertTrue(router.state.value.providerBlocks.isEmpty())
        router.stream(request).toList()
        assertEquals(2, engine.requestHistory.size)
        assertEquals("Bearer rotated", engine.requestHistory.last().headers[HttpHeaders.Authorization])
    }

    @Test
    fun providerAdminKeepsTheKeyOutOfTheConfig() = runTest {
        val store = MemoryStore()
        val admin = admin(store)

        admin.save(draft(url = "  https://example.test/v1 ", model = " m "))
        val saved = store.configs.getValue("p1")

        assertEquals("https://example.test/v1", saved.baseUrl)
        assertEquals(listOf("m"), store.models("p1").map { it.modelId })
        assertFalse(saved.toString().contains(SECRET))
        assertEquals(SECRET, store.secrets[saved.apiKey.value])

        admin.save(draft(url = "https://other.test/v1", key = "", model = "m2", id = "p1")) // blank key keeps the old one
        assertEquals(SECRET, store.secrets[store.configs.getValue("p1").apiKey.value])
        assertFalse(admin.overview().toString().contains(SECRET))
    }

    @Test
    fun nonLoopbackHttpProviderIsRejectedBeforeSavingOrSending() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { error("An insecure provider must not receive a request.") }
        val admin = admin(store, engine)
        val insecure = draft(url = "http://provider.example/v1")

        assertEquals(ProviderSaveResult.INCOMPLETE, admin.save(insecure))
        assertEquals(ModelListResult.Unavailable(null), admin.listModels(insecure))
        assertEquals(ConnectionTestResult.Incomplete, admin.testConnection(insecure))
        assertTrue(store.configs.isEmpty())
        assertTrue(store.secrets.isEmpty())
        assertTrue(engine.requestHistory.isEmpty())
    }

    @Test
    fun providerAdminUsesSafeNamesAndAddsHttpsWhenTheSchemeIsMissing() = runTest {
        val store = MemoryStore()
        val admin = admin(store)

        admin.save(draft(url = "openrouter.ai/api/v1", presetId = "openrouter"))
        admin.save(draft(url = "http://account:private@localhost:11434/v1", key = "k"))
        admin.save(draft(url = "https://my.host/v1", key = "k", name = " Mine "))

        assertEquals("https://openrouter.ai/api/v1", store.configs.getValue("p1").baseUrl)
        assertEquals(listOf("OpenRouter", providerReference("p2"), "Mine"), store.configs.values.map { it.name })
        assertEquals("http://account:private@localhost:11434/v1", store.configs.getValue("p2").baseUrl)
    }

    @Test
    fun providerAdminTrimsWhitespaceAroundAPastedKey() = runTest {
        val store = MemoryStore()
        admin(store).save(draft(key = "  $SECRET\n"))
        assertEquals(SECRET, store.secrets[store.configs.getValue("p1").apiKey.value])
    }

    @Test
    fun providerAdminRejectsIncompleteInputAndStoresNothing() = runTest {
        val store = MemoryStore()
        val admin = admin(store)

        assertEquals(ProviderSaveResult.INCOMPLETE, admin.save(draft(url = "")))
        assertEquals(ProviderSaveResult.INCOMPLETE, admin.save(draft(model = " ")))
        assertEquals(ProviderSaveResult.INCOMPLETE, admin.save(draft(key = " ")))

        assertTrue(store.configs.isEmpty())
        assertTrue(store.secrets.isEmpty())
        assertEquals(null, store.active())
    }

    @Test
    fun aSavedProviderWhoseKeyIsGoneNeedsANewKeyToSaveOrTest() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val admin = admin(store, engine)
        admin.save(draft())
        store.secrets.clear() // e.g. the secret file was lost

        assertEquals(ProviderSaveResult.INCOMPLETE, admin.save(draft(key = "", id = "p1", model = "m2")))
        assertEquals(ConnectionTestResult.Incomplete, admin.testConnection(draft(key = "", id = "p1")))
        assertTrue(engine.requestHistory.isEmpty())
        assertEquals(ProviderSaveResult.SAVED, admin.save(draft(key = "sk-new", id = "p1", model = "m2")))
    }

    @Test
    fun adminSavesTheKindAndUsesTheAnthropicFormatForModelListAndTest() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/models")) respond("""{"data":[{"id":"claude-a"}]}""") else respond(anthropicStream)
        }
        val admin = admin(store, engine)
        val anthropic = draft(url = "https://api.anthropic.com/v1", model = "claude-a", key = "sk-ant", presetId = "anthropic", kind = ProviderKind.ANTHROPIC)

        val catalog = assertIs<ModelListResult.Models>(admin.listModels(anthropic))
        assertEquals(listOf(CatalogModel("claude-a")), catalog.entries)
        assertEquals(ConnectionTestResult.Success, admin.testConnection(anthropic))
        admin.save(anthropic)

        assertEquals(ProviderKind.ANTHROPIC, store.configs.getValue("p1").kind)
        assertEquals(listOf(ProviderKind.ANTHROPIC), admin.overview().providers.map { it.kind })
        assertTrue(engine.requestHistory.all { it.headers["x-api-key"] == "sk-ant" && it.headers[HttpHeaders.Authorization] == null })
    }

    @Test
    fun aWrongAnthropicKeyFailsTheTestWithAuthFailed() = runTest {
        val engine = MockEngine { respond("{}", HttpStatusCode.Unauthorized) }
        val result = admin(MemoryStore(), engine).testConnection(draft(kind = ProviderKind.ANTHROPIC))
        assertEquals(ConnectionTestResult.Failure(LlmError.AuthFailed), result)
    }

    @Test
    fun listModelsParsesTheProvidersModelIdsUsingTheKey() = runTest {
        val engine = MockEngine {
            respond("""{"data":[{"id":"a/one","supported_parameters":["tools"],"context_length":8192},{"id":"b/two"},{"id":"a/one"}]}""")
        }

        val result = admin(MemoryStore(), engine).listModels(draft(url = "x.test/v1", presetId = "openrouter"))

        // The limit is read on every endpoint; tool support only where the list says it (OpenRouter).
        assertEquals(
            listOf(CatalogModel("a/one", null, 8192), CatalogModel("b/two")),
            assertIs<ModelListResult.Models>(result).entries,
        )
        val sent = engine.requestHistory.single()
        assertEquals("https://x.test/v1/models", sent.url.toString())
        assertEquals("Bearer $SECRET", sent.headers[HttpHeaders.Authorization])
    }

    @Test
    fun anOpenRouterCatalogSavesOnlyTheSelectedModelIncludingItsMetadata() = runTest {
        val store = MemoryStore()
        val engine = MockEngine {
            respond(
                """{"data":[
                    {"id":"tools","supported_parameters":["temperature","tools"],"context_length":8192},
                    {"id":"text","supported_parameters":["temperature"],"context_length":16384},
                    {"id":"empty","supported_parameters":[],"context_length":0},
                    {"id":"unknown","context_length":-1},
                    {"id":"context-only","context_length":2048}
                ]}""",
            )
        }
        val settings = admin(store, engine)
        val form = draft(url = "openrouter.ai/api/v1/", model = "text")

        val catalog = assertIs<ModelListResult.Models>(settings.listModels(form))
        assertEquals(
            listOf(
                CatalogModel("tools", true, 8192),
                CatalogModel("text", false, 16384),
                CatalogModel("empty", false),
                CatalogModel("unknown"),
                CatalogModel("context-only", contextLimit = 2048),
            ),
            catalog.entries,
        )
        assertTrue(store.modelRows.isEmpty())
        assertEquals(ProviderSaveResult.SAVED, settings.save(form.copy(catalog = catalog)))
        assertEquals(listOf(ModelProfile("p1", "text", false, 16384)), store.models("p1"))
        assertEquals(ActiveModel("p1", "text"), settings.overview().active)
        assertTrue(settings.overview().backups.isEmpty())
        assertFailsWith<IllegalArgumentException> { settings.setBackups(listOf(BackupModel("p1", "tools"))) }
        assertEquals("https://openrouter.ai/api/v1/models", engine.requestHistory.single().url.toString())
    }

    @Test
    fun aModelFromTheFullListIsAddedWithItsMetadataAndLeavesTheAppWideChoice() = runTest {
        val store = MemoryStore()
        val engine = MockEngine {
            respond("""{"data":[{"id":"m","context_length":2048},{"id":"new","supported_parameters":["tools"],"context_length":8192}]}""")
        }
        val settings = admin(store, engine)
        settings.save(draft(url = openRouter))
        settings.save(draft(url = "https://two.test/v1", model = "two"))
        settings.setBackups(listOf(BackupModel("p2", "two")))

        val catalog = assertIs<ModelListResult.Models>(settings.listModels("p1"))
        assertEquals("Bearer $SECRET", engine.requestHistory.single().headers[HttpHeaders.Authorization])
        assertTrue(settings.addModel("p1", "new", catalog))
        assertEquals(ModelProfile("p1", "new", true, 8192), store.model("p1", "new"))
        // Picking a saved model again keeps the order: the last one is what "Use for chat" takes.
        assertTrue(settings.addModel("p1", "m", catalog))
        assertEquals(listOf("m", "new"), store.models("p1").map { it.modelId })
        assertEquals(ActiveModel("p1", "m"), settings.overview().active)
        assertEquals(listOf(BackupModel("p2", "two")), settings.overview().backups)
    }

    @Test
    fun aModelFromAnOldListIsAddedWithoutItsMetadataAndADeletedProviderTakesNone() = runTest {
        val store = MemoryStore()
        val settings = admin(store, MockEngine { respond("""{"data":[{"id":"new","context_length":8192}]}""") })
        settings.save(draft(url = openRouter))
        val old = assertIs<ModelListResult.Models>(settings.listModels("p1"))
        settings.save(draft(url = openRouter).copy(id = "p1", apiKey = "rotated"))
        assertTrue(settings.addModel("p1", "new", old))
        assertEquals(ModelProfile("p1", "new"), store.model("p1", "new"))

        settings.delete("p1")
        assertFalse(settings.addModel("p1", "new", old))
        assertTrue(store.models("p1").isEmpty())
        assertEquals(ModelListResult.Unavailable(null), settings.listModels("p1"))
    }

    @Test
    fun refreshingSavedModelsPreservesSelectionsOrderAndLearnedRejections() = runTest {
        val store = MemoryStore()
        val engine = MockEngine {
            respond(
                """{"data":[
                    {"id":"second","supported_parameters":["tools"],"context_length":2048},
                    {"id":"first","supported_parameters":["tools"],"context_length":4096},
                    {"id":"unselected","supported_parameters":["tools"]}
                ]}""",
            )
        }
        val settings = admin(store, engine)
        settings.save(draft())
        settings.save(draft(url = openRouter, model = "first"))
        val saved = draft(url = openRouter, id = "p2", key = "", model = "second")
        settings.save(saved)
        settings.setBackups(listOf(BackupModel("p2", "first")))
        store.rejectTools("p2", "first")
        store.updateModelMetadata(ModelProfile("p2", "second", supportsTools = false))
        val before = settings.overview()

        val catalog = assertIs<ModelListResult.Models>(settings.listModels(saved))
        assertEquals(true, catalog.entries.single { it.id == "first" }.supportsTools)
        val after = settings.overview()
        assertEquals(before.providers.map { it.id to it.models }, after.providers.map { it.id to it.models })
        assertEquals(before.active, after.active)
        assertEquals(before.backups, after.backups)
        assertEquals(ContextLimit(4096, ContextLimitSource.CATALOG, 4096), after.providers.single { it.id == "p2" }.contextLimits["first"])
        assertEquals(
            listOf(ModelProfile("p2", "first", false, 4096), ModelProfile("p2", "second", true, 2048)),
            store.models("p2"),
        )
        settings.save(saved.copy(model = "first", catalog = catalog))
        assertEquals(ModelProfile("p2", "first", false, 4096), store.model("p2", "first"))
        assertEquals(before.backups, settings.overview().backups)
        assertEquals("Bearer $SECRET", engine.requestHistory.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun savingIgnoresCatalogMetadataForDifferentDraftEndpointKeyOrFormat() = runTest {
        val original = draft(url = openRouter)
        for (changed in listOf(
            original.copy(baseUrl = "https://openrouter.ai.example.test/api/v1"),
            original.copy(apiKey = "rotated"),
            original.copy(kind = ProviderKind.ANTHROPIC),
        )) {
            val store = MemoryStore()
            val settings = admin(store, MockEngine { respond("""{"data":[{"id":"m","supported_parameters":[],"context_length":4096}]}""") })
            val catalog = assertIs<ModelListResult.Models>(settings.listModels(original))
            assertEquals(listOf(CatalogModel("m", false, 4096)), catalog.entries)

            settings.save(changed.copy(catalog = catalog))
            assertEquals(ModelProfile("p1", "m"), store.model("p1", "m"))
        }
    }

    @Test
    fun catalogForAnEditedConnectionAppliesOnlyAfterItIsSaved() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond("""{"data":[{"id":"m","supported_parameters":["tools"],"context_length":4096}]}""") }
        val settings = admin(store, engine)
        val original = draft(url = openRouter)
        settings.save(original)
        store.updateModelMetadata(ModelProfile("p1", "m", false, 2048))
        val edited = original.copy(id = "p1", apiKey = "rotated", model = "other")

        val catalog = assertIs<ModelListResult.Models>(settings.listModels(edited))
        assertEquals(ModelProfile("p1", "m", false, 2048), store.model("p1", "m"))
        settings.save(edited.copy(catalog = catalog))
        assertEquals(listOf(ModelProfile("p1", "m", true, 4096), ModelProfile("p1", "other")), store.models("p1"))
        assertEquals("Bearer rotated", engine.requestHistory.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun anOldCatalogCannotUpdateOrBeResavedAfterTheEndpointOrKeyChanges() = runTest {
        val original = draft(url = openRouter)
        for (changed in listOf(original.copy(baseUrl = "https://other.test/v1"), original.copy(apiKey = "rotated"))) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val store = MemoryStore()
            var pauseResponse = false
            val engine = MockEngine {
                if (pauseResponse) {
                    entered.complete(Unit)
                    release.await()
                }
                respond("""{"data":[{"id":"m","supported_parameters":["tools"],"context_length":4096}]}""")
            }
            val settings = admin(store, engine)
            settings.save(original)
            val saved = original.copy(id = "p1", apiKey = "")
            store.updateModelMetadata(ModelProfile("p1", "m", contextLimit = 2048))
            store.rejectTools("p1", "m")
            val oldCatalog = assertIs<ModelListResult.Models>(settings.listModels(saved))
            assertEquals(ModelProfile("p1", "m", false, 4096), store.model("p1", "m"))
            pauseResponse = true

            val pending = async { settings.listModels(saved) }
            entered.await()
            settings.save(changed.copy(id = "p1"))
            assertEquals(ModelProfile("p1", "m"), store.model("p1", "m"))
            // Returning to the same connection still must not resurrect the old request.
            settings.save(original.copy(id = "p1"))
            release.complete(Unit)

            assertEquals(ModelListResult.Unavailable(null), pending.await())
            settings.save(saved.copy(catalog = oldCatalog))
            assertEquals(ModelProfile("p1", "m"), store.model("p1", "m"))
        }
    }

    @Test
    fun aLateResponseCannotReplaceANewerCatalogForTheSameConnection() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val engine = MockEngine {
            if (waiting.complete(Unit)) {
                release.await()
                respond("""{"data":[{"id":"m","supported_parameters":[],"context_length":2048}]}""")
            } else {
                respond("""{"data":[{"id":"m","supported_parameters":["tools"],"context_length":4096}]}""")
            }
        }
        val settings = admin(store, engine)
        val original = draft(url = openRouter)
        settings.save(original)
        val saved = original.copy(id = "p1", apiKey = "")

        val older = async { settings.listModels(saved) }
        waiting.await()
        assertIs<ModelListResult.Models>(settings.listModels(saved))
        release.complete(Unit)

        assertEquals(ModelListResult.Unavailable(null), older.await())
        assertEquals(ModelProfile("p1", "m", true, 4096), store.model("p1", "m"))
    }

    @Test
    fun aFailedKeyRotationDoesNotForgetTheModelsCapabilityAndLimit() = runTest {
        val store = MemoryStore()
        val secrets = object : SecretPort by store {
            override suspend fun put(ref: SecretRef, secret: String) {
                check(secret != "replacement") { "Key store rejected the write" }
                store.put(ref, secret)
            }
        }
        val adapters = adaptersFor(MockEngine { respond(okStream) })
        val router = LlmRouter(adapters, store, secrets)
        val settings = ProviderAdmin(adapters, store, secrets, router, CountingIds())
        val original = draft(url = openRouter)
        settings.save(original)
        store.updateModelMetadata(ModelProfile("p1", "m", true, 4096))
        store.rejectTools("p1", "m")

        assertFailsWith<IllegalStateException> { settings.save(original.copy(id = "p1", apiKey = "replacement")) }

        assertEquals(ModelProfile("p1", "m", false, 4096), store.model("p1", "m"))
        assertEquals(SECRET, secrets.get(store.configs.getValue("p1").apiKey))
    }

    @Test
    fun listModelsFallsBackToManualEntryOnAnythingUnusable() = runTest {
        suspend fun result(engine: MockEngine) = admin(MemoryStore(), engine).listModels(draft())

        assertEquals(ModelListResult.Unavailable(LlmError.Server), result(MockEngine { respond("nope", HttpStatusCode.NotFound) }))
        assertEquals(ModelListResult.Unavailable(LlmError.AuthFailed), result(MockEngine { respond("{}", HttpStatusCode.Unauthorized) }))
        assertEquals(ModelListResult.Unavailable(null), result(MockEngine { respond("""{"data":[]}""") }))
        assertEquals(ModelListResult.Unavailable(LlmError.Server), result(MockEngine { respond("<html>") }))
        assertEquals(ModelListResult.Unavailable(LlmError.Network), result(MockEngine { throw IOException("down") }))
        assertEquals(ModelListResult.Unavailable(null), admin(MemoryStore()).listModels(draft(key = "")))
    }

    @Test
    fun testConnectionSucceedsOnTheFirstTextAndSendsOneChatRequest() = runTest {
        val engine = MockEngine { respond(okStream) }

        val result = admin(MemoryStore(), engine).testConnection(draft(model = "m"))

        assertEquals(ConnectionTestResult.Success, result)
        val sent = engine.requestHistory.single()
        assertEquals("https://x.test/v1/chat/completions", sent.url.toString())
        assertEquals("Bearer $SECRET", sent.headers[HttpHeaders.Authorization])
        assertFalse(sent.body.toByteArray().decodeToString().contains(SECRET))
    }

    @Test
    fun testConnectionReportsEachFailureReasonWithoutEchoingKeyOrBody() = runTest {
        suspend fun result(engine: MockEngine) = admin(MemoryStore(), engine).testConnection(draft())

        val body = "sk-leaked-in-body $SECRET"
        assertEquals(ConnectionTestResult.Failure(LlmError.AuthFailed), result(MockEngine { respond(body, HttpStatusCode.Unauthorized) }))
        assertEquals(ConnectionTestResult.Failure(LlmError.QuotaExhausted), result(MockEngine { respond(body, HttpStatusCode.PaymentRequired) }))
        assertEquals(ConnectionTestResult.Failure(LlmError.RateLimited(null)), result(MockEngine { respond(body, HttpStatusCode.TooManyRequests) }))
        assertEquals(ConnectionTestResult.Failure(LlmError.Server), result(MockEngine { respond(body, HttpStatusCode.BadGateway) }))
        assertEquals(ConnectionTestResult.Failure(LlmError.Network), result(MockEngine { throw IOException("down") }))
        assertFalse(ConnectionTestResult.Failure(LlmError.AuthFailed).toString().contains(SECRET))
    }

    @Test
    fun testConnectionNeedsUrlModelAndAKeyAndSendsNothingWithout() = runTest {
        val engine = MockEngine { respond(okStream) }
        val admin = admin(MemoryStore(), engine)

        assertEquals(ConnectionTestResult.Incomplete, admin.testConnection(draft(url = "")))
        assertEquals(ConnectionTestResult.Incomplete, admin.testConnection(draft(model = "")))
        assertEquals(ConnectionTestResult.Incomplete, admin.testConnection(draft(key = "")))
        assertTrue(engine.requestHistory.isEmpty())
    }

    @Test
    fun testConnectionOfASavedProviderWithABlankKeyUsesTheStoredKey() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val admin = admin(store, engine)
        admin.save(draft())

        val result = admin.testConnection(draft(key = "", id = "p1"))

        assertEquals(ConnectionTestResult.Success, result)
        assertEquals("Bearer $SECRET", engine.requestHistory.single().headers[HttpHeaders.Authorization])
    }

    private val catalogOf4096 = """{"data":[{"id":"m","context_length":4096}]}"""

    @Test
    fun theOverviewShowsEachModelsLimitAndWhereItComesFrom() = runTest {
        val store = MemoryStore()
        val settings = admin(store, MockEngine { respond(catalogOf4096) })
        settings.save(draft(model = "m"))
        settings.save(draft(model = "other", id = "p1", key = ""))

        suspend fun limits() = settings.overview().providers.single().contextLimits
        assertEquals(ContextLimit(400_000, ContextLimitSource.DEFAULT), limits()["m"])

        store.updateModelMetadata(ModelProfile("p1", "m", contextLimit = 1_000_000))
        assertEquals(ContextLimit(400_000, ContextLimitSource.CATALOG, catalogTokens = 1_000_000), limits()["m"])

        store.learnContextLimit("p1", "m", 31_000)
        assertEquals(ContextLimit(31_000, ContextLimitSource.LEARNED, catalogTokens = 1_000_000), limits()["m"])

        assertTrue(settings.setContextLimit("p1", "m", 900_000))
        assertEquals(ContextLimit(900_000, ContextLimitSource.MANUAL, catalogTokens = 1_000_000), limits()["m"])
    }

    @Test
    fun settingTheLimitNeedsASavedModelAndAtLeast1024Tokens() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.save(draft(model = "m"))

        assertFalse(settings.setContextLimit("p1", "m", 1_023))
        assertFalse(settings.setContextLimit("p1", "not-saved", 8_192))
        assertFalse(settings.setContextLimit("nobody", "m", 8_192))
        assertNull(store.model("p1", "m")?.manualContextLimit)
        assertTrue(settings.setContextLimit("p1", "m", 1_024))
        assertEquals(1_024, store.model("p1", "m")?.manualContextLimit)
    }

    @Test
    fun clearingTheUsersLimitAlsoDropsTheLearnedOne() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.save(draft(model = "m"))
        store.updateModelMetadata(ModelProfile("p1", "m", contextLimit = 64_000))
        store.learnContextLimit("p1", "m", 16_000)
        settings.setContextLimit("p1", "m", 100_000)

        assertTrue(settings.setContextLimit("p1", "m", null))

        // Back on the catalog: neither the user's limit nor the learned one is left.
        assertEquals(ModelProfile("p1", "m", contextLimit = 64_000), store.model("p1", "m"))
    }

    @Test
    fun theUsersLimitSurvivesLoadingTheModelListAgainAndSavingTheForm() = runTest {
        val store = MemoryStore()
        val settings = admin(store, MockEngine { respond(catalogOf4096) })
        val saved = draft(model = "m")
        settings.save(saved)
        settings.setContextLimit("p1", "m", 50_000)

        val catalog = assertIs<ModelListResult.Models>(settings.listModels(saved.copy(id = "p1")))
        settings.save(saved.copy(id = "p1", apiKey = "", catalog = catalog))

        assertEquals(50_000, store.model("p1", "m")?.manualContextLimit)
        assertEquals(50_000, settings.overview().providers.single().contextLimits.getValue("m").tokens)
    }

    @Test
    fun aCatalogRefreshKeepsALearnedLimit() = runTest {
        val store = MemoryStore()
        val settings = admin(store, MockEngine { respond("""{"data":[{"id":"m","context_length":200000}]}""") })
        val saved = draft(model = "m")
        settings.save(saved)
        store.learnContextLimit("p1", "m", 20_000)

        settings.listModels(saved.copy(id = "p1"))

        assertEquals(ModelProfile("p1", "m", contextLimit = 200_000, learnedContextLimit = 20_000), store.model("p1", "m"))
        assertEquals(20_000, store.model("p1", "m")?.contextWindow?.tokens)
    }

    @Test
    fun changingTheConnectionDropsCatalogAndLearnedLimitsButKeepsTheUsers() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.save(draft(model = "m"))
        settings.save(draft(model = "n", id = "p1", key = ""))
        store.updateModelMetadata(ModelProfile("p1", "m", contextLimit = 64_000))
        store.learnContextLimit("p1", "m", 16_000)
        store.updateModelMetadata(ModelProfile("p1", "n", contextLimit = 32_000))
        settings.setContextLimit("p1", "n", 12_000)

        settings.save(draft(url = "https://elsewhere.test/v1", model = "n", id = "p1", key = ""))

        assertEquals(ModelProfile("p1", "m"), store.model("p1", "m"))
        assertEquals(ModelProfile("p1", "n", manualContextLimit = 12_000), store.model("p1", "n"))
    }

    private suspend fun ProviderAdmin.saveFour(store: MemoryStore) {
        save(draft(url = "https://one.test/v1", model = "one-a"))
        save(draft(url = "https://two.test/v1", model = "two-a"))
        save(draft(url = "https://three.test/v1", model = "three-a"))
        save(draft(url = "https://three.test/v1", model = "three-b", id = "p3", key = ""))
        save(draft(url = "https://four.test/v1", model = "four-a"))
        assertEquals(ActiveModel("p1", "one-a"), store.active())
    }

    @Test
    fun deletingAnUnusedProviderRemovesItsKeyModelsAndRowAndTouchesNothingElse() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.saveFour(store)
        settings.setBackups(listOf(BackupModel("p3", "three-a")))
        val keyOfP2 = store.configs.getValue("p2").apiKey.value

        settings.delete("p2")

        assertEquals(listOf("p1", "p3", "p4"), settings.overview().providers.map { it.id })
        assertTrue(store.modelRows.none { it.providerId == "p2" })
        assertNull(store.secrets[keyOfP2])
        assertEquals(listOf(keyOfP2), store.deletedSecrets)
        assertEquals(ActiveModel("p1", "one-a"), store.active())
        assertEquals(listOf(BackupModel("p3", "three-a")), settings.overview().backups)
        assertEquals(listOf("three-a", "three-b"), store.models("p3").map { it.modelId })
        assertEquals(SECRET, store.secrets[store.configs.getValue("p3").apiKey.value])
    }

    @Test
    fun deletingABackupKeepsTheOrderOfTheOthers() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.saveFour(store)
        settings.setBackups(listOf(BackupModel("p4", "four-a"), BackupModel("p2", "two-a"), BackupModel("p3", "three-b")))

        settings.delete("p2")

        assertEquals(listOf(BackupModel("p4", "four-a"), BackupModel("p3", "three-b")), settings.overview().backups)
        assertEquals(ActiveModel("p1", "one-a"), store.active())
    }

    @Test
    fun deletingTheChatProviderMovesChatToTheFirstOtherBackupAndTheNextRequestUsesIt() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { respond(okStream) }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.saveFour(store)
        settings.setBackups(listOf(BackupModel("p1", "one-a"), BackupModel("p4", "four-a"), BackupModel("p2", "two-a")))

        settings.delete("p1")

        assertEquals(ActiveModel("p4", "four-a"), store.active())
        assertEquals(ActiveModel("p4", "four-a"), settings.overview().active)
        assertEquals(LlmChunk.Routed("p4", "four-a"), router.stream(request).toList().first())
        assertEquals(listOf("four.test"), engine.requestHistory.map { it.url.host })
    }

    @Test
    fun deletingTheChatProviderWithNoBackupsMovesChatToTheNewestOtherProviderAndItsNewestModel() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.saveFour(store)

        settings.delete("p1")
        assertEquals(ActiveModel("p4", "four-a"), store.active())
        settings.select("p3", "three-a")
        settings.delete("p3")
        assertEquals(ActiveModel("p4", "four-a"), store.active())

        // The newest provider's newest saved model, not the one it was saved with first.
        val again = admin(MemoryStore())
        again.save(draft(url = "https://a.test/v1", model = "a"))
        again.save(draft(url = "https://b.test/v1", model = "b1"))
        again.save(draft(url = "https://b.test/v1", model = "b2", id = "p2", key = ""))
        again.delete("p1")
        assertEquals(ActiveModel("p2", "b2"), again.overview().active)
    }

    @Test
    fun deletingTheLastProviderClearsTheChoiceAndTheKey() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.save(draft())

        settings.delete("p1")

        assertNull(store.active())
        assertNull(settings.overview().active)
        assertTrue(settings.overview().providers.isEmpty())
        assertTrue(store.secrets.isEmpty())
        assertTrue(store.modelRows.isEmpty())
    }

    @Test
    fun aFailedRowDeleteLeavesTheProviderListedAndARetryFinishesIt() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.saveFour(store)
        val before = settings.overview()

        store.failDeleteProvider = true
        assertFailsWith<IOException> { settings.delete("p1") }
        assertEquals(before, settings.overview())
        assertTrue(store.secrets[store.configs.getValue("p1").apiKey.value] == null) // the key went first

        store.failDeleteProvider = false
        settings.delete("p1")
        assertEquals(listOf("p2", "p3", "p4"), settings.overview().providers.map { it.id })
        assertEquals(ActiveModel("p4", "four-a"), store.active())
    }

    @Test
    fun deletingAProviderThatIsAlreadyGoneIsANoOp() = runTest {
        val store = MemoryStore()
        val settings = admin(store)
        settings.saveFour(store)
        val before = settings.overview()

        settings.delete("nope")

        assertEquals(before, settings.overview())
        assertTrue(store.deletedSecrets.isEmpty())
    }

    @Test
    fun deletingAProviderClearsItsBlocksAndQuotaButNotThoseOfOthers() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.encodedPath.endsWith("/key")) respond("""{"data":{"limit":10,"limit_remaining":4}}""")
            else respond("", HttpStatusCode.Unauthorized)
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.save(draft(url = openRouter, presetId = "openrouter"))
        settings.save(draft(url = "https://two.test/v1"))
        settings.setBackups(listOf(BackupModel("p2", "m")))
        router.stream(request).toList()
        settings.fetchQuota("p1")
        assertEquals(setOf("p1", "p2"), router.state.value.providerBlocks.keys)
        assertEquals(setOf("p1"), router.state.value.quota.keys)

        settings.delete("p2")
        assertEquals(setOf("p1"), router.state.value.providerBlocks.keys)
        assertEquals(setOf("p1"), router.state.value.quota.keys)

        settings.delete("p1")
        assertTrue(router.state.value.providerBlocks.isEmpty())
        assertTrue(router.state.value.quota.isEmpty())
    }

    @Test
    fun aLateQuotaOrCatalogResultForADeletedProviderIsDropped() = runTest {
        val quotaEntered = CompletableDeferred<Unit>()
        val quotaRelease = CompletableDeferred<Unit>()
        val modelsEntered = CompletableDeferred<Unit>()
        val modelsRelease = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.encodedPath.endsWith("/key")) {
                quotaEntered.complete(Unit)
                quotaRelease.await()
                respond("""{"data":{"limit":10,"limit_remaining":4}}""")
            } else {
                modelsEntered.complete(Unit)
                modelsRelease.await()
                respond("""{"data":[{"id":"m","supported_parameters":["tools"],"context_length":4096}]}""")
            }
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.save(draft(url = openRouter))
        settings.save(draft(url = "https://two.test/v1"))

        val quota = async { settings.fetchQuota("p1") }
        quotaEntered.await()
        settings.delete("p1")
        quotaRelease.complete(Unit)
        quota.await()
        assertNull(router.state.value.quota["p1"])

        val catalog = async { settings.listModels(draft(url = "https://two.test/v1", id = "p2", key = "")) }
        modelsEntered.await()
        settings.delete("p2")
        modelsRelease.complete(Unit)
        assertEquals(ModelListResult.Unavailable(null), catalog.await())
        assertEquals("two.test", engine.requestHistory.last().url.host)
        assertTrue(engine.requestHistory.last().url.encodedPath.endsWith("/models"))
        assertTrue(store.modelRows.isEmpty())
    }

    @Test
    fun aReplyStreamingOnTheDeletedChatProviderCannotBlockItOrBringItBack() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.host == "one.test") {
                entered.complete(Unit)
                release.await()
                respond("", HttpStatusCode.TooManyRequests, headersOf("x-ratelimit-remaining-requests" to listOf("0")))
            } else {
                respond(okStream)
            }
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.save(draft(url = "https://one.test/v1", model = "one-a"))
        settings.save(draft(url = "https://two.test/v1", model = "two-a"))
        settings.setBackups(listOf(BackupModel("p2", "two-a")))

        val inFlight = async { router.stream(request).toList() }
        entered.await()
        settings.delete("p1")
        release.complete(Unit)
        val reply = inFlight.await()

        // The reply fell back to the healthy backup and finished: no failure, no exhausted route.
        assertTrue(reply.none { it is LlmChunk.Failed })
        assertTrue(reply.any { it is LlmChunk.Routed && it.providerId == "p2" && it.modelId == "two-a" })
        assertTrue(reply.last() is LlmChunk.Done)
        assertFalse("p1" in router.state.value.providerBlocks)
        assertFalse("p1" in router.state.value.quota)
        assertTrue(store.modelRows.none { it.providerId == "p1" })
        assertNull(store.provider("p1"))
        assertEquals(ActiveModel("p2", "two-a"), store.active())
        val before = engine.requestHistory.size
        assertEquals(LlmChunk.Routed("p2", "two-a"), router.stream(request).toList().first())
        assertTrue(engine.requestHistory.drop(before).none { it.url.host == "one.test" })
    }

    @Test
    fun aDeletedBackupIsNeverTriedWhenTheChatProviderFails() = runTest {
        val store = MemoryStore()
        val engine = MockEngine { sent ->
            if (sent.url.host == "one.test") respond("", HttpStatusCode.Unauthorized) else respond(okStream)
        }
        val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val settings = ProviderAdmin(adapters, store, store, router, CountingIds())
        settings.save(draft(url = "https://one.test/v1"))
        settings.save(draft(url = "https://two.test/v1"))
        settings.save(draft(url = "https://three.test/v1"))
        settings.setBackups(listOf(BackupModel("p2", "m"), BackupModel("p3", "m")))

        settings.delete("p2")
        router.stream(request).toList()

        assertEquals(listOf("one.test", "three.test"), engine.requestHistory.map { it.url.host })
    }
}
