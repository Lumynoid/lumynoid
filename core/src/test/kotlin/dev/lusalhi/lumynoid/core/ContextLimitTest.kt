package dev.lusalhi.lumynoid.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The limit rules of AD-30 that do not need a router: where a model's limit comes from and how a request is sized. */
class ContextLimitTest {
    private fun limit(catalog: Int? = null, learned: Int? = null, manual: Int? = null) = ModelProfile(
        "p", "m", contextLimit = catalog, learnedContextLimit = learned, manualContextLimit = manual,
    ).contextWindow

    @Test
    fun aModelWithNoKnownLimitGets400k() {
        assertEquals(ContextLimit(400_000, ContextLimitSource.DEFAULT), limit())
        assertEquals(ContextLimit(400_000, ContextLimitSource.DEFAULT), limit(catalog = 0, learned = -1))
    }

    @Test
    fun theCatalogLimitCountsUnlessItIsAboveTheCeiling() {
        assertEquals(ContextLimit(8_192, ContextLimitSource.CATALOG, 8_192), limit(catalog = 8_192))
        assertEquals(ContextLimit(400_000, ContextLimitSource.CATALOG, 1_000_000), limit(catalog = 1_000_000))
    }

    @Test
    fun aLearnedLimitReplacesTheCatalogOneButNeverRaisesThePast400k() {
        assertEquals(ContextLimit(31_000, ContextLimitSource.LEARNED, 200_000), limit(catalog = 200_000, learned = 31_000))
        assertEquals(ContextLimit(400_000, ContextLimitSource.LEARNED), limit(learned = 900_000))
    }

    @Test
    fun onlyTheUsersLimitReplacesTheDefaultAndMayBeAbove400k() {
        assertEquals(ContextLimit(1_000_000, ContextLimitSource.MANUAL, 200_000), limit(catalog = 200_000, learned = 31_000, manual = 1_000_000))
        assertEquals(ContextLimit(2_048, ContextLimitSource.MANUAL), limit(manual = 2_048))
    }

    @Test
    fun theSmallestLimitARequestFitsInvertsTheFitOfTheWindowLessTheReserve() {
        val history = (0 until 10).flatMap {
            listOf(
                TaskEvent.UserMessage("u$it", "t$it", it.toLong(), Origin.User, "x".repeat(20_000)),
                TaskEvent.AssistantMessage("a$it", "t$it", it.toLong(), "answer"),
            )
        } + TaskEvent.UserMessage("now-u", "now", 99L, Origin.User, "now")
        val request = ContextAssembler.capture(history, "now")

        val fitted = assertNotNull(request.fit())
        // The estimate is what the request holds, and it is the same whatever window it was fitted to, while nothing is left out.
        assertEquals(fitted.estimatedTokens, assertNotNull(request.fit(1_000_000)).estimatedTokens)
        assertTrue(fitted.estimatedTokens in 50_000..52_000, "${fitted.estimatedTokens}")
        val smallest = ContextAssembler.smallestLimitFor(fitted.estimatedTokens)
        assertEquals(fitted.messages, assertNotNull(request.fit(smallest)).messages)
        // One token less and something older no longer fits.
        assertTrue(assertNotNull(request.fit(smallest - 1)).messages.size < fitted.messages.size)
        assertEquals(58_192, ContextAssembler.smallestLimitFor(50_000))
    }

    @Test
    fun theEstimateOfARequestFittedSmallerIsSmaller() {
        val history = (0 until 10).flatMap {
            listOf(
                TaskEvent.UserMessage("u$it", "t$it", it.toLong(), Origin.User, "x".repeat(20_000)),
                TaskEvent.AssistantMessage("a$it", "t$it", it.toLong(), "answer"),
            )
        } + TaskEvent.UserMessage("now-u", "now", 99L, Origin.User, "now")
        val request = ContextAssembler.capture(history, "now")

        assertTrue(assertNotNull(request.fit(31_000)).estimatedTokens < assertNotNull(request.fit()).estimatedTokens)
        assertNull(request.fit(100))
    }

    @Test
    fun theEstimateIsNoPartOfWhatMakesTwoRequestsEqual() {
        val first = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))
        val second = first.copy()
        assertEquals(first, second)
        assertEquals(0, second.estimatedTokens)
    }
}
