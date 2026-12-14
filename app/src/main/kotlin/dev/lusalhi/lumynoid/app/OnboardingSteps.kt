package dev.lusalhi.lumynoid.app

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ThemeStepScreen(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
) {
    OnboardingFrame(
        step = OnboardingStep.THEME,
        onBack = onBack,
        action = stringResource(R.string.onboarding_continue),
        onContinue = onContinue,
        caption = stringResource(R.string.onboarding_theme_caption),
    ) {
        ScreenTitle(stringResource(R.string.onboarding_theme_title), stringResource(R.string.onboarding_theme_body))
        Spacer(Modifier.height(24.dp))
        ThemePreview(themeMode)
        Spacer(Modifier.height(24.dp))
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (mode in ThemeMode.entries) {
                ThemeCard(mode, selected = mode == themeMode, onClick = { onThemeMode(mode) })
            }
        }
    }
}

@Composable
private fun ThemeCard(mode: ThemeMode, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(16.dp)
    val detail = when (mode) {
        ThemeMode.SYSTEM -> R.string.onboarding_theme_system_detail
        ThemeMode.LIGHT -> R.string.onboarding_theme_light_detail
        ThemeMode.DARK -> R.string.onboarding_theme_dark_detail
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 74.dp).clip(shape)
            .background(if (selected) colors.signalSoft else colors.bg)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) colors.signal else colors.border, shape)
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(horizontal = 17.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LucideIcon(mode.iconRes(), contentDescription = null, size = 22.dp, tint = if (selected) colors.signalText else colors.text)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(mode.labelRes()), style = OnboardingRowTitle, color = colors.text)
            Text(stringResource(detail), style = MaterialTheme.typography.bodySmall, color = colors.text2)
        }
        SelectionIndicator(selected)
    }
}

@Composable
private fun ThemePreview(mode: ThemeMode) {
    Box(Modifier.fillMaxWidth().clip(LumynoidShapes.composer).clearAndSetSemantics {}) {
        when (mode) {
            ThemeMode.SYSTEM -> {
                MoonChat(dark = false)
                // Keep the same layout on both sides so the full moon and its label straddle the split.
                MoonChat(
                    dark = true,
                    modifier = Modifier.drawWithContent {
                        clipRect(left = size.width / 2f) { this@drawWithContent.drawContent() }
                    },
                )
            }
            ThemeMode.LIGHT -> MoonChat(dark = false)
            ThemeMode.DARK -> MoonChat(dark = true)
        }
    }
}

@Composable
private fun MoonChat(dark: Boolean, modifier: Modifier = Modifier) {
    val palette = if (dark) LumynoidColors.Dark else LumynoidColors.Light
    val chatStyle = MaterialTheme.typography.bodyMedium.copy(letterSpacing = (-0.1).sp)
    Column(
        modifier.fillMaxWidth().heightIn(min = 216.dp)
            .background(if (dark) palette.bg else palette.fill)
            .padding(horizontal = 18.dp).padding(top = 18.dp, bottom = 24.dp),
    ) {
        Text(
            stringResource(R.string.onboarding_theme_preview_question),
            modifier = Modifier.align(Alignment.End)
                .background(
                    if (dark) palette.fillStrong else palette.bg,
                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomEnd = 5.dp, bottomStart = 16.dp),
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
            style = chatStyle.copy(fontWeight = FontWeight.Medium),
            color = palette.text,
        )
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Image(painterResource(R.drawable.lumynoid_mark), contentDescription = null, modifier = Modifier.size(16.dp, 21.dp))
            Text(
                stringResource(R.string.onboarding_theme_preview_author),
                style = chatStyle.copy(fontWeight = FontWeight.SemiBold),
                color = palette.text,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.onboarding_theme_preview_reply), style = chatStyle, color = palette.text)
        Spacer(Modifier.height(16.dp))
        MoonPhases(palette)
        Spacer(Modifier.height(8.dp))
        val newMoon = stringResource(R.string.onboarding_theme_preview_new)
        val labelStyle = MaterialTheme.typography.bodySmall
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(newMoon, Modifier.weight(1f), style = labelStyle, color = palette.text2)
            Text(
                stringResource(R.string.onboarding_theme_preview_full),
                Modifier.weight(1f).padding(start = 14.dp),
                style = labelStyle,
                color = palette.text2,
                textAlign = TextAlign.Center,
            )
            Text(newMoon, Modifier.weight(1f), style = labelStyle, color = palette.text2, textAlign = TextAlign.End)
        }
    }
}

