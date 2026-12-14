package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolChoice
import dev.lusalhi.lumynoid.core.ToolDefinition
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A summary request holds every turn it was made for, so the router never shrinks it to fit (AD-30, AD-31). */
class SummaryRequestRouterTest {
    private val tooLong = """{"error":{"message":"Your input exceeds the context window of this model"}}"""

    private class Fixture(val engine: MockEngine) {
        val store = MemoryStore()
        private val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())

        suspend fun configure(withBackup: Boolean = false) {
            admin.save(draft(url = "https://primary.test/v1", name = "Primary", model = "primary-model"))
            if (withBackup) {
                admin.save(draft(url = "https://backup.test/v1", name = "Backup", key = "backup-key", model = "backup-model"))
                admin.setBackups(listOf(BackupModel("p2", "backup-model")))
            }
        }
    }

    /** [turns] ended turns of about [tokens] tokens each, then the running task. */
    private fun chat(turns: Int, tokens: Int): ContextRequest {
        val events = buildList {
            repeat(turns) { index ->
                add(TaskEvent.UserMessage("u$index", "t$index", index.toLong(), Origin.User, "q$index " + "x".repeat(tokens * 4)))
                add(TaskEvent.AssistantMessage("a$index", "t$index", index.toLong(), "answer $index"))
                add(TaskEvent.TaskFinished("e$index", "t$index", index.toLong()))
            }
            add(TaskEvent.UserMessage("now-u", "now", 1_000L, Origin.User, "now?"))
        }
        return ContextAssembler.capture(events, "now")
    }

    private fun summary(request: ContextRequest) = request.copy(mayDropTurns = false, toolChoice = ToolChoice.NONE)

    @Test
    fun aBackupWhoseWindowIsTooSmallForEveryTurnIsSkippedAndTheNextOneGetsTheRequest() = runTest {
        val f = Fixture(MockEngine { respond(okStream) })
        f.configure(withBackup = true)
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 8_000))
        f.store.updateModelMetadata(ModelProfile("p2", "backup-model", contextLimit = 400_000))
        val request = chat(turns = 4, tokens = 4_000)

        // An ordinary request is fitted to the small window by dropping old turns, and the primary takes it.
        f.router.stream(request).toList()
        assertEquals(listOf("primary.test"), f.engine.requestHistory.map { it.url.host })

        // A summary request may not drop any, so the primary is skipped, with the context limit as the reason.
        val chunks = f.router.stream(summary(request)).toList()
        assertEquals(listOf("primary.test", "backup.test"), f.engine.requestHistory.map { it.url.host })
        val routed = chunks.filterIsInstance<LlmChunk.Routed>().single()
        assertEquals(ProviderSwitchReason.CONTEXT_LIMIT, routed.providerSwitch?.reason)
        assertEquals(LlmChunk.Done(), chunks.last())
    }

    @Test
    fun aRefusalAsTooLongEndsTheSummaryRequestWithoutASecondSmallerOne() = runTest {
        val request = chat(turns = 8, tokens = 4_000)
        val ordinary = Fixture(MockEngine { respond(tooLong, HttpStatusCode.BadRequest) }).also { it.configure() }
        ordinary.router.stream(request).toList()
        assertEquals(2, ordinary.engine.requestHistory.size, "an ordinary request is asked again with fewer turns")

        val f = Fixture(MockEngine { respond(tooLong, HttpStatusCode.BadRequest) }).also { it.configure() }
        val chunks = f.router.stream(summary(request)).toList()
        assertEquals(1, f.engine.requestHistory.size)
        assertIs<LlmError.ContextOverflow>(assertIs<LlmChunk.Failed>(chunks.last()).error)
    }

    @Test
    fun aSummaryRequestNoModelFitsGivesContextLimitExceededAndSendsNothing() = runTest {
        val f = Fixture(MockEngine { respond(okStream) })
        f.configure()
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 8_000))

        val chunks = f.router.stream(summary(chat(turns = 4, tokens = 4_000))).toList()

        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextLimitExceeded)), chunks)
        assertTrue(f.engine.requestHistory.isEmpty())
    }

    @Test
    fun aSummaryCutOffByTheLengthLimitOfAModelWithoutToolsIsKeptButAnOrdinaryReplyStillFails() = runTest {
        val cutOff = sse(
            """data: {"choices":[{"delta":{"content":"half a summary"},"finish_reason":"length"}]}""",
            "data: [DONE]",
        )
        val f = Fixture(MockEngine { respond(cutOff) })
        f.configure()
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsTools = false))
        val tools = listOf(ToolDefinition("lookup", "Look up a value", JsonObject(emptyMap())))
        val request = chat(turns = 2, tokens = 100).copy(tools = tools)

        val kept = f.router.stream(summary(request)).toList()
        assertEquals("half a summary", kept.filterIsInstance<LlmChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(LlmChunk.Done(truncated = true), kept.last())

        val ordinary = f.router.stream(request).toList()
        assertIs<LlmChunk.Failed>(ordinary.last())
    }
}
