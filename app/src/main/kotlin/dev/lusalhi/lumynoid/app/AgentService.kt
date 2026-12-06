package dev.lusalhi.lumynoid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.lusalhi.lumynoid.core.ApprovalPort
import dev.lusalhi.lumynoid.core.TaskRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exposes the process-scoped [TaskRunner] and keeps active answers streaming when the screen goes away (AD-2).
 *
 * The service is a bound service while idle. Only while the runner is busy (a task queued or
 * running), an incoming scheduled-task handoff is in flight, or pending approval notifications
 * have not yet settled does it start foreground with the `task_running` notification and hold
 * a partial wake lock; when all three clear it drops the foreground state, wake lock, and
 * started service (C5). Failing to go foreground is logged and never stops the task.
 */
class AgentService : Service() {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var graph: AppGraph
    private lateinit var runner: TaskRunner
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private var foreground = false
    private var activeHandoffs = 0

    inner class LocalBinder : Binder() {
        val runner: TaskRunner get() = this@AgentService.runner
        val approvals: ApprovalPort get() = runner
    }

    override fun onCreate() {
        super.onCreate()
        graph = (application as LumynoidApp).graph
        runner = graph.runner
        createChannel()
        mainScope.launch {
            combine(
                runner.busy,
                runner.pendingApprovals,
                graph.approvalNotifications.settledApprovals,
            ) { _, _, _ -> }.collect { updateForeground() }
        }
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == actionRunScheduled(this)) {
            // Enter foreground immediately because ScheduleAlarmReceiver or ScheduleLifecycleReceiver launched via startForegroundService.
            activeHandoffs++
            enterForeground(startedByCaller = true)
            val scheduleId = intent.getStringExtra(EXTRA_SCHEDULE_ID)
            val fireAtMillis = intent.getLongExtra(EXTRA_FIRE_AT_MILLIS, -1L)
            mainScope.launch {
                try {
                    if (!scheduleId.isNullOrBlank() && fireAtMillis > 0L) {
                        withContext(Dispatchers.IO) {
                            graph.scheduleManager.onAlarmFired(scheduleId, fireAtMillis)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Scheduled task handoff failed for $scheduleId", e)
                } finally {
                    activeHandoffs--
                    updateForeground()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun updateForeground() {
        val hasUnsettled = hasUnsettledApprovals(
            runner.pendingApprovals.value.keys,
            graph.approvalNotifications.settledApprovals.value,
        )
        if (activeHandoffs > 0 || runner.busy.value || hasUnsettled) {
            enterForeground(startedByCaller = false)
        } else {
            leaveForeground()
        }
    }

    private fun enterForeground(startedByCaller: Boolean) {
        if (foreground && !startedByCaller) return
        if (startedByCaller) {
            started = true
        } else if (!started) {
            attempt("start service") {
                startService(Intent(this, AgentService::class.java))
                started = true
            }
        }
        attempt("start foreground") {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
            foreground = true
        }
        attempt("acquire wake lock") {
            val lock = wakeLock ?: (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumynoid:task").apply { setReferenceCounted(false) }
            wakeLock = lock
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun leaveForeground() {
        if (!foreground && !started) return
        if (foreground) {
            foreground = false
            attempt("stop foreground") { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        }
        releaseWakeLock()
        if (started) {
            started = false
            attempt("stop self") { stopSelf() }
        }
    }

    private fun releaseWakeLock() {
        attempt("release wake lock") { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    private fun attempt(what: String, block: () -> Unit) {
        runCatching(block).onFailure { Log.w(TAG, "Could not $what", it) }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_task_running),
            NotificationManager.IMPORTANCE_LOW,
        )
        attempt("create notification channel") {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setContentTitle(getString(R.string.notification_task_running_title))
            .setContentText(getString(R.string.notification_task_running_text))
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "AgentService"
        private const val CHANNEL_ID = "task_running"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L
        const val EXTRA_SCHEDULE_ID = "schedule_id"
        const val EXTRA_FIRE_AT_MILLIS = "fire_at_millis"

        fun actionRunScheduled(context: Context): String = "${context.packageName}.action.RUN_SCHEDULED"

        fun scheduledRunIntent(context: Context, scheduleId: String, fireAtMillis: Long): Intent =
            Intent(context, AgentService::class.java)
                .setAction(actionRunScheduled(context))
                .putExtra(EXTRA_SCHEDULE_ID, scheduleId)
                .putExtra(EXTRA_FIRE_AT_MILLIS, fireAtMillis)
    }
}
