package dev.lusalhi.lumynoid.app

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderPreset
import dev.lusalhi.lumynoid.core.ProviderPresets

@StringRes
internal fun presetDescriptionRes(presetId: String): Int? = when (presetId) {
    "openrouter" -> R.string.onboarding_preset_openrouter
    "groq" -> R.string.onboarding_preset_groq
    "gemini" -> R.string.onboarding_preset_gemini
    "openai" -> R.string.onboarding_preset_openai
    "anthropic" -> R.string.onboarding_preset_anthropic
    else -> null
}

@DrawableRes
private fun presetMark(presetId: String?): Int? = when (presetId) {
    "openrouter" -> R.drawable.onboarding_provider_openrouter
    "groq" -> R.drawable.onboarding_provider_groq
    "gemini" -> R.drawable.onboarding_provider_gemini
    "openai" -> R.drawable.onboarding_provider_openai
    "anthropic" -> R.drawable.onboarding_provider_anthropic
    else -> null
}

private fun keyPage(presetId: String?): String? = when (presetId) {
    "openrouter" -> "https://openrouter.ai/settings/keys"
    "groq" -> "https://console.groq.com/keys"
    "gemini" -> "https://aistudio.google.com/apikey"
    "openai" -> "https://platform.openai.com/api-keys"
    "anthropic" -> "https://platform.claude.com/keys/api-keys"
    else -> null
}

@Composable
internal fun ChooseProviderScreen(
    form: ProviderFormState,
    onBack: () -> Unit,
    onPick: (ProviderPreset) -> Unit,
    onCustom: () -> Unit,
    onContinue: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val selected = ProviderPresets.byId(form.presetId)
    val enabled = !backLocked(form)
    val shape = LumynoidShapes.card
    OnboardingFrame(
        step = OnboardingStep.CHOOSE,
        onBack = onBack,
        action = if (selected == null) stringResource(R.string.onboarding_continue)
        else stringResource(R.string.onboarding_continue_with, selected.name),
        onContinue = onContinue,
        caption = stringResource(R.string.onboarding_choose_caption),
        backEnabled = enabled,
        actionEnabled = enabled && canContinue(form),
    ) {
        ScreenTitle(stringResource(R.string.onboarding_choose_title), stringResource(R.string.onboarding_choose_body))
        Spacer(Modifier.height(24.dp))
        Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.border, shape).selectableGroup()) {
            ProviderPresets.all.forEachIndexed { index, preset ->
                if (index > 0) {
                    val touchesSelected = preset == selected || ProviderPresets.all[index - 1] == selected
                    HorizontalDivider(
                        modifier = if (touchesSelected) Modifier else Modifier.padding(start = 60.dp, end = 16.dp),
                        color = colors.border,
                    )
                }
                PresetRow(preset, selected = preset == selected, enabled = enabled, onClick = { onPick(preset) })
            }
        }
        Spacer(Modifier.height(14.dp))
        CustomUrlRow(onClick = onCustom, enabled = enabled)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PresetRow(preset: ProviderPreset, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) colors.signalSoft else colors.bg)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
            ProviderMark(preset.id, 26.dp, colors.text)
        }
        ProviderChoiceCopy(
            preset.name,
            presetDescriptionRes(preset.id)?.let { stringResource(it) },
            Modifier.weight(1f),
        )
        SelectionIndicator(selected)
    }
}

@Composable
private fun CustomUrlRow(onClick: () -> Unit, enabled: Boolean) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(LumynoidShapes.card)
            .drawWithCache {
                val width = 1.dp.toPx()
                val inset = width / 2
                val corners = CornerRadius(14.dp.toPx() - inset)
                val dash = Stroke(width, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx())))
                onDrawBehind {
                    drawRoundRect(colors.borderStrong, Offset(inset, inset), Size(size.width - width, size.height - width), corners, style = dash)
                }
            }
            .clickable(role = Role.Button, enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
            LucideIcon(R.drawable.ic_lucide_link, contentDescription = null, size = 21.dp, tint = colors.text)
        }
        ProviderChoiceCopy(
            stringResource(R.string.provider_custom),
            stringResource(R.string.onboarding_custom_description),
            Modifier.weight(1f),
        )
        LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 20.dp, tint = colors.text2)
    }
}

