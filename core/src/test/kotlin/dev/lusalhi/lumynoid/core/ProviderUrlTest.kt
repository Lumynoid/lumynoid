package dev.lusalhi.lumynoid.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProviderUrlTest {
    @Test
    fun httpsIsAcceptedAndAddedWhenTheSchemeIsMissing() {
        assertEquals("https://openrouter.ai/api/v1", normalizeProviderBaseUrl(" https://openrouter.ai/api/v1 "))
        assertEquals("https://openrouter.ai/api/v1", normalizeProviderBaseUrl("openrouter.ai/api/v1"))
        assertEquals("https://[::1]:8080/v1", normalizeProviderBaseUrl("https://[::1]:8080/v1"))
    }

    @Test
    fun httpIsAcceptedOnlyForTheHostsAndroidAllows() {
        for (local in listOf("http://localhost:11434/v1", "http://127.0.0.1:8080/v1", "HTTP://LOCALHOST:11434/v1")) {
            assertEquals(local, normalizeProviderBaseUrl(local))
        }
        for (refused in listOf(
            "http://provider.example/v1", "http://192.168.1.5:11434/v1", "http://[::1]:8080/v1",
            "http://localhost.evil.com/v1", "http://localhost@evil.com/v1",
        )) {
            assertNull(normalizeProviderBaseUrl(refused), refused)
        }
    }

    @Test
    fun anythingThatIsNotAWebAddressIsRefused() {
        for (raw in listOf("", "  ", "https://", "ftp://provider.example", "https://provider example/v1")) {
            assertNull(normalizeProviderBaseUrl(raw), raw)
        }
    }
}
