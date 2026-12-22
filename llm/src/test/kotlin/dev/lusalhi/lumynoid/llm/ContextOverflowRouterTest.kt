package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextBudget
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.TaskEvent
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The overflow rules of AD-30 as the router applies them: what is saved, what is retried and what is never touched. */
class ContextOverflowRouterTest {
    private val unnumbered = """{"error":{"message":"Your input exceeds the context window of this model"}}"""
    private fun numbered(limit: Int) =
        """{"error":{"message":"This model's maximum context length is $limit tokens. However, you requested 99999 tokens"}}"""

    /** A chat of [turns] finished turns of [chars] characters each, then the running task. About chars / 4 tokens each. */
    private fun chat(turns: Int, chars: Int, current: String = "now?"): ContextRequest {
        val events = buildList {
            repeat(turns) { index ->
                add(TaskEvent.UserMessage("u$index", "t$index", index.toLong(), Origin.User, "q$index " + "x".repeat(chars)))
                add(TaskEvent.AssistantMessage("a$index", "t$index", index.toLong(), "answer $index"))
            }
            add(TaskEvent.UserMessage("now-u", "now", 1_000L, Origin.User, current))
        }
        return ContextAssembler.capture(events, "now")
    }

    private val fiftyThousandTokens get() = chat(turns = 10, chars = 20_000)

    private class Fixture(val engine: MockEngine) {
        val store = MemoryStore()
        private val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())

        suspend fun configure(vararg backups: Pair<String, String>) {
            admin.save(draft(url = "https://primary.test/v1", name = "Primary", model = "primary-model"))
            backups.forEachIndexed { index, (url, model) ->
                admin.save(draft(url = url, name = "Backup$index", key = "backup-key", model = model))
            }
            if (backups.isNotEmpty()) {
                admin.setBackups(backups.mapIndexed { index, (_, model) -> BackupModel("p${index + 2}", model) })
            }
        }