@Composable
private fun ProviderChoiceCopy(title: String, description: String?, modifier: Modifier) {
    val colors = LumynoidTheme.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = OnboardingRowTitle, color = colors.text)
        if (description != null) {
            Text(description, style = SupportingStyle.copy(fontSize = 13.sp, lineHeight = 18.sp), color = colors.text2)
        }
    }
}

@Composable
private fun ProviderMark(presetId: String?, size: Dp, tint: Color) {
    LucideIcon(presetMark(presetId) ?: R.drawable.ic_lucide_link, contentDescription = null, size = size, tint = tint)
}

@Composable
internal fun EnterKeyScreen(
    form: ProviderFormState,
    onBack: () -> Unit,
    backEnabled: Boolean,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    onLoadModels: () -> Unit,
    onConnect: () -> Unit,
    onSaveAnyway: () -> Unit,
) {
    val preset = ProviderPresets.byId(form.presetId)
    val enabled = !backLocked(form)
    val focus = LocalFocusManager.current
    val saving = form.busy && form.test != TestState.Running
    val custom = showsCustomFields(form)
    val baseUrlError = form.showMissing && custom && (form.baseUrlMissing || form.baseUrlInvalid)
    val apiKeyError = form.showMissing && form.apiKeyMissing
    val modelError = form.showMissing && form.modelMissing

    val missingField = remember { BringIntoViewRequester() }
    var missingFieldPlaced by remember(form.showMissing) { mutableStateOf(false) }
    val revealMissing = Modifier.bringIntoViewRequester(missingField).onPlaced { missingFieldPlaced = true }
    LaunchedEffect(missingFieldPlaced) {
        if (missingFieldPlaced) missingField.bringIntoView()
    }
    OnboardingFrame(
        step = OnboardingStep.KEY,
        onBack = onBack,
        action = stringResource(R.string.provider_connect),
        onContinue = {
            if (form.complete) focus.clearFocus()
            onConnect()
        },
        caption = if (preset == null) stringResource(R.string.onboarding_key_caption_custom)
        else stringResource(R.string.onboarding_key_caption, preset.name),
        backEnabled = backEnabled,
        actionEnabled = enabled,
        secondary = if (showsSaveAnyway(form)) {
            {
                val colors = LumynoidTheme.colors
                TextAction(
                    stringResource(R.string.provider_save_anyway),
                    onClick = {
                        if (form.complete) focus.clearFocus()
                        onSaveAnyway()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = if (enabled) colors.text else colors.text3,
                    enabled = enabled,
                    wrap = true,
                )
            }
        } else null,
    ) {
        ScreenTitle(
            title = if (preset == null) stringResource(R.string.onboarding_key_title_custom)
            else stringResource(R.string.onboarding_key_title, preset.name),
            body = stringResource(if (preset == null) R.string.onboarding_key_body_custom else R.string.onboarding_key_body),
        )
        Spacer(Modifier.height(24.dp))
        ConnectionArt(preset?.id)
        Spacer(Modifier.height(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (custom) {
                OnboardingField(
                    label = stringResource(R.string.provider_name),
                    value = form.name,
                    onValueChange = { value -> onEdit { it.copy(name = value) } },
                    enabled = enabled,
                )
                OnboardingField(
                    label = stringResource(R.string.provider_base_url),
                    value = form.baseUrl,
                    onValueChange = { value -> onEdit { it.copy(baseUrl = value) } },
                    placeholder = stringResource(R.string.provider_base_url_hint),
                    mono = true,
                    errorText = when {
                        baseUrlError && form.baseUrlMissing -> stringResource(R.string.provider_missing_base_url)
                        baseUrlError && form.baseUrlInvalid -> stringResource(R.string.provider_invalid_base_url)
                        else -> null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    enabled = enabled,
                    modifier = if (baseUrlError) revealMissing else Modifier,
                )
            }
            ApiKeyField(
                form, preset, enabled, onEdit,
                modifier = if (!baseUrlError && apiKeyError) revealMissing else Modifier,
            )
            ModelField(
                form, enabled, onEdit, onLoadModels,
                modifier = if (!baseUrlError && !apiKeyError && modelError) revealMissing else Modifier,
            )
            TestStatusCard(form.test, saving)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ApiKeyField(
    form: ProviderFormState,
    preset: ProviderPreset?,
    enabled: Boolean,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    modifier: Modifier,
) {
    val colors = LumynoidTheme.colors
    val url = keyPage(preset?.id)
    val handler = LocalUriHandler.current
    var visible by remember(preset?.id) { mutableStateOf(false) }
    var linkFailed by remember(url) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OnboardingField(
            label = stringResource(R.string.provider_api_key),
            value = form.apiKey,
            onValueChange = { value -> onEdit { it.copy(apiKey = value) } },
            placeholder = if (form.keySaved) null else stringResource(R.string.onboarding_key_placeholder),
            mono = true,
            errorText = if (form.showMissing && form.apiKeyMissing) stringResource(R.string.provider_missing_api_key) else null,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            enabled = enabled,
            trailing = {
                LumynoidIconButton(
                    icon = if (visible) R.drawable.ic_lucide_eye else R.drawable.ic_lucide_eye_off,
                    contentDescription = stringResource(if (visible) R.string.onboarding_key_hide else R.string.onboarding_key_show),
                    onClick = { visible = !visible },
                    iconSize = 19.dp,
                    enabled = enabled,
                )
            },
            modifier = modifier,
            labelAction = if (url == null) null else {
                {
                    FieldAction(
                        stringResource(R.string.onboarding_key_get), R.drawable.ic_lucide_external_link, enabled,
                        trailingIcon = true,
                        onClick = {
                            try {
                                handler.openUri(url)
                                linkFailed = false
                            } catch (_: IllegalArgumentException) {
                                linkFailed = true
                            }
                        },
                    )
                }
            },
        )
        if (linkFailed) {
            Text(
                stringResource(R.string.link_no_app), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = SupportingStyle, color = colors.error,
            )
        }
        ProviderHint(
            icon = R.drawable.ic_lucide_lock,
            text = if (preset == null) stringResource(R.string.onboarding_key_private_custom)
            else stringResource(R.string.onboarding_key_private, preset.name),
        )
        if (form.keySaved) Text(stringResource(R.string.provider_api_key_saved), style = SupportingStyle, color = colors.text2)
    }
}

@Composable
private fun ModelField(
    form: ProviderFormState,
    enabled: Boolean,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    onLoadModels: () -> Unit,
    modifier: Modifier,
) {
    val loading = form.models is ModelsState.Loading
    val colors = LumynoidTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OnboardingField(
            label = stringResource(R.string.provider_model),
            value = form.model,
            onValueChange = { value -> onEdit { it.copy(model = value) } },
            placeholder = stringResource(
                when {
                    form.presetId == "openrouter" -> R.string.onboarding_model_placeholder_openrouter
                    form.kind == ProviderKind.ANTHROPIC -> R.string.provider_model_hint_anthropic
                    else -> R.string.provider_model_hint
                },
            ),
            mono = true,
            errorText = if (form.showMissing && form.modelMissing) stringResource(R.string.provider_missing_model) else null,
            enabled = enabled,
            modifier = modifier,
            labelAction = {
                if (loading) {
                    Row(
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp).clearAndSetSemantics {}, color = colors.signal, strokeWidth = 2.dp)
                        Text(stringResource(R.string.onboarding_models_loading), style = MaterialTheme.typography.labelMedium, color = colors.text2)
                    }
                } else {
                    FieldAction(
                        stringResource(if (form.models is ModelsState.Unavailable) R.string.provider_load_models_again else R.string.onboarding_models_load),
                        R.drawable.onboarding_provider_model_list,
                        enabled,
                        onClick = onLoadModels,
                    )
                }
            },
        )
        ProviderHint(R.drawable.ic_lucide_wrench, stringResource(R.string.onboarding_model_tool_hint))
        ModelCatalog(form.models, form.model.trim(), enabled) { id -> onEdit { it.copy(model = id) } }
    }
}

@Composable
private fun FieldAction(
    label: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    trailingIcon: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val tint = if (enabled) colors.signalText else colors.text3
    Row(
        Modifier.heightIn(min = 36.dp).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = 4.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!trailingIcon) LucideIcon(icon, contentDescription = null, size = 16.dp, tint = tint)
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp, lineHeight = 20.sp), color = tint)
        if (trailingIcon) LucideIcon(icon, contentDescription = null, size = 15.dp, tint = tint)
    }
}

