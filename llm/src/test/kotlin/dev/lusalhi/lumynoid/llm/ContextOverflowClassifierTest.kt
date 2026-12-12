package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmError
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ContextOverflowClassifierTest {
    private fun overflow(status: Int?, body: String) = ContextOverflowClassifier.classify(status, body)

    private fun message(text: String) = """{"error":{"message":${wireJson.encodeToString(String.serializer(), text)}}}"""

    @Test
    fun everyKnownProviderMessageIsAnOverflowWithTheMaximumOrNoNumber() {
        val cases = listOf(
            "prompt is too long: 213462 tokens > 200000 maximum" to 200000,
            "input length and max_tokens exceed context limit: 199000 + 8192 > 200000" to 200000,
            "This model's maximum context length is 8192 tokens. However, you requested 9000 tokens" to 8192,
            "input token count (1196265) exceeds the maximum number of tokens allowed (1048575)" to 1048575,
            "Prompt contains 65673 tokens and 0 draft tokens, too large for model with 32768 maximum context length" to 32768,
            "maximum prompt length is 131072 but the request contains 537812 tokens" to 131072,
            "The input (9000 tokens) is longer than the model's context length (8192 tokens)" to 8192,
            "request exceeds the available context size (4096 tokens)" to 4096,
            "Your input exceeds the context window of this model" to null,
            "Please reduce the length of the messages or completion" to null,
            "prompt too long; exceeded max context length by 500 tokens" to null,
        )
        for ((text, number) in cases) {
            assertEquals(LlmError.ContextOverflow(number), overflow(400, message(text)), text)
            // The same text as a plain body and as an error frame is recognised the same way.
            assertEquals(LlmError.ContextOverflow(number), overflow(413, text), text)
            assertEquals(LlmError.ContextOverflow(number), overflow(null, message(text)), text)
            assertEquals(LlmError.ContextOverflow(number), overflow(422, message(text)), text)
        }
    }

    @Test
    fun theCodeAloneMakesAnOverflowAndNumbersMayHaveCommas() {
        assertEquals(
            LlmError.ContextOverflow(null),
            overflow(400, """{"error":{"code":"context_length_exceeded","message":"Too long."}}"""),
        )
        assertEquals(
            LlmError.ContextOverflow(200000),
            overflow(400, message("prompt is too long: 213,462 tokens > 200,000 maximum")),
        )
    }

    @Test
    fun aNumberBelowTheSmallestLimitCountsAsNoNumber() {
        assertEquals(
            LlmError.ContextOverflow(null),
            overflow(400, message("maximum context length is 1023 tokens. However, you requested 2000 tokens")),
        )
        assertEquals(
            LlmError.ContextOverflow(1024),
            overflow(400, message("maximum context length is 1024 tokens. However, you requested 2000 tokens")),
        )
    }

    @Test
    fun aRateLimitIsNeverAnOverflowEvenWhenItTalksAboutTokens() {
        assertNull(overflow(429, message("prompt is too long: 213462 tokens > 200000 maximum")))
        assertNull(
            overflow(
                413,
                message("Request too large for model on tokens per minute (TPM): Limit 6000, Requested 9000, please reduce your message size"),
            ),
        )
        assertNull(overflow(400, """{"error":{"code":"rate_limit_exceeded","message":"Please reduce the length of the messages"}}"""))
        assertNull(overflow(400, message("Limit 6000 per minute. Please reduce the length of the messages")))
    }

    @Test
    fun aRateLimitWrittenInOtherWaysOrWithA429CodeIsNeverAnOverflow() {
        assertNull(overflow(400, message("Rate limit exceeded. Please reduce the length of the messages")))
        assertNull(overflow(400, message("rate-limit hit, please reduce the length of the messages")))
        assertNull(overflow(400, message("Rate_Limit: please reduce the length of the messages")))
        assertNull(overflow(400, message("Too many requests. Please reduce the length of the messages")))
        assertNull(overflow(null, """{"error":{"code":429,"message":"Please reduce the length of the messages"}}"""))
        assertNull(overflow(null, """{"error":{"code":"429","message":"Please reduce the length of the messages"}}"""))
        assertNull(overflow(400, """{"status":429,"error":{"message":"Please reduce the length of the messages"}}"""))
        // A 429 inside a count is a count.
        assertEquals(
            LlmError.ContextOverflow(200000),
            overflow(400, message("prompt is too long: 429 tokens > 200000 maximum")),
        )
        assertEquals(
            LlmError.ContextOverflow(null),
            overflow(400, """{"error":{"code":"context_length_exceeded","param":4290,"message":"too long: 429"}}"""),
        )
    }

    @Test
    fun otherRefusalsWithNumbersAreNotOverflows() {
        assertNull(overflow(400, message("max_tokens is too large: 32000. This model supports at most 16384 completion tokens")))
        assertNull(overflow(400, message("too many tokens")))
        assertNull(overflow(400, message("token limit exceeded")))
        assertNull(overflow(400, message("Invalid value for temperature")))
        assertNull(overflow(400, ""))
    }

    @Test
    fun nothingOfTheMessageSurvivesInTheResult() {
        val error = overflow(400, message("prompt is too long: 213462 tokens > 200000 maximum"))
        assertEquals("ContextOverflow(limitTokens=200000)", error.toString())
    }
}