        fun primary() = store.modelRows.single { it.providerId == "p1" }
    }

    private suspend fun MockEngine.size(index: Int) = requestHistory[index].body.toByteArray().size

    /** Refuses a request over [chars] bytes with [refusal]; answers a smaller one. */
    private fun refusing(refusal: String, chars: Int = 140_000) = MockEngine { sent ->
        if (sent.body.toByteArray().size > chars) respond(refusal, HttpStatusCode.BadRequest) else respond(okStream)
    }

    private fun List<LlmChunk>.limitLearned() = filterIsInstance<LlmChunk.LimitLearned>().single()

    @Test
    fun anUnknownModelGetsA400kRequest() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()

        // 15 turns of 75,000 characters are about 281,000 tokens: 400,000 leaves room for all of them, a smaller window does not.
        val chunks = fixture.router.stream(chat(turns = 15, chars = 75_000)).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(1, fixture.engine.requestHistory.size)
        assertTrue(fixture.engine.size(0) > 15 * 75_000, "${fixture.engine.size(0)}")
    }

    @Test
    fun aModelWithALargerWindowIsFittedToTheDefaultCeiling() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 1_000_000))
        // 20 turns of 75,000 characters are 1.5 million characters: more than 400,000 tokens leave room for.
        fixture.router.stream(chat(turns = 20, chars = 75_000)).toList()

        val budgetChars = ContextBudget.requestChars(400_000).toInt()
        assertTrue(fixture.engine.size(0) <= budgetChars + 2_000, "the request is fitted to 400k, not 1M: ${fixture.engine.size(0)}")
        assertTrue(fixture.engine.size(0) > budgetChars / 2)
    }

    @Test
    fun theUsersLimitMayBeAboveTheCeiling() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure()
        fixture.store.setManualContextLimit("p1", "primary-model", 1_000_000)

        fixture.router.stream(chat(turns = 20, chars = 75_000)).toList()

        assertTrue(fixture.engine.size(0) > 1_400_000, "the whole 1.5M characters fit the user's 1M tokens")
    }

    @Test
    fun anOverflowWithANumberSavesItAndSendsTheSameModelOneSmallerRequest() = runTest {
        val fixture = Fixture(refusing(numbered(20_000)))
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(2, fixture.engine.requestHistory.size)
        assertEquals(listOf("primary.test", "primary.test"), fixture.engine.requestHistory.map { it.url.host })
        // Each request is its own call: it is announced, so the runner records one usage for it.
        assertEquals(2, chunks.count { it is LlmChunk.Routed })
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", 20_000, saved = true), chunks.limitLearned())
        assertEquals(20_000, fixture.primary().learnedContextLimit)
        assertEquals(20_000, fixture.primary().contextWindow.tokens)
        assertTrue(fixture.engine.size(1) < fixture.engine.size(0))
        assertTrue(fixture.engine.size(1) <= ContextBudget.requestChars(20_000) + 2_000)
        // The order a collector sees: the refused call, the news about the limit, then the retry.
        val kinds = chunks.map { it::class.simpleName }
        assertTrue(kinds.indexOf("Routed") < kinds.indexOf("LimitLearned") && kinds.indexOf("LimitLearned") < kinds.lastIndexOf("Routed"))
    }

    @Test
    fun theNextTaskNeedsOneAttemptAfterALimitWasLearned() = runTest {
        val fixture = Fixture(refusing(numbered(20_000)))
        fixture.configure()
        fixture.router.stream(fiftyThousandTokens).toList()
        val before = fixture.engine.requestHistory.size

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(before + 1, fixture.engine.requestHistory.size)
        assertTrue(chunks.none { it is LlmChunk.LimitLearned })
    }

    @Test
    fun anOverflowWithoutANumberOnAModelWithNoKnownLimitSavesHalfTheRefusedSize() = runTest {
        val fixture = Fixture(refusing(unnumbered))
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        val learned = chunks.limitLearned()
        // A request of about 50k tokens fits at least 58k tokens, so half is about 29k, and never 200k.
        assertTrue(learned.tokens in 28_000..31_000, "${learned.tokens}")
        assertTrue(learned.saved)
        assertNull(learned.userLimit)
        assertEquals(learned.tokens, fixture.primary().learnedContextLimit)
        assertEquals(2, fixture.engine.requestHistory.size)
    }

    @Test
    fun theFloorOfHalvingIs8192() = runTest {
        val fixture = Fixture(refusing(unnumbered, chars = 100))
        fixture.configure()

        val chunks = fixture.router.stream(chat(turns = 1, chars = 400)).toList()

        // The request is tiny, so half of it is under the floor; the retry would not be smaller, so it is not sent.
        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(null)), chunks.last())
        assertEquals(8_192, chunks.limitLearned().tokens)
        assertEquals(8_192, fixture.primary().learnedContextLimit)
        assertEquals(1, fixture.engine.requestHistory.size)
    }

    @Test
    fun aKnownLimitWithNoNumberHalvesTheRequestForThisTaskOnly() = runTest {
        val fixture = Fixture(refusing(unnumbered))
        fixture.configure()
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        val learned = chunks.limitLearned()
        assertFalse(learned.saved)
        assertTrue(learned.tokens in 28_000..31_000, "${learned.tokens}")
        assertNull(fixture.primary().learnedContextLimit)
        assertEquals(200_000, fixture.primary().contextWindow.tokens)
    }

    @Test
    fun aNumberTheRequestAlreadyFitsIsToldAndSavedApartFromTheSizeOfTheRetry() = runTest {
        val fixture = Fixture(refusing(numbered(150_000)))
        fixture.configure()
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        // About 58k tokens would fit the 150k the provider named, so the estimate was wrong, not the limit.
        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(150_000, fixture.primary().learnedContextLimit)
        val learned = chunks.filterIsInstance<LlmChunk.LimitLearned>()
        assertEquals(2, learned.size)
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", 150_000, saved = true), learned[0])
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", learned[1].tokens, saved = false), learned[1])
        assertTrue(learned[1].tokens in 28_000..31_000, "${learned[1].tokens}")
    }

    @Test
    fun aNumberTheRequestAlreadyFitsKeepsTheUsersLimitInItsOwnNote() = runTest {
        val fixture = Fixture(refusing(numbered(150_000)))
        fixture.configure()
        fixture.store.setManualContextLimit("p1", "primary-model", 500_000)

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        val learned = chunks.filterIsInstance<LlmChunk.LimitLearned>()
        assertEquals(2, learned.size)
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", 150_000, saved = false, userLimit = 500_000), learned[0])
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", learned[1].tokens, saved = false), learned[1])
        assertTrue(learned[1].tokens in 28_000..31_000, "${learned[1].tokens}")
        assertEquals(ModelProfile("p1", "primary-model", manualContextLimit = 500_000), fixture.primary())
    }

    @Test
    fun aNumberAtOrAboveTheLimitOnAnUnknownModelNeverSavesHalf() = runTest {
        val fixture = Fixture(refusing(numbered(500_000)))
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        val learned = chunks.limitLearned()
        assertFalse(learned.saved)
        assertTrue(learned.tokens in 28_000..31_000, "${learned.tokens}")
        assertNull(fixture.primary().learnedContextLimit)
    }

    @Test
    fun aNumberAboveTheLimitInUseIsNotALimitToLearn() = runTest {
        val fixture = Fixture(refusing(numbered(300_000)))
        fixture.configure()
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertNull(fixture.primary().learnedContextLimit)
        assertFalse(chunks.limitLearned().saved)
    }

    @Test
    fun theUsersLimitIsNeverChangedAndTheNumberHoldsForThisTaskOnly() = runTest {
        val fixture = Fixture(refusing(numbered(20_000)))
        fixture.configure()
        fixture.store.setManualContextLimit("p1", "primary-model", 500_000)

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(LlmChunk.LimitLearned("p1", "primary-model", 20_000, saved = false, userLimit = 500_000), chunks.limitLearned())
        assertEquals(ModelProfile("p1", "primary-model", manualContextLimit = 500_000), fixture.primary())
        assertEquals(2, fixture.engine.requestHistory.size)
    }

    @Test
    fun theUsersLimitWithNoNumberHalvesForThisTaskWithoutANote() = runTest {
        val fixture = Fixture(refusing(unnumbered))
        fixture.configure()
        fixture.store.setManualContextLimit("p1", "primary-model", 500_000)

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        val learned = chunks.limitLearned()
        assertFalse(learned.saved)
        assertNull(learned.userLimit)
        assertEquals(500_000, fixture.primary().manualContextLimit)
        assertNull(fixture.primary().learnedContextLimit)
    }

    @Test
    fun aTaskSizeLowersTheNextRequestToThatModelOnly() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure("https://second.test/v1" to "second-model")
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))
        val sizes = mapOf(ModelRef("p1", "primary-model") to 9_000)

        fixture.router.stream(fiftyThousandTokens.copy(taskLimits = sizes)).toList()

        // A window of 9,000 tokens leaves about 27,000 characters of the 200,000 the chat holds.
        assertTrue(fixture.engine.size(0) < 40_000, "${fixture.engine.size(0)}")
        // Another model of the same task is not shrunk by it.
        val other = fixture.router.stream(fiftyThousandTokens.copy(taskLimits = mapOf(ModelRef("p2", "second-model") to 9_000))).toList()
        assertEquals(LlmChunk.Done(), other.last())
        assertTrue(fixture.engine.size(1) > 150_000, "${fixture.engine.size(1)}")
    }

    @Test
    fun anOverflowAfterOutputStartedSavesTheNumberAndDoesNotRetry() = runTest {
        val frames = sse(
            """data: {"choices":[{"delta":{"content":"par"}}]}""",
            """data: {"error":{"message":"maximum context length is 20000 tokens. However, you requested 99999 tokens"}}""",
        )
        val fixture = Fixture(MockEngine { respond(frames) })
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(1, fixture.engine.requestHistory.size)
        assertTrue(LlmChunk.TextDelta("par") in chunks)
        assertEquals(20_000, fixture.primary().learnedContextLimit)
        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(20_000)), chunks.last())
        assertEquals(1, chunks.count { it is LlmChunk.Routed })
    }

    @Test
    fun aRetryThatCannotBeSmallerIsNotSent() = runTest {
        val fixture = Fixture(refusing(unnumbered, chars = 10_000))
        fixture.configure()
        // One irreducible message: nothing older to leave out.
        val chunks = fixture.router.stream(chat(turns = 0, chars = 0, current = "y".repeat(100_000))).toList()

        assertEquals(1, fixture.engine.requestHistory.size)
        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(null)), chunks.last())
        assertTrue(fixture.primary().learnedContextLimit != null)
    }

    @Test
    fun aSecondRefusalFailsTheTaskAsTooLongAndStillLearnsItsNumber() = runTest {
        var calls = 0
        val fixture = Fixture(MockEngine {
            calls++
            respond(if (calls == 1) unnumbered else numbered(12_000), HttpStatusCode.BadRequest)
        })
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(2, fixture.engine.requestHistory.size)
        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(12_000)), chunks.last())
        assertEquals(12_000, fixture.primary().learnedContextLimit)
    }

    @Test
    fun noCallLeftForTheRetryKeepsTheLimitAndAsksForTheBestAnswer() = runTest {
        val fixture = Fixture(refusing(numbered(20_000)))
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens.copy(maxAttempts = 1)).toList()

        assertEquals(1, fixture.engine.requestHistory.size)
        assertEquals(20_000, fixture.primary().learnedContextLimit)
        assertEquals(LlmChunk.Failed(LlmError.BudgetExhausted), chunks.last())
        assertTrue(chunks.any { it is LlmChunk.LimitLearned })
    }

    @Test
    fun anOverflowNeverBlocksAProviderOrMovesTheReplyToAnother() = runTest {
        val fixture = Fixture(MockEngine { respond(unnumbered, HttpStatusCode.BadRequest) })
        fixture.configure("https://second.test/v1" to "second-model")

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(LlmChunk.Failed(LlmError.ContextOverflow(null)), chunks.last())
        assertEquals(listOf("primary.test", "primary.test"), fixture.engine.requestHistory.map { it.url.host })
        assertTrue(fixture.router.state.value.providerBlocks.isEmpty())
    }

    @Test
    fun aRateLimitThatLooksLikeSizeLearnsNothing() = runTest {
        val perMinute = """{"error":{"message":"Request too large on tokens per minute (TPM): Limit 6000, Requested 9000"}}"""
        val fixture = Fixture(MockEngine { respond(perMinute, HttpStatusCode.PayloadTooLarge) })
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertTrue(chunks.none { it is LlmChunk.LimitLearned })
        assertNull(fixture.primary().learnedContextLimit)
    }

    @Test
    fun aConnectionChangedDuringTheRequestSavesNothing() = runTest {
        lateinit var fixture: Fixture
        var calls = 0
        fixture = Fixture(MockEngine {
            if (++calls == 1) {
                fixture.admin.save(draft(url = "https://moved.test/v1", id = "p1", key = "rotated", model = "primary-model"))
                respond(numbered(20_000), HttpStatusCode.BadRequest)
            } else {
                respond(okStream)
            }
        })
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertFalse(chunks.limitLearned().saved)
        assertNull(fixture.primary().learnedContextLimit)
    }

    @Test
    fun aLimitSetByTheUserDuringTheRequestIsNotTouched() = runTest {
        lateinit var fixture: Fixture
        var calls = 0
        fixture = Fixture(MockEngine {
            if (++calls == 1) {
                fixture.store.setManualContextLimit("p1", "primary-model", 80_000)
                respond(numbered(20_000), HttpStatusCode.BadRequest)
            } else {
                respond(okStream)
            }
        })
        fixture.configure()

        val chunks = fixture.router.stream(fiftyThousandTokens).toList()

        assertFalse(chunks.limitLearned().saved)
        assertEquals(80_000, fixture.primary().manualContextLimit)
        assertNull(fixture.primary().learnedContextLimit)
    }

    @Test
    fun aModelTooSmallForTheTaskIsSkippedAndTheNextOneGetsItsOwnRequest() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure("https://second.test/v1" to "second-model")
        fixture.store.setManualContextLimit("p1", "primary-model", 2_048)
        fixture.store.updateModelMetadata(ModelProfile("p2", "second-model", contextLimit = 200_000))

        // Older turns can be left out, but the running task cannot: about 7,500 tokens of it do not fit 2,048.
        val chunks = fixture.router.stream(chat(turns = 3, chars = 1_000, current = "z".repeat(30_000))).toList()

        assertEquals(listOf("second.test"), fixture.engine.requestHistory.map { it.url.host })
        val routed = chunks.filterIsInstance<LlmChunk.Routed>().single()
        assertEquals(ProviderSwitchReason.CONTEXT_LIMIT, routed.providerSwitch?.reason)
        assertTrue(fixture.router.state.value.providerBlocks.isEmpty())
    }

    @Test
    fun mainAndBackupWithDifferentLimitsEachGetTheirOwnSize() = runTest {
        val fixture = Fixture(MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("", HttpStatusCode.TooManyRequests) else respond(okStream)
        })
        fixture.configure("https://second.test/v1" to "second-model")
        fixture.store.updateModelMetadata(ModelProfile("p1", "primary-model", contextLimit = 200_000))
        fixture.store.updateModelMetadata(ModelProfile("p2", "second-model", contextLimit = 9_000))

        fixture.router.stream(fiftyThousandTokens).toList()

        assertEquals(listOf("primary.test", "second.test"), fixture.engine.requestHistory.map { it.url.host })
        assertTrue(fixture.engine.size(0) > 150_000, "${fixture.engine.size(0)}")
        assertTrue(fixture.engine.size(1) <= 9_000 * 16 / 5 + 2_000, "${fixture.engine.size(1)}")
    }

    @Test
    fun noModelFittingTheTaskFailsWithoutAnAttempt() = runTest {
        val fixture = Fixture(MockEngine { respond(okStream) })
        fixture.configure("https://second.test/v1" to "second-model")
        fixture.store.setManualContextLimit("p1", "primary-model", 1_024)
        fixture.store.setManualContextLimit("p2", "second-model", 1_024)

        val chunks = fixture.router.stream(chat(turns = 0, chars = 0, current = "z".repeat(20_000))).toList()

        assertEquals(listOf<LlmChunk>(LlmChunk.Failed(LlmError.ContextLimitExceeded)), chunks)
        assertTrue(fixture.engine.requestHistory.isEmpty())
        assertIs<LlmError.ContextLimitExceeded>(assertIs<LlmChunk.Failed>(chunks.single()).error)
    }
}
