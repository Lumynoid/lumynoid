package dev.lusalhi.lumynoid.app

import androidx.compose.animation.AnimatedContent
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderPreset
import dev.lusalhi.lumynoid.core.ProviderPresets

/** The four first-run screens, in order: Welcome, then the three numbered steps. */
internal enum class OnboardingStep { WELCOME, THEME, CHOOSE, KEY }

/** The step Back returns to; null on the first screen, where Back leaves the app. */
internal fun OnboardingStep.previous(): OnboardingStep? = when (this) {
    OnboardingStep.WELCOME -> null
    OnboardingStep.THEME -> OnboardingStep.WELCOME
    OnboardingStep.CHOOSE -> OnboardingStep.THEME
    OnboardingStep.KEY -> OnboardingStep.CHOOSE
}

/** Continuing from the provider list (a preset or the custom URL) always lands on the key screen. */
internal fun stepAfterChoose(): OnboardingStep = OnboardingStep.KEY

/** A custom URL has no preset, so the key screen also asks for a name and a base URL. */
internal fun showsCustomFields(form: ProviderFormState): Boolean = form.presetId == null

/** A provider can fail the tiny test request and still chat fine, so a failed test offers Save anyway. */
internal fun showsSaveAnyway(form: ProviderFormState): Boolean = form.test is TestState.Failed

/** Continue needs a row: after Custom URL and Back, no preset is selected until one is tapped. */
internal fun canContinue(form: ProviderFormState): Boolean = form.presetId != null

/**
 * The form after the user picks a different provider: what was typed for the old one (name, address, key, model) is
 * dropped, so a key is never sent to another endpoint. The preset or custom choice then fills name and address.
 */
internal fun ProviderFormState.forNewChoice(): ProviderFormState =
    copy(name = "", baseUrl = "", apiKey = "", model = "", keySaved = false, showMissing = false)

/** While the connection is being tested and saved, the provider cannot be switched: Back waits. */
internal fun backLocked(form: ProviderFormState): Boolean = form.busy || form.test == TestState.Running

/** The one-line description under a preset's name; null for an id that has none. */
@StringRes
internal fun presetDescriptionRes(presetId: String): Int? = when (presetId) {
    "openrouter" -> R.string.onboarding_preset_openrouter
    "groq" -> R.string.onboarding_preset_groq
    "gemini" -> R.string.onboarding_preset_gemini
    "openai" -> R.string.onboarding_preset_openai
    "anthropic" -> R.string.onboarding_preset_anthropic
    else -> null
}

/**
 * First run only: welcome, choose a look, choose a provider, enter the key. It drives the existing
 * [ProvidersViewModel] form, connection test and save, so it ends the same way the old single form did.
 */
@Composable
internal fun FirstRunFlow(
    state: ProvidersState,
    viewModel: ProvidersViewModel,
    onFirstRunDone: () -> Unit,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
) {
    // Before the early return, so the step is restored even if the form is briefly missing after a recreate.
    var step by rememberSaveable { mutableStateOf(OnboardingStep.WELCOME) }
    val form = state.form ?: return
    val locked = backLocked(form)
    // While locked the handler still consumes Back, so it neither changes step nor leaves the app.
    BackHandler(enabled = step.previous() != null) { if (!locked) step.previous()?.let { step = it } }

    AnimatedContent(
        targetState = step,
        transitionSpec = { depthTransition(initialState.ordinal, targetState.ordinal) },
        label = "onboarding-step",
    ) { target ->
        when (target) {
            OnboardingStep.WELCOME -> WelcomeScreen(onStart = { step = OnboardingStep.THEME })
            OnboardingStep.THEME -> ThemeStepScreen(
                themeMode = themeMode,
                onThemeMode = onThemeMode,
                onBack = { step = OnboardingStep.WELCOME },
                onContinue = { step = OnboardingStep.CHOOSE },
            )
            OnboardingStep.CHOOSE -> ChooseProviderScreen(
                form = form,
                onBack = { step = OnboardingStep.THEME },
                onPick = { preset ->
                    // Choosing resets the model list and the test, so an unchanged choice must not call it.
                    if (preset.id != form.presetId) {
                        viewModel.edit { it.forNewChoice() }
                        viewModel.choosePreset(preset)
                    }
                },
                onCustom = {
                    if (form.presetId != null) {
                        viewModel.edit { it.forNewChoice() }
                        viewModel.choosePreset(null)
                    }
                    step = stepAfterChoose()
                },
                onContinue = { step = stepAfterChoose() },
            )
            OnboardingStep.KEY -> EnterKeyScreen(
                form = form,
                onBack = { step = OnboardingStep.CHOOSE },
                backEnabled = !locked,
                onEdit = viewModel::edit,
                onLoadModels = viewModel::loadModels,
                onConnect = { viewModel.connect(onStarted = onFirstRunDone) },
                onSaveAnyway = { viewModel.save(onFirstProviderActive = onFirstRunDone) },
            )
        }
    }
}