// Six lit silhouettes; the full moon is drawn as a circle and the two new moons remain in shadow.
private val Moonlight = PathParser().parsePathString(
    "M48 2a12 12 0 0 1 0 24A6 12 0 0 0 48 2Z " +
        "M83 2a12 12 0 0 1 0 24Z M118 2a12 12 0 0 1 0 24A6 12 0 0 1 118 2Z " +
        "M188 2a12 12 0 0 0 0 24A6 12 0 0 0 188 2Z " +
        "M223 2a12 12 0 0 0 0 24Z M258 2a12 12 0 0 0 0 24A6 12 0 0 1 258 2Z",
).toPath()

@Composable
private fun MoonPhases(palette: LumynoidColors) {
    Canvas(Modifier.fillMaxWidth().aspectRatio(306f / 28f)) {
        scale(size.width / 306f, pivot = Offset.Zero) {
            repeat(9) { index ->
                drawCircle(palette.borderStrong, radius = 12f, center = Offset(13f + 35f * index, 14f))
            }
            drawPath(Moonlight, color = palette.signal)
            drawCircle(palette.signal, radius = 12f, center = Offset(153f, 14f))
        }
    }
}

@Composable
internal fun SecurityStepScreen(onBack: () -> Unit, onContinue: () -> Unit) {
    val colors = LumynoidTheme.colors
    OnboardingFrame(
        step = OnboardingStep.SECURITY,
        onBack = onBack,
        action = stringResource(R.string.onboarding_security_action),
        onContinue = onContinue,
        caption = stringResource(R.string.onboarding_security_caption),
    ) {
        SecurityWarning()
        Spacer(Modifier.height(10.dp))
        SecurityPrecaution(
            R.drawable.ic_onboarding_folder_open, R.string.onboarding_security_backup, R.string.onboarding_security_backup_body,
            modifier = Modifier.padding(vertical = 18.dp),
        )
        HorizontalDivider(color = colors.border)
        SecurityPrecaution(
            R.drawable.ic_lucide_lock, R.string.onboarding_security_secrets, R.string.onboarding_security_secrets_body,
            modifier = Modifier.padding(vertical = 18.dp),
        )
        HorizontalDivider(color = colors.border)
        SecurityPrecaution(
            R.drawable.ic_lucide_square_terminal, R.string.onboarding_security_review, R.string.onboarding_security_review_body,
            modifier = Modifier.padding(top = 18.dp),
        )
    }
}

@Composable
private fun SecurityWarning() {
    val colors = LumynoidTheme.colors
    Column(
        Modifier.fillMaxWidth().background(colors.errorSoft, RoundedCornerShape(20.dp))
            .padding(start = 18.dp, top = 18.dp, end = 18.dp, bottom = 19.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LucideIcon(R.drawable.ic_lucide_triangle_alert, contentDescription = null, size = 21.dp, tint = colors.error)
            Text(
                stringResource(R.string.onboarding_security_warning),
                modifier = Modifier.weight(1f),
                style = LumynoidTheme.mono.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
                color = colors.error,
            )
            WarningStripes(colors.error.copy(alpha = 0.5f))
        }
        Spacer(Modifier.height(14.dp))
        Text(
            stringResource(R.string.onboarding_security_title),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 27.sp, lineHeight = 31.sp, letterSpacing = (-0.96).sp),
            color = colors.text,
        )
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.onboarding_security_body), style = SupportingStyle, color = colors.text2)
    }
}

