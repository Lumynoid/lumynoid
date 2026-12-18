package dev.lusalhi.lumynoid.app

import android.content.SharedPreferences
import dev.lusalhi.lumynoid.app.WebSearchSettings.SaveResult
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class WebSearchSettingsTest {
    @Test
    fun `reload selects the committed slot and blank input keeps it`() = runBlocking {
        val preferences = TestPreferences()
        val secrets = TestSecrets()
        val config = WebSearchConfig(
            searxEnabled = true, searxEndpoint = "https://search.example/search", braveEnabled = true,
            primary = WebSearchChoice.TAVILY,
        )
        val settings = WebSearchSettings(preferences.shared, secrets)

        assertEquals(SaveResult.SAVED, settings.save(config, "\t fixture-first \n"))
        val reloaded = WebSearchSettings(preferences.reopen().shared, secrets)
        assertEquals(config, reloaded.config())
        assertEquals("fixture-first", reloaded.braveKey())

        val disabled = config.copy(braveEnabled = false)
        assertEquals(SaveResult.SAVED, settings.save(disabled, " \t\n"))
        val disabledReload = WebSearchSettings(preferences.reopen().shared, secrets)
        assertEquals(disabled, disabledReload.config())
        assertEquals("fixture-first", disabledReload.braveKey())
        assertEquals(1, secrets.writes)
    }

    @Test
    fun `unsendable keys cause no preferences or secret writes`() = runBlocking {
        val preferences = TestPreferences()
        val secrets = TestSecrets()
        val settings = WebSearchSettings(preferences.shared, secrets)
        val initial = WebSearchConfig(braveEnabled = true)
        assertEquals(SaveResult.SAVED, settings.save(initial, "fixture-first"))

        for (key in listOf("fixture key", "fixture\nkey", "fixturé", "fixture\u007fkey")) {
            assertEquals(SaveResult.INVALID_KEY, settings.save(WebSearchConfig(), key))
        }
        assertEquals(1, preferences.commits)
        assertEquals(1, secrets.writes)
        assertEquals(initial, settings.config())
        assertEquals("fixture-first", settings.braveKey())
    }

    @Test
    fun `failed commit retains the prior route and key on both cached and disk reload`() = runBlocking {
        val preferences = TestPreferences()
        val secrets = TestSecrets()
        val before = WebSearchConfig(braveEnabled = true)
        val after = before.copy(searxEnabled = true, searxEndpoint = "https://search.example/search", braveEnabled = false)
        val settings = WebSearchSettings(preferences.shared, secrets)
        assertEquals(SaveResult.SAVED, settings.save(before, "fixture-first"))

        val reloaded = WebSearchSettings(preferences.shared, secrets)
        preferences.rejectCommits = true
        assertEquals(SaveResult.FAILED, reloaded.save(after, "fixture-failed"))
        for (instance in listOf(
            reloaded,
            WebSearchSettings(preferences.shared, secrets),
            WebSearchSettings(preferences.reopen().shared, secrets),
        )) {
            assertEquals(before, instance.config())
            assertEquals("fixture-first", instance.braveKey())
        }

        preferences.rejectCommits = false
        assertEquals(SaveResult.SAVED, reloaded.save(after, "fixture-next"))
        assertEquals(SaveResult.SAVED, reloaded.save(after, "fixture-last"))
        val recovered = WebSearchSettings(preferences.reopen().shared, secrets)
        assertEquals(after, recovered.config())
        assertEquals("fixture-last", recovered.braveKey())
        assertEquals(2, secrets.slots.size)
    }

    private class TestSecrets : SecretPort {
        val slots = mutableMapOf<SecretRef, String>()
        var writes = 0
            private set

        override suspend fun put(ref: SecretRef, secret: String) {
            writes++
            slots[ref] = secret
        }

        override suspend fun get(ref: SecretRef): String? = slots[ref]

        override suspend fun delete(ref: SecretRef) {
            slots.remove(ref)
        }
    }

    private class TestPreferences(private var disk: Map<String, Any?> = emptyMap()) {
        private val memory = disk.toMutableMap()
        var rejectCommits = false
        var commits = 0
            private set
        val shared = fake<SharedPreferences> { _, method, args ->
            when (method) {
                "getBoolean", "getString" -> memory.getOrDefault(args[0] as String, args[1])
                "edit" -> editor()
                else -> error("Unexpected SharedPreferences call: $method")
            }
        }

        fun reopen() = TestPreferences(disk)

        private fun editor(): SharedPreferences.Editor {
            val changes = mutableMapOf<String, Any?>()
            return fake<SharedPreferences.Editor> { proxy, method, args ->
                when (method) {
                    "putBoolean", "putString" -> {
                        changes[args[0] as String] = args[1]
                        proxy
                    }
                    "commit" -> {
                        commits++
                        // Android publishes edits in memory even when the disk write fails.
                        memory.putAll(changes)
                        if (!rejectCommits) disk = memory.toMap()
                        !rejectCommits
                    }
                    else -> error("Unexpected SharedPreferences.Editor call: $method")
                }
            }
        }

        private inline fun <reified T> fake(crossinline call: (Any, String, Array<out Any?>) -> Any?): T =
            T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
                call(proxy, method.name, args ?: emptyArray())
            })
    }
}
