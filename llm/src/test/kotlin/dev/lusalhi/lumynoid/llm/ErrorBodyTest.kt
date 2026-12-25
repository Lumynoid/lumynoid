package dev.lusalhi.lumynoid.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ErrorBodyTest {
    @Test
    fun aPlainBodyIsTrimmedAndItsWhitespaceCollapsed() {
        val body = ErrorBody("  prompt is\ttoo \r\n\n long  \n")
        assertNull(body.json)
        assertEquals("prompt is too long", body.text)
    }

    @Test
    fun anEmptyBodyHasNoJsonAndNoText() {
        for (raw in listOf("", " \n ")) {
            val body = ErrorBody(raw)
            assertNull(body.json)
            assertEquals("", body.text)
        }
    }

    @Test
    fun everyStringInAJsonObjectIsRead() {
        val body = ErrorBody(
            """{"error":{"message":"prompt is too long","details":[{"reason":"context limit"},"try again"]},"type":"error"}""",
        )
        assertIs<JsonObject>(body.json)
        for (value in listOf("prompt is too long", "context limit", "try again", "error")) {
            assertContains(body.text, value)
        }
    }

    @Test
    fun namesOfFieldsAreNotRead() {
        assertEquals("too long", ErrorBody("""{"error":{"message":"too long"}}""").text.trim())
    }

    @Test
    fun numbersFlagsAndNullAreLeftOut() {
        val body = ErrorBody("""{"code":400,"retry":false,"fatal":true,"param":null,"message":"too long","sizes":[8192,null]}""")
        assertNotNull(body.json)
        assertEquals("too long", body.text.trim())
    }

    @Test
    fun anEscapedLineBreakDoesNotSplitAPhrase() {
        // A raw string: the body holds a backslash and an n, as a provider sends it.
        val body = ErrorBody("""{"error":{"message":"maximum context\nlength is 8192"}}""")
        assertNotNull(body.json)
        assertContains(body.text, "context length")
    }

    @Test
    fun aJsonArrayIsReadToo() {
        val body = ErrorBody("""[{"error":{"message":"prompt is too long"}},"try again"]""")
        assertIs<JsonArray>(body.json)
        assertEquals("prompt is too long try again", body.text.trim())
    }

    @Test
    fun aBodyThatIsCutOffIsUsedAsItIs() {
        val empty = ErrorBody("""{"error": """)
        assertNull(empty.json)
        assertEquals("""{"error":""", empty.text)

        val partial = ErrorBody("""{"error":{"message":"prompt is  too long""")
        assertNull(partial.json)
        assertEquals("""{"error":{"message":"prompt is too long""", partial.text)
    }

    @Test
    fun whitespaceAroundAJsonBodyDoesNotHideIt() {
        val body = ErrorBody("\r\n  {\"error\":{\"message\":\"prompt is too long\"}} \n")
        assertIs<JsonObject>(body.json)
        assertEquals("prompt is too long", body.text.trim())
    }
}
