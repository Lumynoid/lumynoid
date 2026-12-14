package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextBudget
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/** What the router tells compaction about the active model, and the output limit it puts on a request (AD-30, AD-31). */
class ContextBudgetRouterTest {
    private class Fixture(val engine: MockEngine, val kind: ProviderKind) {
        val store = MemoryStore()
        private val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())

        suspend fun configure() {
            admin.save(
                draft(
                    url = if (kind == ProviderKind.ANTHROPIC) "https://api.anthropic.test/v1" else "https://primary.test/v1",
                    name = "Primary", model = "primary-model", kind = kind,
                ),
            )
        }

        suspend fun body(index: Int = 0) = Json.parseToJsonElement(engine.requestHistory[index].body.toByteArray().decodeToString()).jsonObject
    }

    /** About [tokens] tokens of conversation and the running task. */
    private fun chat(tokens: Int) = ContextAssembler.capture(
        listOf(TaskEvent.UserMessage("u", "now", 1L, Origin.User, "x".repeat(tokens * 4))),
        "now",
    )

    @Test
    fun theLimitsAreThoseOfTheActiveModelAndNotOfABackup() = runTest {
        val f = Fixture(MockEngine { respond(okStream) }, ProviderKind.OPENAI_COMPATIBLE)
        f.configure()
        assertEquals(ContextAssembler.DEFAULT_CONTEXT_LIMIT, f.router.limits().window)
        assertEquals(ModelRef("p1", "primary-model"), f.router.limits().model)

        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))
        assertEquals(200_000, f.router.limits().window)
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", manualContextLimit = 32_000))
        assertEquals(32_000, f.router.limits().window)
    }

    @Test
    fun withNoActiveModelTheLimitIsTheDefaultAndNoModelIsNamed() = runTest {
        val f = Fixture(MockEngine { respond(okStream) }, ProviderKind.OPENAI_COMPATIBLE)
        f.store.activeModel = null
        assertNull(f.router.limits().model)
        assertEquals(ContextAssembler.DEFAULT_CONTEXT_LIMIT, f.router.limits().window)
    }

    @Test
    fun aClaudeRequestAsksForTheCatalogLimitUpTo32000AndWithinWhatTheWindowLeaves() = runTest {
        val f = Fixture(MockEngine { respond(anthropicStream) }, ProviderKind.ANTHROPIC)
        f.configure()

        // Unknown catalog: 8,192 in place of the catalog value.
        f.router.stream(chat(1_000)).toList()
        assertEquals("8192", f.body(0).getValue("max_tokens").jsonPrimitive.content)

        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 64_000))
        f.router.stream(chat(1_000)).toList()
        assertEquals("32000", f.body(1).getValue("max_tokens").jsonPrimitive.content)

        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 4_096))
        f.router.stream(chat(1_000)).toList()
        assertEquals("4096", f.body(2).getValue("max_tokens").jsonPrimitive.content)

        // A window the request nearly fills: what is left of it, so that input and output together fit.
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 32_000, manualContextLimit = 20_000))
        val request = chat(11_000)
        val estimate = requireNotNull(request.fit(20_000)).estimatedTokens
        f.router.stream(request).toList()
        assertEquals((20_000 - estimate).toString(), f.body(3).getValue("max_tokens").jsonPrimitive.content)
    }

    @Test
    fun theOutputLimitOfTheModelListIsSavedWithTheProviderAndUsedAndAnOpenAiListGivesNone() = runTest {
        for ((kind, saved) in listOf(ProviderKind.ANTHROPIC to 64_000, ProviderKind.OPENAI_COMPATIBLE to null)) {
            var sizes = """"max_tokens":64000"""
            val f = Fixture(
                MockEngine { request ->
                    if (request.url.encodedPath.endsWith("/models")) respond("""{"data":[{"id":"primary-model",$sizes}]}""")
                    else respond(if (kind == ProviderKind.ANTHROPIC) anthropicStream else okStream)
                },
                kind,
            )
            val form = draft(url = "https://provider.test/v1", name = "Primary", model = "primary-model", kind = kind)
            f.admin.save(form.copy(catalog = assertIs<ModelListResult.Models>(f.admin.listModels(form))))
            assertEquals(saved, f.store.model("p1", "primary-model")?.maxOutputTokens)

            // Reading the list of a saved provider again, with nothing but this limit in it, replaces the stored one.
            sizes = """"max_tokens":16000"""
            f.admin.listModels(form.copy(id = "p1", apiKey = ""))
            assertEquals(saved?.let { 16_000 }, f.store.model("p1", "primary-model")?.maxOutputTokens)

            f.router.stream(chat(1_000)).toList()
            val body = f.body(f.engine.requestHistory.lastIndex)
            assertEquals(saved?.let { "16000" }, body["max_tokens"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun aRequestWithNoEstimateKeepsTheFixedLimitAndOpenAiSendsNoOutputLimit() = runTest {
        val claude = Fixture(MockEngine { respond(anthropicStream) }, ProviderKind.ANTHROPIC)
        claude.configure()
        claude.router.stream(LlmRequest(listOf(LlmMessage(Role.USER, "hi")))).toList()
        assertEquals("8192", claude.body().getValue("max_tokens").jsonPrimitive.content)

        val openAi = Fixture(MockEngine { respond(okStream) }, ProviderKind.OPENAI_COMPATIBLE)
        openAi.configure()
        openAi.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 4_096))
        openAi.router.stream(chat(1_000)).toList()
        val body = openAi.body()
        assertFalse("max_tokens" in body || "max_completion_tokens" in body)
    }

    @Test
    fun theCatalogOutputLimitIsKeptAcrossARefreshThatDoesNotReportIt() = runTest {
        val f = Fixture(MockEngine { respond(anthropicStream) }, ProviderKind.ANTHROPIC)
        f.configure()
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 12_000))
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))
        assertEquals(12_000, f.store.model("p1", "primary-model")?.maxOutputTokens)
        f.store.clearModelMetadata("p1")
        assertNull(f.store.model("p1", "primary-model")?.maxOutputTokens)
    }

    @Test
    fun outputLimitMatchesTheBudgetRule() {
        assertEquals(8_192, ContextBudget.outputLimit(null, 400_000, 1_000))
        assertEquals(32_000, ContextBudget.outputLimit(128_000, 400_000, 1_000))
        assertEquals(500, ContextBudget.outputLimit(8_192, 1_000, 500))
    }

    @Test
    fun aCappedRequestAsksForTheSmallerOfItsCapAndWhatTheModelAllows() = runTest {
        val f = Fixture(MockEngine { respond(anthropicStream) }, ProviderKind.ANTHROPIC)
        f.configure()
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 64_000))

        f.router.stream(chat(1_000).copy(maxOutputTokens = 3_200)).toList()
        assertEquals("3200", f.body(0).getValue("max_tokens").jsonPrimitive.content)

        // A request without a cap is as before.
        f.router.stream(chat(1_000)).toList()
        assertEquals("32000", f.body(1).getValue("max_tokens").jsonPrimitive.content)

        // A model that allows less than the cap keeps its own limit.
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", maxOutputTokens = 2_000))
        f.router.stream(chat(1_000).copy(maxOutputTokens = 3_200)).toList()
        assertEquals("2000", f.body(2).getValue("max_tokens").jsonPrimitive.content)
    }
}