// ---- Shared frame -------------------------------------------------------------------------------------------

/** Page background, system-bar and keyboard insets, a scrolling body and a button area pinned at the bottom. */
@Composable
private fun OnboardingFrame(
    step: Int?,
    onBack: (() -> Unit)?,
    backEnabled: Boolean = true,
    scrollState: ScrollState = rememberScrollState(),
    bottom: @Composable () -> Unit,
    body: @Composable () -> Unit,
) {
    val colors = LumynoidTheme.colors
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        if (onBack != null && step != null) {
            Row(
                Modifier.fillMaxWidth().height(44.dp).padding(start = 13.dp, end = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LumynoidIconButton(
                    icon = R.drawable.ic_lucide_arrow_left,
                    contentDescription = stringResource(R.string.provider_back),
                    onClick = onBack,
                    iconSize = 22.dp,
                    enabled = backEnabled,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    stringResource(R.string.onboarding_step, step),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = colors.text3,
                )
            }
        } else {
            Spacer(Modifier.height(16.dp))
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scrollState).padding(horizontal = 24.dp),
        ) { body() }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { bottom() }
    }
}

@Composable
private fun ScreenTitle(title: String, body: String) {
    val colors = LumynoidTheme.colors
    Text(title, style = MaterialTheme.typography.headlineMedium, color = colors.text)
    Spacer(Modifier.height(8.dp))
    Text(body, style = SupportingStyle, color = colors.text2)
}

private val SupportingStyle: TextStyle
    @Composable get() = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp)

// ---- Welcome ------------------------------------------------------------------------------------------------

/** The first screen. Internal so a test can check that it offers no theme choice. */
@Composable
internal fun WelcomeScreen(onStart: () -> Unit) {
    val colors = LumynoidTheme.colors
    OnboardingFrame(
        step = null,
        onBack = null,
        bottom = {
            PrimaryButton(
                text = stringResource(R.string.onboarding_welcome_action),
                onClick = onStart,
                trailingIcon = R.drawable.ic_lucide_arrow_right,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            )
            Text(
                stringResource(R.string.onboarding_welcome_caption),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text3,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        AppearOnce { WelcomePreview() }
        Spacer(Modifier.height(28.dp))
        AppearOnce(delayMillis = 80) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.size(22.dp).clip(RoundedCornerShape(7.dp)).background(colors.inverse),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(painterResource(R.drawable.lumynoid_mark), contentDescription = null, modifier = Modifier.size(width = 11.dp, height = 14.dp))
                }
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        AppearOnce(delayMillis = 140) {
            Text(
                stringResource(R.string.onboarding_welcome_headline),
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontSize = 32.sp,
                    lineHeight = 38.sp,
                    letterSpacing = (-0.64).sp,
                ),
                color = colors.text,
            )
        }
        Spacer(Modifier.height(10.dp))
        AppearOnce(delayMillis = 200) {
            Text(stringResource(R.string.onboarding_welcome_body), style = MaterialTheme.typography.bodyLarge, color = colors.text2)
        }
    }
}

/** A still sample of a finished chat turn. It is decoration, so screen readers skip it. */
@Composable
private fun WelcomePreview() {
    val colors = LumynoidTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {}
            .clip(RoundedCornerShape(24.dp))
            .background(colors.fill)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Text(
                stringResource(R.string.onboarding_hero_user),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text,
                modifier = Modifier
                    .widthIn(max = 250.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.bg)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(colors.signal), contentAlignment = Alignment.Center) {
                LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 11.dp, tint = colors.onSignal)
            }
            Text(
                stringResource(R.string.onboarding_hero_done),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HeroAction(R.drawable.ic_lucide_file_plus, R.string.onboarding_hero_file_label, R.string.onboarding_hero_file_value)
            HeroAction(R.drawable.ic_lucide_calendar_clock, R.string.onboarding_hero_task_label, R.string.onboarding_hero_task_value)
        }
        Text(stringResource(R.string.onboarding_hero_closing), style = MaterialTheme.typography.bodyMedium, color = colors.text)
    }
}

