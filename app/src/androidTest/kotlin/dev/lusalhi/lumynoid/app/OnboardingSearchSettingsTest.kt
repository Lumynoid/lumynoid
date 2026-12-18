package dev.lusalhi.lumynoid.app

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.app.WebSearchSettings.SaveResult
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingSearchSettingsTest {
    @Test
    fun blankInputDoesNotEnableBraveWithoutUsableStoredKey() = withSettings { settings, secrets ->
        val enabled = WebSearchConfig(braveEnabled = true)
        assertEquals(SaveResult.INVALID_KEY, settings.saveOnboardingSearch(enabled, ""))
        assertFalse(settings.config().braveEnabled)

        assertEquals(SaveResult.SAVED, settings.save(WebSearchConfig(), "fixture-key"))
        secrets.keys.replaceAll { _, _ -> "invalid stored key" }
        assertEquals(SaveResult.INVALID_KEY, settings.saveOnboardingSearch(enabled, " \t"))
        assertFalse(settings.config().braveEnabled)
    }

    @Test
    fun blankInputCanEnableBraveWithUsableStoredKey() = withSettings { settings, _ ->
        assertEquals(SaveResult.SAVED, settings.save(WebSearchConfig(), "fixture-key"))

        assertEquals(SaveResult.SAVED, settings.saveOnboardingSearch(WebSearchConfig(braveEnabled = true), " \t"))
        assertEquals("fixture-key", settings.braveKey())
        assertTrue(settings.config().braveEnabled)
    }

    @Test
    fun disablingBackupsLeavesSavedCredentialsUntouchedByTheirDrafts() = withSettings { settings, _ ->
        val initial = WebSearchConfig(searxEnabled = true, searxEndpoint = "https://example.test/search", braveEnabled = true)
        assertEquals(SaveResult.SAVED, settings.save(initial, "fixture-key"))
        val draft = WebSearchConfig(searxEndpoint = "not a URL", primary = WebSearchChoice.TAVILY)

        assertEquals(SaveResult.SAVED, settings.saveOnboardingSearch(draft, "unused-key"))
        assertEquals(draft.copy(searxEndpoint = initial.searxEndpoint), settings.config())
        assertEquals("fixture-key", settings.braveKey())
    }

    private fun withSettings(test: suspend (WebSearchSettings, TestSecrets) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "onboarding-search-test-${UUID.randomUUID()}"
        try {
            val secrets = TestSecrets()
            val settings = WebSearchSettings(context.getSharedPreferences(name, Context.MODE_PRIVATE), secrets)
            runBlocking { test(settings, secrets) }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    private class TestSecrets : SecretPort {
        val keys = mutableMapOf<SecretRef, String>()

        override suspend fun put(ref: SecretRef, secret: String) {
            keys[ref] = secret
        }

        override suspend fun get(ref: SecretRef) = keys[ref]

        override suspend fun delete(ref: SecretRef) {
            keys.remove(ref)
        }
    }
}