@Composable
private fun ProviderHint(@DrawableRes icon: Int, text: String) {
    val colors = LumynoidTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        LucideIcon(icon, contentDescription = null, modifier = Modifier.padding(top = 2.dp), size = 15.dp, tint = colors.text2)
        Text(text, Modifier.weight(1f), style = SupportingStyle.copy(fontSize = 14.sp, lineHeight = 20.sp), color = colors.text2)
    }
}

@Composable
private fun ModelCatalog(models: ModelsState, query: String, enabled: Boolean, onPick: (String) -> Unit) {
    val colors = LumynoidTheme.colors
    val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    when (models) {
        ModelsState.Idle, is ModelsState.Loading -> Unit
        is ModelsState.Unavailable -> Column(announcement, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (models.error != null) {
                Text(
                    stringResource(R.string.onboarding_models_load_failed, stringResource(models.error.reasonRes())),
                    style = MaterialTheme.typography.bodySmall, color = colors.error,
                )
            }
            Text(stringResource(R.string.provider_models_unavailable), style = MaterialTheme.typography.bodySmall, color = colors.text2)
        }
        is ModelsState.Loaded -> {
            val entries = models.catalog.entries
            val exact = remember(entries, query) { entries.firstOrNull { it.id == query } }
            val matches = remember(entries, query) {
                entries.asSequence().map { it.id }.filter { it != query && it.contains(query, ignoreCase = true) }
                    .take(MAX_SUGGESTIONS).toList()
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.provider_models_loaded, entries.size), announcement,
                    style = MaterialTheme.typography.bodySmall, color = colors.text2,
                )
                if (exact?.supportsTools == true) {
                    TagChip(stringResource(R.string.onboarding_tools_chip), R.drawable.ic_lucide_wrench)
                }
                if (matches.isNotEmpty()) {
                    val shape = LumynoidShapes.card
                    Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.border, shape)) {
                        matches.forEachIndexed { index, id ->
                            if (index > 0) HorizontalDivider(color = colors.border)
                            Text(
                                id,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clickable(enabled = enabled, role = Role.Button) { onPick(id) }
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                style = LumynoidTheme.mono,
                                color = if (enabled) colors.text else colors.text3,
                            )
                        }
                    }
                } else if (exact == null) {
                    Text(stringResource(R.string.onboarding_models_no_matches), style = MaterialTheme.typography.bodySmall, color = colors.text2)
                }
            }
        }
    }
}

