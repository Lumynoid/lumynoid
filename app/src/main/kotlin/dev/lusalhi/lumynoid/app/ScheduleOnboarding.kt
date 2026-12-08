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
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale

internal enum class AutostartBrand {
    XIAOMI,
    SAMSUNG,
    OPPO_REALME_ONEPLUS,
    VIVO,
    GENERIC,
}

/** The maker's label and its numbered autostart steps (a string array). */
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
        stepsRes = R.array.schedule_autostart_steps_xiaomi,
    )
    AutostartBrand.SAMSUNG -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_samsung,
        stepsRes = R.array.schedule_autostart_steps_samsung,
    )
    AutostartBrand.OPPO_REALME_ONEPLUS -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_oppo_family,
        stepsRes = R.array.schedule_autostart_steps_oppo_family,
    )
    AutostartBrand.VIVO -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_vivo,
        stepsRes = R.array.schedule_autostart_steps_vivo,
    )
    AutostartBrand.GENERIC -> AutostartGuideRes(
        brandLabelRes = R.string.schedule_autostart_brand_generic,
        stepsRes = R.array.schedule_autostart_steps_generic,
    )
}

internal fun exactAlarmSettingsTargets(
    packageName: String,
    sdkInt: Int = Build.VERSION.SDK_INT,
): List<SettingsTarget> = buildList {
    if (sdkInt >= Build.VERSION_CODES.S) {
        add(
            SettingsTarget.Action(
                action = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                dataUri = "package:$packageName",
            ),
        )
    }
    add(
        SettingsTarget.Action(
            action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            dataUri = "package:$packageName",
        ),
    )
}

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

internal fun openExactAlarmSettings(context: Context): Boolean =
    launchFirstAvailableSettingsTarget(
        context = context,
        targets = exactAlarmSettingsTargets(context.packageName),
        unavailableMessageRes = R.string.schedule_settings_unavailable,
    )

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

/** The phone named in the guide: the model, led by the maker when the model does not already say it. */
internal fun phoneName(manufacturer: String?, model: String?): String? {
    val maker = manufacturer?.trim().orEmpty().replaceFirstChar { it.titlecase(Locale.ROOT) }
    val name = model?.trim().orEmpty()
    return when {
        name.isEmpty() -> maker.ifEmpty { null }
        maker.isEmpty() || name.startsWith(maker, ignoreCase = true) -> name
        else -> "$maker $name"
    }
}

/** One checkable step of the guide. */
private class GuideStep(
    @StringRes val title: Int,
    @StringRes val body: Int,
    @StringRes val action: Int,
    val done: Boolean,
    val onAction: () -> Unit,
)

/**
 * The full-screen phone setup guide: three steps the app can check, then the maker's autostart steps, which it cannot.
 * Progress counts the checkable steps only. Back and the back arrow close it.
 */
