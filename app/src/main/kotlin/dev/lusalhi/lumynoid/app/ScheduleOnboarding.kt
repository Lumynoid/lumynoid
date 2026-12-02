package dev.lusalhi.lumynoid.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.isPaused
import java.util.Locale

internal enum class AutostartBrand {
    XIAOMI,
    SAMSUNG,
    OPPO_REALME_ONEPLUS,
    VIVO,
    GENERIC,
}

internal data class AutostartGuideRes(
    val brandLabelRes: Int,
    val stepsRes: Int,
)

internal sealed interface SettingsTarget {
    data class Action(
        val action: String,
        val dataUri: String? = null,
        val extras: Map<String, String> = emptyMap(),
    ) : SettingsTarget

    data class Component(
        val packageName: String,
        val className: String,
    ) : SettingsTarget
}

private val XIAOMI_TOKENS = setOf("xiaomi", "redmi", "poco", "blackshark")
private val SAMSUNG_TOKENS = setOf("samsung")
private val OPPO_FAMILY_TOKENS = setOf("oppo", "realme", "oneplus")
private val VIVO_TOKENS = setOf("vivo", "iqoo")
private val BRAND_TOKEN_DELIMITER = Regex("[^a-z0-9]+")

internal fun autostartBrandFor(
    manufacturer: String?,
    brand: String? = null,
): AutostartBrand {
    val tokens = listOfNotNull(manufacturer, brand)
        .flatMap { it.trim().lowercase(Locale.ROOT).split(BRAND_TOKEN_DELIMITER) }
        .filter { it.isNotEmpty() }
        .toSet()
    return when {
        tokens.any { it in XIAOMI_TOKENS } -> AutostartBrand.XIAOMI
        tokens.any { it in SAMSUNG_TOKENS } -> AutostartBrand.SAMSUNG
        tokens.any { it in OPPO_FAMILY_TOKENS } -> AutostartBrand.OPPO_REALME_ONEPLUS
        tokens.any { it in VIVO_TOKENS } -> AutostartBrand.VIVO
        else -> AutostartBrand.GENERIC
    }
}

internal fun autostartGuideRes(brand: AutostartBrand): AutostartGuideRes = when (brand) {
    AutostartBrand.XIAOMI -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_xiaomi,
        stepsRes = R.string.schedule_autostart_guide_xiaomi,
    )
    AutostartBrand.SAMSUNG -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_samsung,
        stepsRes = R.string.schedule_autostart_guide_samsung,
    )
    AutostartBrand.OPPO_REALME_ONEPLUS -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_oppo_family,
        stepsRes = R.string.schedule_autostart_guide_oppo_family,
    )
    AutostartBrand.VIVO -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_vivo,
        stepsRes = R.string.schedule_autostart_guide_vivo,
    )
    AutostartBrand.GENERIC -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_generic,
        stepsRes = R.string.schedule_autostart_guide_generic,
    )
}

/**
 * A schedule is paused when it is enabled by the user yet cannot be armed because exact-alarm
 * permission is missing or no alarm timestamp is currently armed (`nextFireAtMillis == null`).
 */
internal fun isSchedulePaused(
    task: ScheduledTask,
    canScheduleExactAlarms: Boolean,
): Boolean = task.isPaused(canScheduleExactAlarms)

internal fun batteryOptimizationTargets(packageName: String): List<SettingsTarget> = listOf(
    SettingsTarget.Action(
        action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        dataUri = "package:$packageName",
    ),
    SettingsTarget.Action(
        action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
    ),
    SettingsTarget.Action(
        action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        dataUri = "package:$packageName",
    ),
)

internal fun notificationSettingsTargets(packageName: String): List<SettingsTarget> = listOf(
    SettingsTarget.Action(
        action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
        extras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
    ),
    SettingsTarget.Action(
        action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        dataUri = "package:$packageName",
    ),
)