@Composable
private fun TestStatusCard(test: TestState, saving: Boolean) {
    val colors = LumynoidTheme.colors
    val failed = !saving && test is TestState.Failed
    val text = if (saving) stringResource(R.string.onboarding_provider_saving) else when (test) {
        TestState.Idle -> return
        TestState.Running -> stringResource(R.string.provider_testing)
        TestState.Success -> stringResource(R.string.provider_test_ok)
        is TestState.Failed -> stringResource(R.string.provider_test_failed, stringResource(test.error.reasonRes()))
    }
    val requester = remember { BringIntoViewRequester() }
    var laidOut by remember(text) { mutableStateOf(false) }
    LaunchedEffect(laidOut, text) {
        if (laidOut) requester.bringIntoView()
    }
    Row(
        Modifier.fillMaxWidth().bringIntoViewRequester(requester).onPlaced { laidOut = true }
            .clip(LumynoidShapes.card)
            .background(if (failed) colors.errorSoft else colors.fill)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            saving || test == TestState.Running -> CircularProgressIndicator(
                Modifier.size(18.dp).clearAndSetSemantics {}, color = colors.signal, strokeWidth = 2.dp,
            )
            test == TestState.Success -> Box(
                Modifier.size(18.dp).background(colors.signal, CircleShape), contentAlignment = Alignment.Center,
            ) {
                LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 12.dp, tint = colors.onSignal)
            }
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = if (failed) colors.error else colors.text)
    }
}

