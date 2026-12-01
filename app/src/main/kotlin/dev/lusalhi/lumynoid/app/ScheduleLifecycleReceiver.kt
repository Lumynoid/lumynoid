package dev.lusalhi.lumynoid.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.scheduler.ScheduleCalculator
import java.util.TimeZone

/**
 * Re-arms enabled schedules and triggers at-most-one catch-up run on device boot, app update,
 * clock/timezone change, and exact-alarm permission state changes (AD-16).
 */
class ScheduleLifecycleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        val pendingResult = goAsync()
        val app = context.applicationContext as? LumynoidApp
        if (app == null) {
            pendingResult.finish()
            return
        }
        val updateSystemZone = shouldUpdateSystemZone(action)
        val overrideZoneId = if (updateSystemZone) {
            TimeZone.setDefault(null)
            extractOverrideZoneId(action, intent.getStringExtra(EXTRA_TIME_ZONE))
        } else {
            null
        }
        app.graph.reconcileSchedulesInBackground(
            updateSystemZone = updateSystemZone,
            overrideZoneId = overrideZoneId,
            onFinished = { pendingResult.finish() },
        )
    }

    companion object {
        const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        const val EXTRA_TIME_ZONE = "time-zone"

        val HANDLED_ACTIONS: Set<String> = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_PERMISSION_CHANGED,
        )

        internal fun shouldUpdateSystemZone(action: String?): Boolean =
            action == Intent.ACTION_TIMEZONE_CHANGED

        internal fun extractOverrideZoneId(action: String?, rawZoneId: String?): String? =
            if (action == Intent.ACTION_TIMEZONE_CHANGED && !rawZoneId.isNullOrBlank() && ScheduleCalculator.isValidZoneId(rawZoneId)) {
                rawZoneId
            } else {
                null
            }
    }
}

internal const val CATCH_UP_FALLBACK_DELAY_MS = 1_000L

/**
 * Dispatches one [CatchUpRun] via foreground service; if background FGS start is blocked
 * (e.g. on `TIME_SET`/`TIMEZONE_CHANGED`), schedules a 1-second exact alarm carrying the missed
 * `fireAtMillis` so [ScheduleAlarmReceiver] enters under the `AlarmManager` exemption.
 */
internal fun dispatchCatchUpWithFallback(
    run: CatchUpRun,
    nowMillis: () -> Long,
    canScheduleExactAlarms: () -> Boolean,
    startForeground: (CatchUpRun) -> Unit,
    scheduleExactFallback: (CatchUpRun, Long) -> Unit,
    onForegroundBlocked: (Exception) -> Unit = {},
) {
    try {
        startForeground(run)
    } catch (e: Exception) {
        onForegroundBlocked(e)
        if (!canScheduleExactAlarms()) return
        scheduleExactFallback(run, nowMillis() + CATCH_UP_FALLBACK_DELAY_MS)
    }
}