@Composable
private fun WarningStripes(color: Color) {
    Canvas(Modifier.size(68.dp, 14.dp)) {
        val pitch = size.width * 8f / 68f
        repeat(8) { index ->
            val start = size.width / 68f + pitch * index
            drawLine(color, Offset(start, size.height), Offset(start + pitch, 0f), strokeWidth = 2.5.dp.toPx())
        }
    }
}

@Composable
private fun SecurityPrecaution(
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes body: Int,
    modifier: Modifier,
) {
    val colors = LumynoidTheme.colors
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        LucideIcon(icon, contentDescription = null, modifier = Modifier.padding(top = 1.dp), size = 21.dp, tint = colors.text)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(title),
                style = OnboardingRowTitle.copy(fontSize = 17.sp, letterSpacing = (-0.35).sp),
                color = colors.text,
            )
            Text(stringResource(body), style = SupportingStyle, color = colors.text2)
        }
    }
}

@Composable
internal fun PhonePermissionsScreen(
    notificationsGranted: Boolean,
    canScheduleExactAlarms: Boolean,
    ignoringBatteryOptimizations: Boolean,
    onRequestNotifications: () -> Unit,
    onBack: () -> Unit,
    onContinue: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LumynoidTheme.colors
    val done = setupStepsDone(notificationsGranted, canScheduleExactAlarms, ignoringBatteryOptimizations)
    OnboardingFrame(
        step = OnboardingStep.PERMISSIONS,
        onBack = onBack,
        action = stringResource(if (done == SETUP_STEP_COUNT) R.string.onboarding_continue else R.string.onboarding_permissions_skip),
        onContinue = onContinue,
        caption = stringResource(R.string.onboarding_permissions_caption),
    ) {
        ScreenTitle(stringResource(R.string.onboarding_permissions_title), stringResource(R.string.onboarding_permissions_body))
        Spacer(Modifier.height(20.dp))
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.onboarding_permissions_optional),
                Modifier.weight(1f),
                style = LumynoidTheme.mono.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.45.sp),
                color = colors.signalText,
            )
            Text(
                stringResource(R.string.onboarding_permissions_count, done, SETUP_STEP_COUNT),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text2,
                textAlign = TextAlign.End,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackAction = maxWidth < 300.dp || LocalDensity.current.fontScale >= 1.3f
            Column {
                HorizontalDivider(color = colors.border)
                PhonePermissionRow(
                    icon = R.drawable.ic_lucide_bell,
                    title = R.string.schedule_onboarding_notifications_title,
                    body = R.string.onboarding_permissions_notifications_body,
                    action = R.string.onboarding_permissions_allow,
                    actionLabel = R.string.schedule_onboarding_notifications_action,
                    granted = notificationsGranted,
                    stackAction = stackAction,
                    onAction = onRequestNotifications,
                )
                HorizontalDivider(color = colors.border)
                PhonePermissionRow(
                    icon = R.drawable.ic_lucide_clock,
                    title = R.string.schedule_onboarding_exact_alarm_title,
                    body = R.string.onboarding_permissions_alarms_body,
                    action = R.string.onboarding_permissions_setup,
                    actionLabel = R.string.schedule_open_exact_alarm_settings,
                    granted = canScheduleExactAlarms,
                    opensSettings = true,
                    stackAction = stackAction,
                ) { openExactAlarmSettings(context) }
                HorizontalDivider(color = colors.border)
                PhonePermissionRow(
                    icon = R.drawable.ic_lucide_battery_charging,
                    title = R.string.schedule_onboarding_battery_title,
                    body = R.string.onboarding_permissions_battery_body,
                    action = R.string.onboarding_permissions_change,
                    actionLabel = R.string.schedule_onboarding_battery_action,
                    granted = ignoringBatteryOptimizations,
                    grantedLabel = R.string.onboarding_permissions_unrestricted,
                    opensSettings = true,
                    stackAction = stackAction,
                ) { openBatteryOptimizationSettings(context) }
            }
        }
        Spacer(Modifier.height(4.dp))
        AutostartGuide()
    }
}