@Composable
private fun ConnectionArt(presetId: String?) {
    val dark = LumynoidColors.Dark
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(126.dp).clip(RoundedCornerShape(20.dp))
            .background(dark.bg).connectionOrbits(dark.signal).clearAndSetSemantics {},
    ) {
        val endpointInset = (maxWidth * (62f / 342f) - 30.dp).coerceAtLeast(0.dp)
        Row(
            Modifier.fillMaxSize().padding(horizontal = endpointInset),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ConnectionEndpoint(dark) {
                Image(painterResource(R.drawable.lumynoid_mark), contentDescription = null, modifier = Modifier.size(28.dp, 38.dp))
            }
            Box(Modifier.size(38.dp).background(dark.signal, CircleShape), contentAlignment = Alignment.Center) {
                LucideIcon(R.drawable.ic_lucide_key_round, contentDescription = null, size = 19.dp, tint = dark.onSignal)
            }
            ConnectionEndpoint(dark) { ProviderMark(presetId, 31.dp, dark.text) }
        }
    }
}

@Composable
private fun ConnectionEndpoint(colors: LumynoidColors, mark: @Composable () -> Unit) {
    Box(
        Modifier.size(60.dp).background(colors.fill, CircleShape).border(1.dp, colors.borderStrong, CircleShape),
        contentAlignment = Alignment.Center,
    ) { mark() }
}

private fun Modifier.connectionOrbits(signal: Color): Modifier = drawWithCache {
    val orbitColor = signal.copy(alpha = 0.21f)
    val orbit = Stroke(1f)
    val dashedOrbit = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 5f)))
    val curves = PathParser().parsePathString("M86 62Q128 16 171 62T256 62 M86 64Q128 110 171 64T256 64").toPath()
    val curveStroke = Stroke(1.25f)
    val dashedLine = PathEffect.dashPathEffect(floatArrayOf(3f, 4f))
    onDrawBehind {
        scale(size.width / 342f, size.height / 126f, pivot = Offset.Zero) {
            drawEndpointOrbits(orbitColor, Offset(62f, 63f), orbit, dashedOrbit)
            drawEndpointOrbits(orbitColor, Offset(280f, 63f), orbit, dashedOrbit)
            drawPath(curves, signal.copy(alpha = 0.4f), style = curveStroke)
            drawLine(signal.copy(alpha = 0.85f), Offset(93f, 63f), Offset(249f, 63f), strokeWidth = 1.6f, pathEffect = dashedLine)
            drawCircle(signal, 3f, Offset(126f, 39f))
            drawCircle(signal, 3f, Offset(216f, 87f))
            drawCircle(signal, 2f, Offset(108f, 63f))
            drawCircle(signal, 2f, Offset(234f, 63f))
            drawCircle(signal, 1.2f, Offset(137f, 108f))
            drawCircle(signal, 1.5f, Offset(202f, 16f))
            drawCircle(signal, 2f, Offset(38f, 26f))
            drawCircle(signal, 2f, Offset(312f, 33f))
            drawCircle(signal, 1.5f, Offset(249f, 100f))
        }
    }
}

private fun DrawScope.drawEndpointOrbits(color: Color, center: Offset, orbit: Stroke, dashedOrbit: Stroke) {
    drawCircle(color, 44f, center, style = orbit)
    drawCircle(color, 62f, center, style = dashedOrbit)
    drawCircle(color, 80f, center, style = orbit)
}
