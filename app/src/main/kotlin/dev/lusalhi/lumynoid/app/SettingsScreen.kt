package dev.lusalhi.lumynoid.app

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** What the Settings rows show. Every value is one the app already computes. */
internal class SettingsInfo(
    val webSearch: String,
    val skillCount: Int?,
    val taskLimit: Int?,
    val notificationsGranted: Boolean,
    val setupStepsDone: Int,
)

/** The reliability checks the app can verify; the vendor autostart guide cannot be checked and is not counted. */
internal const val SETUP_STEP_COUNT = 3

internal fun setupStepsDone(notificationsGranted: Boolean, canScheduleExactAlarms: Boolean, ignoringBatteryOptimizations: Boolean) =
    listOf(notificationsGranted, canScheduleExactAlarms, ignoringBatteryOptimizations).count { it }

@Composable
internal fun SettingsScreen(
    info: SettingsInfo,
    onBack: () -> Unit,
    onProviders: () -> Unit,
    onWebSearch: () -> Unit,
    onSkills: () -> Unit,
    onTaskLimit: () -> Unit,
    onNotifications: () -> Unit,
    onBattery: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val context = LocalContext.current
    val version = remember { appVersionName(context) }
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.settings_title),
            backDescription = stringResource(R.string.conversations_back),
            onBack = onBack,
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SettingsGroup(R.string.settings_group_assistant) {
                SettingsRow(
                    R.drawable.ic_lucide_key_round, stringResource(R.string.settings_providers),
                    stringResource(R.string.settings_providers_detail), onClick = onProviders,
                )
                SettingsRow(
                    R.drawable.ic_lucide_globe, stringResource(R.string.web_search_settings_title),
                    info.webSearch, onClick = onWebSearch,
                )
                SettingsRow(
                    R.drawable.ic_lucide_puzzle, stringResource(R.string.skills_title),
                    info.skillCount?.let { stringResource(R.string.settings_skills_installed, it) }.orEmpty(),
                    onClick = onSkills,
                )
                SettingsRow(
                    R.drawable.ic_lucide_gauge, stringResource(R.string.settings_task_limit),
                    stringResource(R.string.settings_task_limit_detail),
                    value = info.taskLimit?.toString(), valueMono = true, onClick = onTaskLimit,
                )
            }
            SettingsGroup(R.string.settings_group_phone) {
                SettingsRow(
                    R.drawable.ic_lucide_bell, stringResource(R.string.settings_notifications),
                    stringResource(R.string.settings_notifications_detail),
                    value = stringResource(if (info.notificationsGranted) R.string.settings_on else R.string.settings_off),
                    valueColor = if (info.notificationsGranted) colors.signalText else colors.text3,
                    onClick = onNotifications,
                )
                SettingsRow(
                    R.drawable.ic_lucide_battery_charging, stringResource(R.string.settings_battery),
                    stringResource(R.string.settings_battery_detail, info.setupStepsDone, SETUP_STEP_COUNT),
                    onClick = onBattery,
                )
            }
            SettingsGroup(R.string.settings_group_about) {
                SettingsRow(
                    R.drawable.ic_lucide_info, stringResource(R.string.settings_about),
                    stringResource(R.string.settings_about_version, version), onClick = null,
                )
            }
        }
    }
}

private fun appVersionName(context: Context): String = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
} catch (_: Exception) {
    "unknown"
}

@Composable
private fun SettingsGroup(label: Int, content: @Composable () -> Unit) {
    Column(Modifier.padding(bottom = 8.dp)) {
        GroupLabel(stringResource(label), Modifier.padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 4.dp))
        content()
    }
}

/** One settings row. A null [onClick] makes it plain information without a chevron. */
@Composable
private fun SettingsRow(
    @DrawableRes icon: Int,
    title: String,
    detail: String,
    onClick: (() -> Unit)?,
    value: String? = null,
    valueMono: Boolean = false,
    valueColor: Color = LumynoidTheme.colors.text,
) {
    val colors = LumynoidTheme.colors
    Column {
        Row(
            Modifier.fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LucideIcon(icon, contentDescription = null, size = 18.dp, tint = colors.text)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = colors.text)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
            if (value != null) {
                Text(
                    value,
                    style = if (valueMono) LumynoidTheme.mono.copy(color = valueColor) else MaterialTheme.typography.labelLarge,
                    color = valueColor,
                )
            }
            if (onClick != null) {
                LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = colors.text3)
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
    }
}