@Composable
private fun PhonePermissionRow(
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes body: Int,
    @StringRes action: Int,
    @StringRes actionLabel: Int,
    granted: Boolean,
    stackAction: Boolean,
    @StringRes grantedLabel: Int = R.string.onboarding_permissions_enabled,
    opensSettings: Boolean = false,
    onAction: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = granted) {}.padding(vertical = 15.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LucideIcon(
            icon, contentDescription = null, modifier = Modifier.padding(top = 2.dp),
            size = 20.dp, tint = LumynoidTheme.colors.text,
        )
        if (stackAction) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PermissionCopy(title, body)
                PermissionAction(action, actionLabel, granted, grantedLabel, opensSettings, onAction)
            }
        } else {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PermissionCopy(title, body, Modifier.weight(1f))
                PermissionAction(action, actionLabel, granted, grantedLabel, opensSettings, onAction)
            }
        }
    }
}

@Composable
private fun PermissionCopy(@StringRes title: Int, @StringRes body: Int, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title), style = OnboardingRowTitle, color = colors.text)
        Text(
            stringResource(body),
            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = (-0.14).sp),
            color = colors.text2,
        )
    }
}

@Composable
private fun PermissionAction(
    @StringRes action: Int,
    @StringRes actionLabel: Int,
    granted: Boolean,
    @StringRes grantedLabel: Int,
    opensSettings: Boolean,
    onAction: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val touchTarget = if (granted) Modifier else Modifier.clip(CircleShape)
        .clickable(role = Role.Button, onClickLabel = stringResource(actionLabel), onClick = onAction)
    Box(touchTarget.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        val tint = if (granted) colors.signalText else colors.text
        Row(
            Modifier.widthIn(min = 88.dp).heightIn(min = 44.dp)
                .background(if (granted) colors.signalSoft else colors.fill, CircleShape)
                .padding(horizontal = 9.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(if (granted) grantedLabel else action),
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = (-0.15).sp),
                color = tint,
                textAlign = TextAlign.Center,
            )
            if (granted || opensSettings) {
                LucideIcon(
                    if (granted) R.drawable.ic_lucide_check else R.drawable.ic_lucide_external_link,
                    contentDescription = null, size = 14.dp, tint = tint,
                )
            }
        }
    }
}

@Composable
private fun AutostartGuide() {
    val context = LocalContext.current
    val colors = LumynoidTheme.colors
    val phone = remember { phoneName(Build.MANUFACTURER, Build.MODEL) }
    val brand = remember { autostartBrandFor(Build.MANUFACTURER, Build.BRAND) }
    val body = when (brand) {
        AutostartBrand.XIAOMI -> R.string.onboarding_permissions_autostart_xiaomi
        AutostartBrand.SAMSUNG -> R.string.onboarding_permissions_autostart_samsung
        AutostartBrand.OPPO_REALME_ONEPLUS -> R.string.onboarding_permissions_autostart_oppo
        AutostartBrand.VIVO -> R.string.onboarding_permissions_autostart_vivo
        AutostartBrand.GENERIC -> R.string.onboarding_permissions_autostart_generic
    }
    Column(
        Modifier.fillMaxWidth().background(colors.fill, LumynoidShapes.card)
            .padding(start = 16.dp, top = 15.dp, end = 16.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LucideIcon(R.drawable.ic_lucide_smartphone, contentDescription = null, size = 18.dp, tint = colors.text)
            Text(
                if (phone != null) stringResource(R.string.onboarding_permissions_autostart_on, phone)
                else stringResource(R.string.onboarding_permissions_autostart),
                style = OnboardingRowTitle,
                color = colors.text,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(body),
            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = (-0.1).sp),
            color = colors.text2,
        )
        Spacer(Modifier.height(2.dp))
        Row(
            Modifier.clip(LumynoidShapes.field).clickable(role = Role.Button) { openAutostartSettings(context, brand) }
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.schedule_onboarding_autostart_action),
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.signalText,
            )
            LucideIcon(R.drawable.ic_lucide_external_link, contentDescription = null, size = 14.dp, tint = colors.signalText)
        }
    }
}