@Composable
internal fun ScheduleOnboardingDialog(
    notificationsGranted: Boolean,
    canScheduleExactAlarms: Boolean,
    ignoringBatteryOptimizations: Boolean,
    onRequestNotifications: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LumynoidTheme.colors
    val brand = autostartBrandFor(Build.MANUFACTURER, Build.BRAND)
    val guideRes = autostartGuideRes(brand)
    val phone = remember { phoneName(Build.MANUFACTURER, Build.MODEL) }
    val steps = listOf(
        GuideStep(
            R.string.schedule_onboarding_notifications_title, R.string.schedule_onboarding_notifications_body,
            R.string.schedule_onboarding_notifications_action, notificationsGranted, onRequestNotifications,
        ),
        GuideStep(
            R.string.schedule_onboarding_exact_alarm_title, R.string.schedule_onboarding_exact_alarm_body,
            R.string.schedule_open_exact_alarm_settings, canScheduleExactAlarms,
        ) { openExactAlarmSettings(context) },
        GuideStep(
            R.string.schedule_onboarding_battery_title, R.string.schedule_onboarding_battery_body,
            R.string.schedule_onboarding_battery_action, ignoringBatteryOptimizations,
        ) { openBatteryOptimizationSettings(context) },
    )
    val done = steps.count { it.done }
    val current = steps.indexOfFirst { !it.done }.takeIf { it >= 0 } ?: steps.size

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        ) {
            Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                LumynoidIconButton(
                    R.drawable.ic_lucide_arrow_left, stringResource(R.string.conversations_back), onDismiss,
                    modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp,
                )
            }
            Text(
                stringResource(R.string.schedule_onboarding_title),
                Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.headlineMedium,
                color = colors.text,
            )
            if (phone != null) {
                Row(
                    Modifier.padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LucideIcon(R.drawable.ic_lucide_smartphone, contentDescription = null, size = 14.dp, tint = colors.text2)
                    Text(stringResource(R.string.schedule_onboarding_phone, phone), style = MaterialTheme.typography.bodyMedium, color = colors.text2)
                }
            }
            Text(
                stringResource(R.string.schedule_onboarding_intro),
                Modifier.padding(top = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text3,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(colors.fillStrong)) {
                    Box(
                        Modifier.fillMaxWidth(done.toFloat() / SETUP_STEP_COUNT).height(4.dp).clip(CircleShape)
                            .background(colors.signal),
                    )
                }
                Text(
                    stringResource(R.string.schedule_onboarding_progress, done, SETUP_STEP_COUNT),
                    style = LumynoidTheme.mono,
                    color = colors.text2,
                )
            }
            steps.forEachIndexed { index, step ->
                GuideStepRow(
                    number = index + 1,
                    title = stringResource(step.title),
                    body = stringResource(step.body),
                    done = step.done,
                    current = index == current,
                ) {
                    if (!step.done) {
                        StepAction(stringResource(step.action), primary = index == current, onClick = step.onAction)
                    }
                }
            }
            GuideStepRow(
                number = steps.size + 1,
                title = stringResource(R.string.schedule_onboarding_autostart_title, stringResource(guideRes.brandLabelRes)),
                body = null,
                done = false,
                current = current == steps.size,
                last = true,
            ) {
                val lines = stringArrayResource(guideRes.stepsRes)
                Column(
                    Modifier.fillMaxWidth().clip(LumynoidShapes.field).background(colors.fill).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    lines.forEachIndexed { line, text ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("${line + 1}", style = LumynoidTheme.mono, color = colors.text3)
                            Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.text)
                        }
                    }
                }
                StepAction(
                    stringResource(R.string.schedule_onboarding_autostart_action),
                    primary = current == steps.size,
                ) { openAutostartSettings(context, brand) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StepAction(text: String, primary: Boolean, onClick: () -> Unit) {
    if (primary) {
        PrimaryButton(text, onClick, Modifier.padding(top = 4.dp).height(44.dp))
    } else {
        SmallPill(text, onClick, Modifier.padding(top = 4.dp))
    }
}

/** A numbered step: done shows a signal check and a struck title, the current one a signal ring. */
@Composable
private fun GuideStepRow(
    number: Int,
    title: String,
    body: String?,
    done: Boolean,
    current: Boolean,
    last: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LumynoidTheme.colors
    Column {
        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.padding(top = 1.dp).size(22.dp).clip(CircleShape)
                    .then(
                        when {
                            done -> Modifier.background(colors.signal)
                            current -> Modifier.border(1.5.dp, colors.signal, CircleShape)
                            else -> Modifier.border(1.dp, colors.borderStrong, CircleShape)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (done) {
                    LucideIcon(
                        R.drawable.ic_lucide_check, contentDescription = stringResource(R.string.schedule_onboarding_done),
                        size = 13.dp, tint = colors.onSignal,
                    )
                } else {
                    Text(
                        "$number",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (current) colors.signal else colors.text2,
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = FontWeight.Medium,
                        textDecoration = if (done) TextDecoration.LineThrough else TextDecoration.None,
                    ),
                    color = if (done) colors.text3 else colors.text,
                )
                if (body != null) Text(body, style = MaterialTheme.typography.bodySmall, color = colors.text2)
                content()
            }
        }
        if (!last) HorizontalDivider(color = colors.border)
    }
}
