package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.app.WebSearchSettings.SaveResult
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.app.web.isSendableBraveKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SearchStepScreen(settings: WebSearchSettings, onBack: () -> Unit, onContinue: () -> Unit) {
    val initial = remember(settings) { settings.config() }
    var primary by rememberSaveable(settings) { mutableStateOf(initial.primary) }
    var searxEnabled by rememberSaveable(settings) { mutableStateOf(initial.searxEnabled) }
    var braveEnabled by rememberSaveable(settings) { mutableStateOf(initial.braveEnabled) }
    // Raw drafts can contain secrets, including credentials pasted into the URL field.
    var searxEndpoint by remember(settings) { mutableStateOf(initial.searxEndpoint) }
    var braveKey by remember(settings) { mutableStateOf("") }
    var saving by remember(settings) { mutableStateOf(false) }
    var error by remember(settings) { mutableStateOf<SaveResult?>(null) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val errorTarget = remember { BringIntoViewRequester() }
    val colors = LumynoidTheme.colors

    val goBack = { if (!saving) onBack() }
    BackHandler(onBack = goBack)
    LaunchedEffect(error) {
        if (error != null) errorTarget.bringIntoView()
    }

    OnboardingFrame(
        step = OnboardingStep.SEARCH,
        onBack = goBack,
        action = if (saving) stringResource(R.string.onboarding_search_saving)
        else stringResource(R.string.onboarding_continue_with, primary.onboardingLabel()),
        caption = stringResource(R.string.onboarding_search_caption),
        backEnabled = !saving,
        actionEnabled = !saving,
        onContinue = {
            if (!saving) {
                saving = true
                error = null
                focus.clearFocus()
                keyboard?.hide()
                val draft = WebSearchConfig(searxEnabled, searxEndpoint, braveEnabled, primary)
                val replacement = braveKey
                scope.launch {
                    val result = settings.saveOnboardingSearch(draft, replacement)
                    saving = false
                    if (result == SaveResult.SAVED) {
                        braveKey = ""
                        onContinue()
                    } else {
                        error = result
                    }
                }
            }
        },
    ) {
        ScreenTitle(
            title = stringResource(R.string.onboarding_search_title),
            body = stringResource(R.string.onboarding_search_body),
        )
        Spacer(Modifier.height(20.dp))
        SearchProviderPicker(primary, enabled = !saving) {
            primary = it
            error = null
        }
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.onboarding_search_automatic_details),
            color = colors.text2,
            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = (-0.12).sp),
        )
        Spacer(Modifier.height(20.dp))
        Text(
            stringResource(R.string.onboarding_search_backups),
            modifier = Modifier.semantics { heading() },
            color = colors.text,
            style = OnboardingRowTitle.copy(fontSize = 18.sp, lineHeight = 24.sp, letterSpacing = (-0.4).sp),
        )
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.onboarding_search_backup_order), color = colors.text2, style = MaterialTheme.typography.bodyMedium)

        SearchBackupToggle(R.string.onboarding_search_searx, R.string.onboarding_search_searx_requirement, searxEnabled, !saving) {
            searxEnabled = it
            error = null
        }
        if (searxEnabled) {
            SearchBackupField(
                label = R.string.web_search_searx_endpoint,
                value = searxEndpoint,
                onValueChange = {
                    searxEndpoint = it
                    error = null
                },
                hint = R.string.web_search_searx_hint,
                error = if (error == SaveResult.INVALID_ENDPOINT) stringResource(R.string.web_search_searx_invalid) else null,
                errorTarget = errorTarget,
                enabled = !saving,
            )
        }
        HorizontalDivider(color = colors.border)
        SearchBackupToggle(R.string.onboarding_search_brave, R.string.onboarding_search_brave_requirement, braveEnabled, !saving) {
            braveEnabled = it
            error = null
        }
        if (braveEnabled) {
            SearchBackupField(
                label = R.string.web_search_brave_key,
                value = braveKey,
                onValueChange = {
                    braveKey = it
                    error = null
                },
                hint = R.string.web_search_brave_key_hint,
                error = when {
                    error != SaveResult.INVALID_KEY -> null
                    braveKey.isBlank() -> stringResource(R.string.onboarding_search_brave_required)
                    else -> stringResource(R.string.web_search_brave_key_invalid)
                },
                errorTarget = errorTarget,
                enabled = !saving,
                secret = true,
            )
        }
        Spacer(Modifier.height(8.dp))
        SearchPrivacyNote()
        if (error == SaveResult.FAILED) {
            Text(
                stringResource(R.string.web_search_settings_save_failed),
                modifier = Modifier.bringIntoViewRequester(errorTarget)
                    .padding(top = 12.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Disabled fields keep their stored values; enabling Brave with a blank field needs a usable saved key. */
internal suspend fun WebSearchSettings.saveOnboardingSearch(draft: WebSearchConfig, newBraveKey: String): SaveResult {
    val replacement = if (draft.braveEnabled) newBraveKey else ""
    if (draft.braveEnabled && replacement.isBlank()) {
        val hasUsableKey = try {
            braveKey()?.let(::isSendableBraveKey) == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return SaveResult.FAILED
        }
        if (!hasUsableKey) return SaveResult.INVALID_KEY
    }
    val updated = if (draft.searxEnabled) draft else draft.copy(searxEndpoint = config().searxEndpoint)
    return save(updated, replacement)
}

@Composable
private fun WebSearchChoice.onboardingLabel() = when (this) {
    WebSearchChoice.AUTOMATIC -> stringResource(R.string.onboarding_search_automatic)
    else -> label
}

private val SearchPickerShape = RoundedCornerShape(20.dp)
private val SearchPickerScrim = LumynoidColors.Dark.bg.let { background ->
    Brush.horizontalGradient(0.40f to background, 0.62f to background.copy(alpha = 0f))
}

@Composable
private fun SearchProviderPicker(choice: WebSearchChoice, enabled: Boolean, onSelect: (WebSearchChoice) -> Unit) {
    val dark = LumynoidColors.Dark
    val darkTheme = LumynoidTheme.isDark
    val type = MaterialTheme.typography
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.fillMaxWidth().clip(SearchPickerShape).background(dark.bg)
                .then(if (darkTheme) Modifier.border(1.dp, dark.borderStrong, SearchPickerShape) else Modifier)
                .clickable(enabled = enabled, role = Role.Button) { expanded = true },
        ) {
            Image(
                painterResource(R.drawable.onboarding_search_globe),
                contentDescription = null,
                modifier = Modifier.matchParentSize().wrapContentSize(Alignment.TopEnd, unbounded = true).size(148.dp, 126.dp),
                colorFilter = ColorFilter.tint(dark.signal),
            )
            Box(Modifier.matchParentSize().background(SearchPickerScrim))
            Column(Modifier.padding(start = 18.dp, top = 16.dp, end = 52.dp, bottom = 16.dp)) {
                Text(stringResource(R.string.web_search_primary), color = dark.text2, style = type.labelMedium)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        choice.onboardingLabel(),
                        modifier = Modifier.weight(1f, fill = false),
                        color = dark.text,
                        style = type.headlineSmall.copy(
                            fontWeight = FontWeight.SemiBold, lineHeight = 29.sp, letterSpacing = (-0.74).sp,
                        ),
                    )
                    LucideIcon(R.drawable.ic_lucide_chevron_down, contentDescription = null, size = 19.dp, tint = dark.text)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.onboarding_search_keyless),
                    color = dark.signalText,
                    style = type.bodyMedium.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
        LumynoidMenu(expanded = expanded && enabled, onDismiss = { expanded = false }) {
            for (option in WebSearchChoice.entries) {
                LumynoidMenuItem(option.onboardingLabel(), onClick = {
                    expanded = false
                    onSelect(option)
                })
            }
        }
    }
}

@Composable
private fun SearchBackupToggle(
    @StringRes title: Int,
    @StringRes requirement: Int,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = onChange).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(title),
                color = colors.text,
                style = OnboardingRowTitle.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.25).sp),
            )
            Text(stringResource(requirement), color = colors.text2, style = MaterialTheme.typography.bodySmall)
        }
        // The row owns interaction and accessibility; the nested switch only renders the track and thumb.
        Box(Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false }) {
            LumynoidSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun SearchBackupField(
    @StringRes label: Int,
    value: String,
    onValueChange: (String) -> Unit,
    @StringRes hint: Int,
    error: String?,
    errorTarget: BringIntoViewRequester,
    enabled: Boolean,
    secret: Boolean = false,
) {
    Column(
        Modifier.then(if (error != null) Modifier.bringIntoViewRequester(errorTarget) else Modifier).padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OnboardingField(
            label = stringResource(label),
            value = value,
            onValueChange = onValueChange,
            errorText = error,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri),
            visualTransformation = if (secret) MaskSearchKey else VisualTransformation.None,
            enabled = enabled,
        )
        if (error == null) {
            Text(stringResource(hint), color = LumynoidTheme.colors.text3, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val MaskSearchKey = PasswordVisualTransformation()

@Composable
private fun SearchPrivacyNote() {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().background(colors.fill, LumynoidShapes.card).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_shield_check, contentDescription = null, size = 21.dp, tint = colors.signalText)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.onboarding_search_privacy_title),
                color = colors.text,
                style = OnboardingRowTitle.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = (-0.25).sp),
            )
            Text(stringResource(R.string.onboarding_search_privacy_body), color = colors.text2, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
