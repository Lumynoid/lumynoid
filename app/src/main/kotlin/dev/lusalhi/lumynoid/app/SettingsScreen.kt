package dev.lusalhi.lumynoid.app

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What the Settings rows show. Every value is one the app already computes. */
internal class SettingsInfo(
    val webSearch: String,
    val skillCount: Int?,
    /** Names of the connected services; null until they are read. */
    val connectors: List<String>?,
    val taskLimit: Int?,
    val notificationsGranted: Boolean,
    val setupStepsDone: Int,
    val themeMode: ThemeMode,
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
    onConnectors: () -> Unit,
    onSkills: () -> Unit,
    onTaskLimit: () -> Unit,
    onNotifications: () -> Unit,
    onBattery: () -> Unit,
    onThemeMode: (ThemeMode) -> Unit,
) {
    val colors = LumynoidTheme.colors
    val context = LocalContext.current
    val version = remember { appVersionName(context) }
    // Plain remember: a theme change may recreate the activity, and the sheet must not come back open.
    var appearanceOpen by remember { mutableStateOf(false) }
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
                    R.drawable.ic_lucide_plug, stringResource(R.string.connectors_title),
                    info.connectors?.let { connectorNames(it) }.orEmpty(), onClick = onConnectors,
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
                SettingsRow(
                    R.drawable.ic_lucide_sun, stringResource(R.string.settings_appearance),
                    stringResource(
                        if (info.themeMode == ThemeMode.SYSTEM) R.string.settings_appearance_detail else info.themeMode.labelRes(),
                    ),
                    onClick = { appearanceOpen = true },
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

    if (appearanceOpen) {
        AppearanceSheet(
            selected = info.themeMode,
            onSelect = { mode ->
                appearanceOpen = false
                onThemeMode(mode)
            },
            onDismiss = { appearanceOpen = false },
        )
    }
}

/** System, Light and Dark, each with its icon; the active one has a check. Tapping a row applies it and closes. */
@Composable
private fun AppearanceSheet(selected: ThemeMode, onSelect: (ThemeMode) -> Unit, onDismiss: () -> Unit) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LucideIcon(R.drawable.ic_lucide_sun, contentDescription = null, size = 20.dp, tint = colors.text)
                Text(
                    stringResource(R.string.settings_appearance), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = colors.text,
                )
            }
            Column(Modifier.selectableGroup()) {
                for (mode in ThemeMode.entries) {
                    val active = mode == selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = active, role = Role.RadioButton) { close { onSelect(mode) } }
                            .padding(vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        LucideIcon(mode.iconRes(), contentDescription = null, size = 20.dp, tint = colors.text)
                        Text(
                            stringResource(mode.labelRes()), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, color = colors.text,
                        )
                        if (active) LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 18.dp, tint = colors.signal)
                    }
                }
            }
        }
    }
}

internal fun appVersionName(context: Context): String = try {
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
