package dev.lusalhi.lumynoid.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Receives exact alarms from `AlarmManager` and hands them straight to [AgentService] (AD-2, AD-16).
 * Non-exported; invoked only via explicit `FLAG_IMMUTABLE` [PendingIntent]s created by [alarmPendingIntent].
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != actionFireSchedule(context)) return
        val scheduleId = intent.getStringExtra(EXTRA_SCHEDULE_ID)
        val fireAtMillis = intent.getLongExtra(EXTRA_FIRE_AT_MILLIS, -1L)
        if (scheduleId.isNullOrBlank() || fireAtMillis <= 0L) return
        val serviceIntent = AgentService.scheduledRunIntent(context, scheduleId, fireAtMillis)
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start AgentService for scheduled task $scheduleId", e)
        }
    }

    companion object {
        private const val TAG = "ScheduleAlarmReceiver"
        const val EXTRA_SCHEDULE_ID = "schedule_id"
        const val EXTRA_FIRE_AT_MILLIS = "fire_at_millis"

        fun actionFireSchedule(context: Context): String = "${context.packageName}.action.FIRE_SCHEDULE"

        fun alarmPendingIntent(context: Context, scheduleId: String, fireAtMillis: Long): PendingIntent =
            pendingIntent(context, identifier = scheduleId, scheduleId = scheduleId, fireAtMillis = fireAtMillis)

        /**
         * Distinct identifier so a 1-second catch-up fallback alarm never overwrites the schedule's
         * armed future alarm while still carrying the missed [fireAtMillis] for `runKey` dedupe.
         */
        fun catchUpPendingIntent(context: Context, scheduleId: String, fireAtMillis: Long): PendingIntent =
            pendingIntent(context, identifier = "$scheduleId:catchup", scheduleId = scheduleId, fireAtMillis = fireAtMillis)

        private fun pendingIntent(
            context: Context,
            identifier: String,
            scheduleId: String,
            fireAtMillis: Long,
        ): PendingIntent {
            val intent = Intent(context, ScheduleAlarmReceiver::class.java)
                .setAction(actionFireSchedule(context))
                .setIdentifier(identifier)
                .putExtra(EXTRA_SCHEDULE_ID, scheduleId)
                .putExtra(EXTRA_FIRE_AT_MILLIS, fireAtMillis)
            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }
}
