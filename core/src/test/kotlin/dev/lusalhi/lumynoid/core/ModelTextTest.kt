package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModelTextTest {
    /** One character to a reader, two in a Kotlin string: a high surrogate and a low one. */
    private val emoji = "\uD83D\uDE00"

    @Test
    fun aJsonStringGivesItsText() {
        assertEquals("notes.md", JsonPrimitive("notes.md").stringOrNull())
        assertEquals("", JsonPrimitive("").stringOrNull())
        // Text that looks like another kind of value is still text.
        assertEquals("12", JsonPrimitive("12").stringOrNull())
        assertEquals("null", JsonPrimitive("null").stringOrNull())
    }

    @Test
    fun anythingButAJsonStringGivesNull() {
        assertNull(JsonPrimitive(12).stringOrNull())
        assertNull(JsonPrimitive(true).stringOrNull())
        assertNull(JsonNull.stringOrNull())
        assertNull(buildJsonObject { put("path", JsonPrimitive("notes.md")) }.stringOrNull())
        assertNull(buildJsonArray { add(JsonPrimitive("notes.md")) }.stringOrNull())
        val missing: JsonElement? = null
        assertNull(missing.stringOrNull())
    }

    @Test
    fun validTextGivesItsUtf8Bytes() {
        assertContentEquals(byteArrayOf(), "".utf8OrNull())
        assertContentEquals(byteArrayOf(0x68, 0x69), "hi".utf8OrNull())
        assertContentEquals(byteArrayOf(0xC3.toByte(), 0xA9.toByte()), "\u00E9".utf8OrNull())
        assertContentEquals(
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x98.toByte(), 0x80.toByte()),
            emoji.utf8OrNull(),
        )
    }

    @Test
    fun aSurrogateWithoutItsPartnerIsNotValidText() {
        assertNull("\uD83D".utf8OrNull())
        assertNull("\uDE00".utf8OrNull())
        assertNull("before \uD83D after".utf8OrNull())
    }

    @Test
    fun textWithinTheLimitIsUnchanged() {
        assertEquals("", "".cutChars(5))
        assertEquals("note", "note".cutChars(5))
        assertEquals("notes", "notes".cutChars(5))
        assertEquals(emoji, emoji.cutChars(2))
    }

    @Test
    fun longTextIsCutToTheLimit() {
        assertEquals("notes", "notes.md".cutChars(5))
        assertEquals("n", "notes.md".cutChars(1))
    }

    @Test
    fun aCutNeverKeepsHalfOfASurrogatePair() {
        assertEquals("ab", "ab${emoji}cd".cutChars(3))
        assertEquals("ab$emoji", "ab${emoji}cd".cutChars(4))
        assertEquals(emoji, "$emoji$emoji".cutChars(3))
        assertEquals("", emoji.cutChars(1))
    }

    @Test
    fun aLimitOfZeroOrLessLeavesNothing() {
        assertEquals("", "notes".cutChars(0))
        assertEquals("", "notes".cutChars(-1))
        assertEquals("", emoji.cutChars(0))
        assertEquals("", "".cutChars(-1))
    }

    @Test
    fun aCountHasThousandsSeparators() {
        assertEquals("0", countText(0))
        assertEquals("999", countText(999))
        assertEquals("1,000", countText(1_000))
        assertEquals("1,234,567", countText(1_234_567))
        assertEquals("-1", countText(-1))
        assertEquals("-1,234,567", countText(-1_234_567))
    }

    @Test
    fun aCountIsTheSameInEveryLanguage() {
        val before = Locale.getDefault()
        try {
            // German groups with dots; this Arabic locale also has its own digits.
            for (locale in listOf(Locale.GERMANY, Locale.forLanguageTag("ar-EG-u-nu-arab"))) {
                Locale.setDefault(locale)
                assertEquals("1,234,567", countText(1_234_567), locale.toLanguageTag())
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
