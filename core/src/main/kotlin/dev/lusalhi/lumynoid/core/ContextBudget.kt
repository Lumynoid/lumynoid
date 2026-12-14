package dev.lusalhi.lumynoid.core

/**
 * The sizes of one model window `W`, all pure functions of it (AD-30, AD-31). Sizes are estimated tokens, from the one estimator of
 * [ContextAssembler] (four characters to a token).
 */
object ContextBudget {
    /** The most output a request keeps room for: `O = min(8,192, W / 4)`. */
    const val OUTPUT_RESERVE = 8_192

    /** The output limit sent to a model whose catalog names none. */
    const val DEFAULT_OUTPUT_LIMIT = 8_192

    /** The most output a reply may ask for, whatever the catalog says. */
    const val MAX_OUTPUT_LIMIT = 32_000

    /** The room kept free for the reply, `O`. */
    fun reserve(window: Int): Int = minOf(OUTPUT_RESERVE, window / 4)

    /** The most a request holds, `W - O`. */
    fun requestTokens(window: Int): Int = window - reserve(window)

    /** [requestTokens] in characters of the estimator. */
    fun requestChars(window: Int): Long = requestTokens(window).toLong() * CHARS_PER_TOKEN

    /** What the system messages and the project notes may take together: 25 % of [window], in characters of the estimator (AD-13). */
    fun noteChars(window: Int): Long = window.toLong() * 25 / 100 * CHARS_PER_TOKEN

    /** The smallest window whose [requestTokens] holds [estimatedTokens]; the inverse of [requestTokens]. */
    fun smallestWindowFor(estimatedTokens: Int): Int {
        val estimate = estimatedTokens.coerceAtLeast(1).toLong()
        // Below a window of 32,768, `O` is a quarter of it and the request holds three quarters, rounded up.
        val small = (4 * (estimate - 1)) / 3 + 1
        val window = if (small < OUTPUT_RESERVE * 4L) small else estimate + OUTPUT_RESERVE
        return window.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Compaction starts above `max(min(0.8 W, W - O - 65,536), 0.5 W)` (AD-31). */
    fun threshold(window: Int): Int {
        val w = window.toLong()
        val limit = maxOf(minOf(w * 8 / 10, w - reserve(window) - 65_536), w / 2)
        return limit.toInt()
    }

    /** What stays word for word: the newest whole units up to 16 % of [requestTokens]. */
    fun keptTokens(window: Int): Int = (requestTokens(window).toLong() * 16 / 100).toInt()

    /** The most a summary may be: `min(O, 10 % of W)`. */
    fun summaryTokens(window: Int): Int = minOf(reserve(window), window / 10)

    /**
     * How much the context must grow after a compaction, or a failed one, before the next one starts: 10 % of `W`. After one that
     * worked this holds only while the context fits [requestTokens].
     */
    fun growthBeforeNext(window: Int): Int = window / 10

    /**
     * The output limit a request to a model with a window of [window] asks for: the catalog's (8,192 when it names none), at most
     * 32,000, and at most what the window leaves after [estimatedTokens] of context (AD-30).
     */
    fun outputLimit(catalogTokens: Int?, window: Int, estimatedTokens: Int): Int {
        val own = catalogTokens?.takeIf { it > 0 } ?: DEFAULT_OUTPUT_LIMIT
        val room = (window.toLong() - estimatedTokens).coerceAtLeast(1L)
        return minOf(own.toLong(), MAX_OUTPUT_LIMIT.toLong(), room).toInt()
    }

    internal const val CHARS_PER_TOKEN = 4
}