@Composable
private fun HeroAction(@DrawableRes icon: Int, @StringRes label: Int, @StringRes value: Int) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.bg).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(icon, contentDescription = null, size = 13.dp, tint = colors.text2)
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp), color = colors.text2)
        Text(stringResource(value), style = LumynoidTheme.mono.copy(fontSize = 12.sp), color = colors.text3)
    }
}

// ---- Choose a look ------------------------------------------------------------------------------------------

/**
 * Step 1: System, Light and Dark as three cards in one radio group. A tap applies the mode at once, the same way
 * Settings does; Continue goes on to the provider list.
 */
@Composable
internal fun ThemeStepScreen(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
) {
    OnboardingFrame(
        step = 1,
        onBack = onBack,
        bottom = {
            PrimaryButton(
                text = stringResource(R.string.onboarding_continue),
                onClick = onContinue,
                trailingIcon = R.drawable.ic_lucide_arrow_right,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            )
        },
    ) {
        ScreenTitle(stringResource(R.string.onboarding_theme_title), stringResource(R.string.onboarding_theme_body))
        Spacer(Modifier.height(24.dp))
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (mode in ThemeMode.entries) {
                ThemeCard(mode, selected = mode == themeMode, onClick = { onThemeMode(mode) })
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** One option: the mode's preview tile, its name (System adds a detail line) and a check when it is the active one. */
@Composable
private fun ThemeCard(mode: ThemeMode, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) colors.fill else colors.bg)
            .border(1.dp, if (selected) colors.borderStrong else colors.border, shape)
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ThemePreviewTile(mode)
        Column(Modifier.weight(1f)) {
            Text(stringResource(mode.labelRes()), style = MaterialTheme.typography.titleMedium, color = colors.text)
            if (mode == ThemeMode.SYSTEM) {
                Text(stringResource(R.string.onboarding_theme_system_detail), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
        if (selected) {
            Box(Modifier.size(20.dp).clip(CircleShape).background(colors.signal), contentAlignment = Alignment.Center) {
                LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 13.dp, tint = colors.onSignal)
            }
        } else {
            Box(Modifier.size(20.dp).clip(CircleShape).border(1.5.dp, colors.borderStrong, CircleShape))
        }
    }
}

/**
 * A tiny chat drawn in the mode's own tokens, whatever the current theme; System is split, Light left and Dark
 * right. It is decoration, so screen readers skip it.
 */
@Composable
private fun ThemePreviewTile(mode: ThemeMode) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .size(width = 64.dp, height = 48.dp)
            .clearAndSetSemantics {}
            .clip(shape)
            .border(1.dp, LumynoidTheme.colors.border, shape),
    ) {
        when (mode) {
            ThemeMode.LIGHT -> MiniChat(LumynoidColors.Light)
            ThemeMode.DARK -> MiniChat(LumynoidColors.Dark)
            ThemeMode.SYSTEM -> {
                MiniChat(LumynoidColors.Light)
                MiniChat(
                    LumynoidColors.Dark,
                    Modifier.drawWithContent { clipRect(left = size.width / 2) { this@drawWithContent.drawContent() } },
                )
            }
        }
    }
}

/** A user bubble, then the agent's pink done dot with a line of text, as bars. Reads only [palette]. */
@Composable
private fun MiniChat(palette: LumynoidColors, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().background(palette.bg).padding(7.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            Modifier.align(Alignment.End).size(width = 30.dp, height = 10.dp).clip(RoundedCornerShape(5.dp))
                .background(palette.fillStrong),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(palette.signal))
            Box(Modifier.size(width = 24.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(palette.text3))
        }
        Box(Modifier.size(width = 34.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(palette.borderStrong))
    }
}

// ---- Choose provider ----------------------------------------------------------------------------------------