internal fun autostartSettingsTargets(
    brand: AutostartBrand,
    packageName: String,
): List<SettingsTarget> {
    val oemTargets: List<SettingsTarget> = when (brand) {
        AutostartBrand.XIAOMI -> listOf(
            SettingsTarget.Component(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
            SettingsTarget.Component(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
            ),
        )
        AutostartBrand.SAMSUNG -> listOf(
            SettingsTarget.Component(
                "com.samsung.android.lool",
                "com.samsung.android.sm.battery.ui.BatteryActivity",
            ),
            SettingsTarget.Component(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
            SettingsTarget.Component(
                "com.samsung.android.sm",
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            ),
        )
        AutostartBrand.OPPO_REALME_ONEPLUS -> listOf(
            SettingsTarget.Component(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            SettingsTarget.Component(
                "com.oplus.battery",
                "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
            ),
            SettingsTarget.Component(
                "com.oneplus.security",
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            ),
            SettingsTarget.Component(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            ),
        )
        AutostartBrand.VIVO -> listOf(
            SettingsTarget.Component(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            ),
            SettingsTarget.Component(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
            SettingsTarget.Component(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
        )
        AutostartBrand.GENERIC -> emptyList()
    }
    return oemTargets + SettingsTarget.Action(
        action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        dataUri = "package:$packageName",
    )
}

internal fun <T> resolveFirstAvailableTarget(
    targets: List<T>,
    isResolvable: (T) -> Boolean,
): T? = targets.firstOrNull(isResolvable)

internal fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
    return runCatching { powerManager.isIgnoringBatteryOptimizations(context.packageName) }
        .getOrDefault(false)
}

internal fun areNotificationsGranted(context: Context): Boolean {
    val runtimeGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.checkSelfPermission(POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
    if (!runtimeGranted) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return true
    return runCatching { manager.areNotificationsEnabled() }.getOrDefault(true)
}

internal fun openBatteryOptimizationSettings(context: Context): Boolean =
    launchFirstAvailableSettingsTarget(
        context = context,
        targets = batteryOptimizationTargets(context.packageName),
        unavailableMessageRes = R.string.schedule_battery_settings_unavailable,
    )

internal fun openAutostartSettings(
    context: Context,
    brand: AutostartBrand = autostartBrandFor(Build.MANUFACTURER, Build.BRAND),
): Boolean = launchFirstAvailableSettingsTarget(
    context = context,
    targets = autostartSettingsTargets(brand, context.packageName),
    unavailableMessageRes = R.string.schedule_autostart_settings_unavailable,
)

internal fun openNotificationSettings(context: Context): Boolean =
    launchFirstAvailableSettingsTarget(
        context = context,
        targets = notificationSettingsTargets(context.packageName),
        unavailableMessageRes = R.string.schedule_notification_settings_unavailable,
    )

internal fun openExactAlarmSettings(context: Context) {
    val packageUri = Uri.fromParts("package", context.packageName, null)
    val exactIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)
    } else {
        null
    }
    val fallbackIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
    val opened = runCatching {
        if (exactIntent != null) {
            context.startActivity(exactIntent)
        } else {
            context.startActivity(fallbackIntent)
        }
    }.isSuccess || runCatching {
        context.startActivity(fallbackIntent)
    }.isSuccess
    if (!opened) {
        Toast.makeText(context, R.string.schedule_settings_unavailable, Toast.LENGTH_SHORT).show()
    }
}

private fun launchFirstAvailableSettingsTarget(
    context: Context,
    targets: List<SettingsTarget>,
    unavailableMessageRes: Int,
): Boolean {
    val launched = resolveFirstAvailableTarget(targets) { target ->
        runCatching { context.startActivity(target.toIntent()) }.isSuccess
    } != null
    if (!launched) {
        Toast.makeText(context, unavailableMessageRes, Toast.LENGTH_SHORT).show()
    }
    return launched
}

private fun SettingsTarget.toIntent(): Intent = when (this) {
    is SettingsTarget.Action -> {
        val targetExtras = extras
        Intent(action).apply {
            dataUri?.let { data = Uri.parse(it) }
            for ((key, value) in targetExtras) putExtra(key, value)
        }
    }
    is SettingsTarget.Component -> Intent().setComponent(ComponentName(packageName, className))
}

@Composable
internal fun ScheduleOnboardingDialog(
    notificationsGranted: Boolean,
    canScheduleExactAlarms: Boolean,
    ignoringBatteryOptimizations: Boolean,
    onRequestNotifications: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val brand = autostartBrandFor(Build.MANUFACTURER, Build.BRAND)
    val guideRes = autostartGuideRes(brand)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedule_onboarding_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.schedule_onboarding_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                ReliabilityItemCard(
                    title = stringResource(R.string.schedule_onboarding_notifications_title),
                    status = stringResource(
                        if (notificationsGranted) R.string.schedule_status_allowed else R.string.schedule_status_needed,
                    ),
                    ok = notificationsGranted,
                    body = stringResource(R.string.schedule_onboarding_notifications_body),
                    actionLabel = if (notificationsGranted) null else stringResource(R.string.schedule_onboarding_notifications_action),
                    onAction = onRequestNotifications,
                )

                ReliabilityItemCard(
                    title = stringResource(R.string.schedule_onboarding_exact_alarm_title),
                    status = stringResource(
                        if (canScheduleExactAlarms) R.string.schedule_status_allowed else R.string.schedule_status_needed,
                    ),
                    ok = canScheduleExactAlarms,
                    body = stringResource(R.string.schedule_onboarding_exact_alarm_body),
                    actionLabel = if (canScheduleExactAlarms) null else stringResource(R.string.schedule_open_exact_alarm_settings),
                    onAction = { openExactAlarmSettings(context) },
                )

                ReliabilityItemCard(
                    title = stringResource(R.string.schedule_onboarding_battery_title),
                    status = stringResource(
                        if (ignoringBatteryOptimizations) {
                            R.string.schedule_status_battery_unrestricted
                        } else {
                            R.string.schedule_status_battery_restricted
                        },
                    ),
                    ok = ignoringBatteryOptimizations,
                    body = stringResource(R.string.schedule_onboarding_battery_body),
                    actionLabel = if (ignoringBatteryOptimizations) null else stringResource(R.string.schedule_onboarding_battery_action),
                    onAction = { openBatteryOptimizationSettings(context) },
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(
                                R.string.schedule_onboarding_autostart_title,
                                stringResource(guideRes.brandLabelRes),
                            ),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            stringResource(guideRes.stepsRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = { openAutostartSettings(context, brand) }) {
                            Text(stringResource(R.string.schedule_onboarding_autostart_action))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.schedule_onboarding_done))
            }
        },
    )
}

@Composable
private fun ReliabilityItemCard(
    title: String,
    status: String,
    ok: Boolean,
    body: String,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (ok) {
                MaterialTheme.colorScheme.surfaceVariant
            } else {
                MaterialTheme.colorScheme.errorContainer
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    status,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
            )
            if (actionLabel != null) {
                Button(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
