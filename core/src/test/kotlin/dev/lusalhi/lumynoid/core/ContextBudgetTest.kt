package dev.lusalhi.lumynoid.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The sizes of AD-30 and AD-31, as functions of the window alone. */
class ContextBudgetTest {
    @Test
    fun theReserveIsAQuarterOfASmallWindowAnd8192OfALargeOne() {
        assertEquals(256, ContextBudget.reserve(1_024))
        assertEquals(8_000, ContextBudget.reserve(32_000))
        assertEquals(8_192, ContextBudget.reserve(32_768))
        assertEquals(8_192, ContextBudget.reserve(400_000))
        assertEquals(391_808, ContextBudget.requestTokens(400_000))
        assertEquals(24_000, ContextBudget.requestTokens(32_000))
    }

    @Test
    fun theThresholdIsTheOneOfTheMatrix() {
        assertEquals(320_000, ContextBudget.threshold(400_000))
        assertEquals(126_272, ContextBudget.threshold(200_000))
        assertEquals(16_000, ContextBudget.threshold(32_000))
        // Never under half of the window, never over the request budget.
        for (window in listOf(1_024, 4_096, 8_192, 20_000, 64_000, 128_000, 1_000_000)) {
            val threshold = ContextBudget.threshold(window)
            assertTrue(threshold >= window / 2, "$window")
            assertTrue(threshold <= ContextBudget.requestTokens(window).coerceAtLeast(window / 2), "$window")
        }
    }

    @Test
    fun theKeptSizeTheSummaryLimitAndTheGrowthFollowTheWindow() {
        assertEquals(62_689, ContextBudget.keptTokens(400_000))
        assertEquals(3_840, ContextBudget.keptTokens(32_000))
        assertEquals(8_192, ContextBudget.summaryTokens(400_000))
        assertEquals(3_200, ContextBudget.summaryTokens(32_000))
        assertEquals(1_024, ContextBudget.summaryTokens(10_240))
        assertEquals(40_000, ContextBudget.growthBeforeNext(400_000))
    }

    @Test
    fun theSmallestWindowInvertsTheRequestBudgetForEveryEstimate() {
        for (estimate in 1..300_000) {
            val window = ContextBudget.smallestWindowFor(estimate)
            assertTrue(ContextBudget.requestTokens(window) >= estimate, "$estimate fits $window")
            assertTrue(ContextBudget.requestTokens(window - 1) < estimate, "$estimate does not fit ${window - 1}")
        }
        assertEquals(58_192, ContextBudget.smallestWindowFor(50_000))
    }

    @Test
    fun theOutputLimitIsTheCatalogsAtMost32000AndWhatTheWindowLeaves() {
        assertEquals(32_000, ContextBudget.outputLimit(64_000, 400_000, 1_000))
        assertEquals(16_000, ContextBudget.outputLimit(16_000, 400_000, 1_000))
        assertEquals(8_192, ContextBudget.outputLimit(null, 400_000, 1_000))
        assertEquals(8_192, ContextBudget.outputLimit(0, 400_000, 1_000))
        // The window leaves little: 32,000 - 24,000.
        assertEquals(8_000, ContextBudget.outputLimit(null, 32_000, 24_000))
        assertEquals(1, ContextBudget.outputLimit(null, 1_000, 5_000))
    }
}