@Composable
private fun ChooseProviderScreen(
    form: ProviderFormState,
    onBack: () -> Unit,
    onPick: (ProviderPreset) -> Unit,
    onCustom: () -> Unit,
    onContinue: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val selected = ProviderPresets.byId(form.presetId)
    OnboardingFrame(
        step = 2,
        onBack = onBack,
        bottom = {
            PrimaryButton(
                text = if (selected != null) {
                    stringResource(R.string.onboarding_continue_with, selected.name)
                } else {
                    stringResource(R.string.onboarding_continue)
                },
                onClick = onContinue,
                enabled = canContinue(form),
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        ScreenTitle(stringResource(R.string.onboarding_choose_title), stringResource(R.string.onboarding_choose_body))
        Spacer(Modifier.height(24.dp))
        val shape = RoundedCornerShape(14.dp)
        Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.border, shape)) {
            ProviderPresets.all.forEach { preset ->
                PresetRow(preset, selected = preset.id == form.presetId, onClick = { onPick(preset) })
                HorizontalDivider(thickness = 1.dp, color = colors.border)
            }
            CustomUrlRow(onClick = onCustom)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PresetRow(preset: ProviderPreset, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) colors.fill else colors.bg)
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(colors.bg)
                .border(1.dp, colors.border, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                preset.name.take(1),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.text,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(preset.name, style = MaterialTheme.typography.titleMedium, color = colors.text)
            presetDescriptionRes(preset.id)?.let {
                Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
        Box(
            Modifier.size(20.dp).clip(CircleShape).border(
                width = if (selected) 6.dp else 1.5.dp,
                color = if (selected) colors.signal else colors.borderStrong,
                shape = CircleShape,
            ),
        )
    }
}

@Composable
private fun CustomUrlRow(onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val dashColor = colors.borderStrong
    Row(
        Modifier
            .fillMaxWidth()
            .background(colors.bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).drawBehind {
                drawRoundRect(
                    color = dashColor,
                    cornerRadius = CornerRadius(10.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
                )
            },
            contentAlignment = Alignment.Center,
        ) {
            LucideIcon(R.drawable.ic_lucide_link, contentDescription = null, size = 16.dp, tint = colors.text2)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.provider_custom), style = MaterialTheme.typography.titleMedium, color = colors.text)
            Text(stringResource(R.string.onboarding_custom_description), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        }
        LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 18.dp, tint = colors.text3)
    }
}

// ---- Enter key ----------------------------------------------------------------------------------------------

