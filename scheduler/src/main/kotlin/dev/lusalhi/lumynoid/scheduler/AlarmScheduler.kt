package dev.lusalhi.lumynoid.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build

/** Exact-alarm boundary so [ScheduleManager] runs on the host JVM without Android framework doubles. */
interface AlarmScheduler {
    fun canScheduleExactAlarms(): Boolean
    fun scheduleExact(scheduleId: String, triggerAtMillis: Long)
    fun cancel(scheduleId: String)
}

/**
 * Arms exact alarms via [AlarmManager.setExactAndAllowWhileIdle] (AD-16, AD-24).
 * Receives its [PendingIntent] factory from `:app` so `:scheduler` never depends on `:app` (AD-1).
 */
class AndroidAlarmScheduler(
    context: Context,
    private val pendingIntentFor: (scheduleId: String, fireAtMillis: Long) -> PendingIntent,
    private val catchUpPendingIntentFor: ((scheduleId: String, fireAtMillis: Long) -> PendingIntent)? = null,
) : AlarmScheduler {
    private val alarmManager = checkNotNull(context.applicationContext.getSystemService(AlarmManager::class.java))

    override fun canScheduleExactAlarms(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

    override fun scheduleExact(scheduleId: String, triggerAtMillis: Long) {
        val pendingIntent = pendingIntentFor(scheduleId, triggerAtMillis)
        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
    }

    override fun cancel(scheduleId: String) {
        cancelPendingIntent(pendingIntentFor(scheduleId, 0L))
        catchUpPendingIntentFor?.invoke(scheduleId, 0L)?.let(::cancelPendingIntent)
    }

    private fun cancelPendingIntent(pendingIntent: PendingIntent) {
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }
}
