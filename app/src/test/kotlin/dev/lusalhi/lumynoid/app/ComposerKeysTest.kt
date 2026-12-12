package dev.lusalhi.lumynoid.app

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class ComposerKeysTest {
    @Test
    fun everyPromotedChatKeepsItsDraftKeyNotJustTheLastOne() {
        val promotions = mapOf("chat-a" to "draft:1", "chat-b" to "draft:2")
        assertEquals("draft:1", composerKeyFor(promotions, "chat-a", restored = "draft:2"))
        assertEquals("draft:2", composerKeyFor(promotions, "chat-b", restored = "draft:2"))
    }

    @Test
    fun aRestoredKeyServesAfterARestartAndOtherChatsUseTheirId() {
        assertEquals("draft:2", composerKeyFor(emptyMap(), "chat-b", restored = "draft:2"))
        assertEquals("chat-c", composerKeyFor(emptyMap(), "chat-c", restored = null))
    }

    @Test
    fun aPickerResultGoesOnlyToTheOpenComposerOrOneThisRunShowed() {
        assertEquals("draft:2", pickerTarget("draft:2", open = "draft:2", openedThisRun = setOf("draft:2")))
        assertEquals("draft:1", pickerTarget("draft:1", open = "draft:2", openedThisRun = setOf("draft:1", "draft:2")))
        assertEquals("chat-a", pickerTarget("chat-a", open = "chat-a", openedThisRun = emptySet()))
    }

    @Test
    fun aPickerResultForAnUnknownComposerOrNoneAttachesNothing() {
        assertNull(pickerTarget("draft:1", open = "chat-b", openedThisRun = setOf("chat-b")))
        assertNull(pickerTarget(null, open = "chat-b", openedThisRun = setOf("chat-b")))
    }
}
