package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.ProviderPreset

/** Welcome is unnumbered; the other ordinals also index the six progress markers. */
internal enum class OnboardingStep {
    WELCOME, THEME, SECURITY, PERMISSIONS, SEARCH, CHOOSE, KEY;

    fun previous(): OnboardingStep? = entries.getOrNull(ordinal - 1)
    fun next(): OnboardingStep? = entries.getOrNull(ordinal + 1)
}

internal fun showsCustomFields(form: ProviderFormState): Boolean = form.presetId == null
internal fun showsSaveAnyway(form: ProviderFormState): Boolean = form.test is TestState.Failed
internal fun canContinue(form: ProviderFormState): Boolean = form.presetId != null
internal fun backLocked(form: ProviderFormState): Boolean = form.busy || form.test == TestState.Running

/** Never carry credentials, test results or the model catalog over to a different endpoint. */
internal fun ProviderFormState.forNewChoice(preset: ProviderPreset?): ProviderFormState =
    if (presetId == preset?.id) this else firstRunForm(preset)

@Composable
internal fun FirstRunFlow(
    form: ProviderFormState,
    viewModel: ProvidersViewModel,
    onFirstRunDone: () -> Unit,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    phone: ChatState,
    onRequestNotifications: () -> Unit,
    webSearchSettings: WebSearchSettings,
    /** Where setup starts: after the last provider is deleted, at the provider choice instead of the welcome screen. */
    startStep: OnboardingStep = OnboardingStep.WELCOME,
) {
    var step by rememberSaveable { mutableStateOf(startStep) }
    val locked = backLocked(form)
    BackHandler(enabled = step != OnboardingStep.WELCOME) {
        if (!locked) step.previous()?.let { step = it }
    }
    AnimatedContent(
        targetState = step,
        transitionSpec = { depthTransition(initialState.ordinal, targetState.ordinal) },
        label = "onboarding-step",
    ) { target ->
        // During a slide the outgoing step is still composed. A second tap must not skip a step.
        val back = { if (target == step && !locked) step = checkNotNull(target.previous()) }
        val forward = { if (target == step) step = checkNotNull(target.next()) }
        when (target) {
            OnboardingStep.WELCOME -> WelcomeScreen(onStart = forward)
            OnboardingStep.THEME -> ThemeStepScreen(themeMode, onThemeMode, back, forward)
            OnboardingStep.SECURITY -> SecurityStepScreen(back, forward)
            OnboardingStep.PERMISSIONS -> PhonePermissionsScreen(
                notificationsGranted = phone.notificationsGranted,
                canScheduleExactAlarms = phone.canScheduleExactAlarms,
                ignoringBatteryOptimizations = phone.ignoringBatteryOptimizations,
                onRequestNotifications = onRequestNotifications,
                onBack = back,
                onContinue = forward,
            )
            OnboardingStep.SEARCH -> SearchStepScreen(webSearchSettings, back, forward)
            OnboardingStep.CHOOSE -> {
                // Reads the form of now, not [form]: Compose sees every ::select as equal, so the rows keep the first one they got.
                fun select(preset: ProviderPreset?) {
                    val current = viewModel.state.value.form ?: return
                    if (step == target && preset?.id != current.presetId) viewModel.edit { it.forNewChoice(preset) }
                }
                ChooseProviderScreen(
                    form = form,
                    onBack = back,
                    onPick = ::select,
                    onCustom = { select(null); forward() },
                    onContinue = forward,
                )
            }
            OnboardingStep.KEY -> EnterKeyScreen(
                form = form,
                onBack = back,
                backEnabled = !locked,
                onEdit = viewModel::edit,
                onLoadModels = viewModel::loadModels,
                onConnect = { viewModel.connect(onStarted = onFirstRunDone) },
                onSaveAnyway = { viewModel.save(onFirstProviderActive = onFirstRunDone) },
            )
        }
    }
}

@Composable
internal fun OnboardingFrame(
    step: OnboardingStep,
    onBack: () -> Unit,
    action: String,
    onContinue: () -> Unit,
    caption: String? = null,
    backEnabled: Boolean = true,
    actionEnabled: Boolean = true,
    secondary: (@Composable () -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val colors = LumynoidTheme.colors
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Box(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxSize().padding(horizontal = 24.dp)) {
            StepProgress(step, onBack, backEnabled)
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(top = if (keyboard) 8.dp else 18.dp),
                content = body,
            )
            Column(
                Modifier.fillMaxWidth().padding(top = if (keyboard) 8.dp else 12.dp, bottom = if (keyboard) 8.dp else 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (caption != null && !keyboard) {
                    Text(caption, style = MaterialTheme.typography.bodySmall, color = colors.text2, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                }
                OnboardingButton(action, onContinue, actionEnabled)
                secondary?.invoke()
            }
        }
    }
}

@Composable
internal fun OnboardingButton(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    PrimaryButton(
        text, onClick, Modifier.fillMaxWidth().height(54.dp), enabled = enabled,
        trailingIcon = R.drawable.ic_lucide_arrow_right,
        labelStyle = OnboardingRowTitle,
    )
}

@Composable
private fun StepProgress(step: OnboardingStep, onBack: () -> Unit, enabled: Boolean) {
    val colors = LumynoidTheme.colors
    val count = OnboardingStep.entries.lastIndex
    Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(44.dp), contentAlignment = Alignment.Center) {
        LumynoidIconButton(
            R.drawable.ic_lucide_arrow_left, stringResource(R.string.provider_back), onBack,
            modifier = Modifier.align(Alignment.CenterStart).offset(x = (-11).dp), iconSize = 23.dp, enabled = enabled,
        )
        Row(
            Modifier.widthIn(max = 156.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (index in 1..count) {
                if (index == step.ordinal) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Image(painterResource(R.drawable.lumynoid_mark), null, Modifier.size(16.dp, 22.dp))
                    }
                } else {
                    val tint = if (index < step.ordinal) colors.signal else colors.fillStrong
                    Spacer(Modifier.weight(1f).height(4.dp).background(tint, CircleShape))
                }
            }
        }
        Text(
            stringResource(R.string.onboarding_step, step.ordinal, count),
            Modifier.align(Alignment.CenterEnd),
            style = LumynoidTheme.mono.copy(fontWeight = FontWeight.Medium), color = colors.text2,
        )
    }
}

@Composable
internal fun ScreenTitle(title: String, body: String) {
    val colors = LumynoidTheme.colors
    Text(
        title, Modifier.semantics { heading() }, color = colors.text,
        style = MaterialTheme.typography.headlineLarge.copy(fontSize = 31.sp, letterSpacing = (-1.18).sp),
    )
    Spacer(Modifier.height(8.dp))
    Text(body, style = SupportingStyle, color = colors.text2)
}

internal val SupportingStyle: TextStyle
    @Composable get() = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = (-0.1).sp)

internal val OnboardingRowTitle: TextStyle
    @Composable get() = MaterialTheme.typography.titleLarge.copy(fontSize = 16.sp, letterSpacing = (-0.32).sp)

@Composable
internal fun SelectionIndicator(selected: Boolean) {
    val colors = LumynoidTheme.colors
    if (selected) {
        Box(Modifier.size(21.dp).background(colors.signal, CircleShape), contentAlignment = Alignment.Center) {
            LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 14.dp, tint = colors.onSignal)
        }
    } else {
        Spacer(Modifier.size(21.dp).border(1.dp, colors.borderStrong, CircleShape))
    }
}
