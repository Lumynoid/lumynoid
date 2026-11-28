package dev.lusalhi.lumynoid.app

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.app.web.WebSearchSettingsSnapshot
import dev.lusalhi.lumynoid.app.web.isSendableBraveKey
import dev.lusalhi.lumynoid.app.web.searxEndpointOrNull
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WebSearchSettings(private val preferences: SharedPreferences, private val secrets: SecretPort) {
    private val lock = Mutex()
    @Volatile
    private var saved = WebSearchSettingsSnapshot(WebSearchConfig(
        searxEnabled = preferences.getBoolean(SEARX_ENABLED, false),
        searxEndpoint = preferences.getString(SEARX_ENDPOINT, "").orEmpty(),
        braveEnabled = preferences.getBoolean(BRAVE_ENABLED, false),
        primary = preferences.getString(PRIMARY, null)?.let { name ->
            WebSearchChoice.entries.firstOrNull { it.name == name }
        } ?: WebSearchChoice.AUTOMATIC,
    ))
    private var secondKeySlot = preferences.getBoolean(BRAVE_SECOND_KEY_SLOT, false)

    fun config(): WebSearchConfig = saved.config

    fun snapshot(): WebSearchSettingsSnapshot = saved

    suspend fun braveKey(): String? = lock.withLock { secrets.get(keySlot(secondKeySlot)) }

    suspend fun save(config: WebSearchConfig, newBraveKey: String): SaveResult {
        val canonical = if (!config.searxEnabled && config.searxEndpoint.isBlank()) {
            ""
        } else {
            searxEndpointOrNull(config.searxEndpoint) ?: return SaveResult.INVALID_ENDPOINT
        }
        val key = newBraveKey.trim()
        if (key.isNotEmpty() && !isSendableBraveKey(key)) return SaveResult.INVALID_KEY
        val updated = config.copy(searxEndpoint = canonical)
        return withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    val nextSlot = if (key.isEmpty()) secondKeySlot else !secondKeySlot
                    if (key.isNotEmpty()) secrets.put(keySlot(nextSlot), key)

                    var committed = false
                    try {
                        committed = commit(updated, nextSlot)
                    } finally {
                        // A failed Android commit can still publish the edit to the in-memory map.
                        // Restore it too, so a new settings instance cannot select the staged key.
                        if (!committed) commit(saved.config, secondKeySlot)
                    }
                    if (!committed) return@withLock SaveResult.FAILED
                    secondKeySlot = nextSlot
                    saved = saved.withConfig(updated)
                    SaveResult.SAVED
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SaveResult.FAILED
                }
            }
        }
    }

    private fun commit(config: WebSearchConfig, secondSlot: Boolean): Boolean =
        preferences.edit()
            .putBoolean(SEARX_ENABLED, config.searxEnabled)
            .putString(SEARX_ENDPOINT, config.searxEndpoint)
            .putBoolean(BRAVE_ENABLED, config.braveEnabled)
            .putString(PRIMARY, config.primary.name)
            .putBoolean(BRAVE_SECOND_KEY_SLOT, secondSlot)
            .commit()

    private fun keySlot(secondSlot: Boolean): SecretRef = if (secondSlot) BRAVE_KEY_SECOND else BRAVE_KEY

    enum class SaveResult { SAVED, INVALID_ENDPOINT, INVALID_KEY, FAILED }

    private companion object {
        const val PRIMARY = "primary"
        const val SEARX_ENABLED = "searx_enabled"
        const val SEARX_ENDPOINT = "searx_endpoint"
        const val BRAVE_ENABLED = "brave_enabled"
        const val BRAVE_SECOND_KEY_SLOT = "brave_second_key_slot"
        val BRAVE_KEY = SecretRef("web-search-brave")
        val BRAVE_KEY_SECOND = SecretRef("web-search-brave-second")
    }
}

@Composable
internal fun WebSearchSettingsScreen(settings: WebSearchSettings, onBack: () -> Unit) {
    val initial = remember(settings) { settings.config() }
    var primary by rememberSaveable { mutableStateOf(initial.primary) }
    var searxEnabled by rememberSaveable { mutableStateOf(initial.searxEnabled) }
    var searxEndpoint by rememberSaveable { mutableStateOf(initial.searxEndpoint) }
    var braveEnabled by rememberSaveable { mutableStateOf(initial.braveEnabled) }
    // Never put the replacement key into a saved instance state bundle.
    var braveKey by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<WebSearchSettings.SaveResult?>(null) }
    val scope = rememberCoroutineScope()
    BackHandler { if (!saving) onBack() }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.web_search_settings_title),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
            )
            TextButton(onClick = onBack, enabled = !saving) { Text(stringResource(R.string.action_log_back)) }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.web_search_settings_intro))
            PrimarySearchSelector(primary, enabled = !saving) { primary = it }
            SearchToggle(stringResource(R.string.web_search_searx_enable), searxEnabled, !saving) {
                searxEnabled = it
                error = null
            }
            val invalidEndpoint = error == WebSearchSettings.SaveResult.INVALID_ENDPOINT
            OutlinedTextField(
                value = searxEndpoint,
                onValueChange = {
                    searxEndpoint = it
                    error = null
                },
                label = { Text(stringResource(R.string.web_search_searx_endpoint)) },
                supportingText = {
                    Text(stringResource(if (invalidEndpoint) R.string.web_search_searx_invalid else R.string.web_search_searx_hint))
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                isError = invalidEndpoint,
                enabled = !saving,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            SearchToggle(stringResource(R.string.web_search_brave_enable), braveEnabled, !saving) { braveEnabled = it }
            val invalidKey = error == WebSearchSettings.SaveResult.INVALID_KEY
            OutlinedTextField(
                value = braveKey,
                onValueChange = {
                    braveKey = it
                    if (invalidKey) error = null
                },
                label = { Text(stringResource(R.string.web_search_brave_key)) },
                supportingText = {
                    Text(stringResource(if (invalidKey) R.string.web_search_brave_key_invalid else R.string.web_search_brave_key_hint))
                },
                isError = invalidKey,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                enabled = !saving,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error == WebSearchSettings.SaveResult.FAILED) {
                Text(stringResource(R.string.web_search_settings_save_failed), color = MaterialTheme.colorScheme.error)
            }
            Button(enabled = !saving, onClick = {
                saving = true
                val config = WebSearchConfig(searxEnabled, searxEndpoint, braveEnabled, primary)
                val replacement = braveKey
                scope.launch {
                    val result = settings.save(config, replacement)
                    saving = false
                    if (result == WebSearchSettings.SaveResult.SAVED) {
                        braveKey = ""
                        onBack()
                    } else {
                        error = result
                    }
                }
            }) { Text(stringResource(R.string.web_search_settings_save)) }
        }
    }
}

@Composable
private fun PrimarySearchSelector(
    choice: WebSearchChoice,
    enabled: Boolean,
    onSelect: (WebSearchChoice) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Text(stringResource(R.string.web_search_primary), style = MaterialTheme.typography.titleSmall)
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(choice.label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (option in WebSearchChoice.entries) {
                DropdownMenuItem(text = { Text(option.label) }, onClick = {
                    expanded = false
                    onSelect(option)
                })
            }
        }
    }
}

@Composable
private fun SearchToggle(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
