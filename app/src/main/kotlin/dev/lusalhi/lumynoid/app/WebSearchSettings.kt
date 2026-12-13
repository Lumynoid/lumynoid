package dev.lusalhi.lumynoid.app

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WebSearchSettings(
    private val preferences: SharedPreferences,
    private val secrets: SecretPort,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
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
        return withContext(io) {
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
    val colors = LumynoidTheme.colors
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

    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding().imePadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.web_search_settings_title),
            backDescription = stringResource(R.string.action_log_back),
            onBack = onBack,
            backEnabled = !saving,
        )
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.web_search_settings_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text2,
            )
            PrimarySearchSelector(primary, enabled = !saving) { primary = it }
            SearchToggle(stringResource(R.string.web_search_searx_enable), searxEnabled, !saving) {
                searxEnabled = it
                error = null
            }
            val invalidEndpoint = error == WebSearchSettings.SaveResult.INVALID_ENDPOINT
            FieldWithHint(if (invalidEndpoint) null else stringResource(R.string.web_search_searx_hint)) {
                OnboardingField(
                    label = stringResource(R.string.web_search_searx_endpoint),
                    value = searxEndpoint,
                    onValueChange = {
                        searxEndpoint = it
                        error = null
                    },
                    errorText = if (invalidEndpoint) stringResource(R.string.web_search_searx_invalid) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    enabled = !saving,
                )
            }
            SearchToggle(stringResource(R.string.web_search_brave_enable), braveEnabled, !saving) { braveEnabled = it }
            val invalidKey = error == WebSearchSettings.SaveResult.INVALID_KEY
            FieldWithHint(if (invalidKey) null else stringResource(R.string.web_search_brave_key_hint)) {
                OnboardingField(
                    label = stringResource(R.string.web_search_brave_key),
                    value = braveKey,
                    onValueChange = {
                        braveKey = it
                        if (invalidKey) error = null
                    },
                    errorText = if (invalidKey) stringResource(R.string.web_search_brave_key_invalid) else null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    enabled = !saving,
                )
            }
            if (error == WebSearchSettings.SaveResult.FAILED) {
                Text(
                    stringResource(R.string.web_search_settings_save_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
            PrimaryButton(
                stringResource(R.string.web_search_settings_save),
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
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
                },
            )
        }
    }
}

/** A field with its 13 sp text-3 hint under it; a null [hint] leaves the line out, for when the field shows an error. */
@Composable
private fun FieldWithHint(hint: String?, field: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        field()
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = LumynoidTheme.colors.text3)
    }
}

@Composable
private fun PrimarySearchSelector(
    choice: WebSearchChoice,
    enabled: Boolean,
    onSelect: (WebSearchChoice) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        PickerField(
            label = stringResource(R.string.web_search_primary),
            icon = R.drawable.ic_lucide_globe,
            value = choice.label,
            onClick = { expanded = true },
            enabled = enabled,
        )
        LumynoidMenu(expanded = expanded, onDismiss = { expanded = false }) {
            for (option in WebSearchChoice.entries) {
                LumynoidMenuItem(option.label, onClick = {
                    expanded = false
                    onSelect(option)
                })
            }
        }
    }
}

@Composable
private fun SearchToggle(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) colors.text else colors.text3,
        )
        // The row carries the toggle semantics and focus; the pill only draws it.
        Box(Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false }) {
            LumynoidSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        }
    }
}