@Composable
private fun EnterKeyScreen(
    form: ProviderFormState,
    onBack: () -> Unit,
    backEnabled: Boolean,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    onLoadModels: () -> Unit,
    onConnect: () -> Unit,
    onSaveAnyway: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val preset = ProviderPresets.byId(form.presetId)
    val scroll = rememberScrollState()
    // A running or finished test appears below the fields: bring it into view.
    LaunchedEffect(form.test) {
        if (form.test != TestState.Idle) scroll.animateScrollTo(scroll.maxValue)
    }
    OnboardingFrame(
        step = 3,
        onBack = onBack,
        backEnabled = backEnabled,
        scrollState = scroll,
        bottom = {
            PrimaryButton(
                text = stringResource(R.string.provider_connect),
                onClick = onConnect,
                enabled = form.test != TestState.Running && !form.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            if (showsSaveAnyway(form)) {
                TextAction(
                    stringResource(R.string.provider_save_anyway), onSaveAnyway, Modifier.fillMaxWidth(),
                    color = if (form.busy) colors.text3 else colors.text, enabled = !form.busy,
                )
            }
        },
    ) {
        if (preset != null) {
            ScreenTitle(
                stringResource(R.string.onboarding_key_title, preset.name),
                stringResource(R.string.onboarding_key_body, preset.name),
            )
        } else {
            ScreenTitle(
                stringResource(R.string.onboarding_key_title_custom),
                stringResource(R.string.onboarding_key_body_custom),
            )
        }
        Spacer(Modifier.height(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (showsCustomFields(form)) {
                OnboardingField(
                    label = stringResource(R.string.provider_name),
                    value = form.name,
                    onValueChange = { v -> onEdit { it.copy(name = v) } },
                    mono = true,
                )
                OnboardingField(
                    label = stringResource(R.string.provider_base_url),
                    value = form.baseUrl,
                    onValueChange = { v -> onEdit { it.copy(baseUrl = v) } },
                    placeholder = stringResource(R.string.provider_base_url_hint),
                    mono = true,
                    errorText = if (form.showMissing && form.baseUrlMissing) stringResource(R.string.provider_missing_base_url) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            }
            ApiKeyField(form, onEdit)
            ModelField(form, onEdit, onLoadModels)
            TestStatusCard(form.test)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ApiKeyField(form: ProviderFormState, onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit) {
    val colors = LumynoidTheme.colors
    var visible by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OnboardingField(
            label = stringResource(R.string.provider_api_key),
            value = form.apiKey,
            onValueChange = { v -> onEdit { it.copy(apiKey = v) } },
            mono = true,
            errorText = if (form.showMissing && form.apiKeyMissing) stringResource(R.string.provider_missing_api_key) else null,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailing = {
                LumynoidIconButton(
                    icon = if (visible) R.drawable.ic_lucide_eye_off else R.drawable.ic_lucide_eye,
                    contentDescription = stringResource(if (visible) R.string.onboarding_key_hide else R.string.onboarding_key_show),
                    onClick = { visible = !visible },
                    iconSize = 18.dp,
                )
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LucideIcon(R.drawable.ic_lucide_lock, contentDescription = null, size = 12.dp, tint = colors.text2)
            Text(stringResource(R.string.onboarding_key_private), style = MaterialTheme.typography.labelSmall, color = colors.text2)
        }
        val preset = ProviderPresets.byId(form.presetId)
        Text(
            when {
                form.keySaved -> stringResource(R.string.provider_api_key_saved)
                preset != null -> stringResource(R.string.provider_key_hint, preset.name)
                else -> stringResource(R.string.provider_key_hint_custom)
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.text3,
        )
    }
}

@Composable
private fun ModelField(
    form: ProviderFormState,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    onLoadModels: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OnboardingField(
            label = stringResource(R.string.provider_model),
            value = form.model,
            onValueChange = { v -> onEdit { it.copy(model = v) } },
            placeholder = stringResource(
                if (form.kind == ProviderKind.ANTHROPIC) R.string.provider_model_hint_anthropic else R.string.provider_model_hint,
            ),
            mono = true,
            errorText = if (form.showMissing && form.modelMissing) stringResource(R.string.provider_missing_model) else null,
        )
        OnboardingModelChoices(form, onLoadModels) { id -> onEdit { it.copy(model = id) } }
    }
}

/** The same behaviour as the add/edit form's model list, in the onboarding look. */
@Composable
private fun OnboardingModelChoices(form: ProviderFormState, onLoad: () -> Unit, onPick: (String) -> Unit) {
    val colors = LumynoidTheme.colors
    when (val models = form.models) {
        ModelsState.Idle -> TextAction(stringResource(R.string.provider_load_models), onLoad, color = colors.signalText)
        is ModelsState.Loading -> CircularProgressIndicator(Modifier.size(24.dp), color = colors.signal)
        is ModelsState.Unavailable -> Column {
            Text(stringResource(R.string.provider_models_unavailable), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            TextAction(stringResource(R.string.provider_load_models_again), onLoad, color = colors.signalText)
        }
        is ModelsState.Loaded -> {
            val query = form.model.trim()
            val entries = models.catalog.entries
            val matches = entries.asSequence().map { it.id }.filter { it.contains(query, ignoreCase = true) && it != query }
                .take(MAX_SUGGESTIONS).toList()
            val canUseTools = entries.firstOrNull { it.id == query }?.supportsTools == true
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.provider_models_loaded, entries.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.text3,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (canUseTools) ToolsChip()
                }
                matches.forEach { id ->
                    Text(
                        id,
                        style = LumynoidTheme.mono,
                        color = colors.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(LumynoidShapes.commandField)
                            .clickable(role = Role.Button) { onPick(id) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolsChip() = TagChip(stringResource(R.string.onboarding_tools_chip), R.drawable.ic_lucide_wrench)

@Composable
private fun TestStatusCard(test: TestState) {
    val colors = LumynoidTheme.colors
    if (test == TestState.Idle) return
    val failed = test is TestState.Failed
    Row(
        Modifier
            .fillMaxWidth()
            .clip(LumynoidShapes.field)
            .background(if (failed) colors.errorSoft else colors.fill)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (test) {
            TestState.Idle -> Unit
            TestState.Running -> {
                CircularProgressIndicator(Modifier.size(18.dp), color = colors.signal, strokeWidth = 2.dp)
                Text(stringResource(R.string.provider_testing), style = MaterialTheme.typography.bodyMedium, color = colors.text)
            }
            TestState.Success -> {
                Box(Modifier.size(18.dp).clip(CircleShape).background(colors.signal), contentAlignment = Alignment.Center) {
                    LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 12.dp, tint = colors.onSignal)
                }
                Text(stringResource(R.string.provider_test_ok), style = MaterialTheme.typography.bodyMedium, color = colors.text)
            }
            is TestState.Failed -> Text(
                stringResource(R.string.provider_test_failed, stringResource(test.error.reasonRes())),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.error,
            )
        }
    }
}
