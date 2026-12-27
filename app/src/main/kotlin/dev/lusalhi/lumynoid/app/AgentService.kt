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
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.TaskRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Exposes the process-scoped [TaskRunner] and keeps active answers streaming when the screen goes away (AD-2).
 *
 * The service is a bound service while idle. Only while the runner is busy (a task queued or
 * running), an incoming scheduled-task handoff is in flight, pending approval notifications
 * have not yet settled, a background process is RUNNING (AD-29), or a connector's sign-in waits
 * for the browser (AD-38) does it start foreground
 * with its single notification and hold a partial wake lock; when all clear it drops the
 * foreground state, wake lock, and started service (C5). The notification is the `task_running`
 * one while a task is active, with a line for the process count, otherwise the `background_process`
 * one; it carries Stop all while any process runs. The wake lock is renewed before its timeout.
 * Failing to go foreground is logged and never stops the task.
 */
class AgentService : Service() {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var graph: AppGraph
    private lateinit var runner: TaskRunner
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private var foreground = false
    private var activeHandoffs = 0
    private var postedPlan: ForegroundPlan? = null
    private var wakeLockRenewal: Job? = null

    inner class LocalBinder : Binder() {
        val runner: TaskRunner get() = this@AgentService.runner
        val approvals: ApprovalPort get() = runner
    }

    override fun onCreate() {
        super.onCreate()
        graph = (application as LumynoidApp).graph
        runner = graph.runner
        createChannels()
        mainScope.launch {
            combine(
                runner.busy,
                runner.pendingApprovals,
                graph.approvalNotifications.settledApprovals,
                graph.backgroundProcesses.processes,
                graph.connectors.signingIn,
            ) { _, _, _, _, _ -> }.collect { updateForeground() }
        }
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == actionStopAll(this)) {
            // Only the notification's own immutable PendingIntent reaches this: the service is not exported. The started
            // flag lets leaveForeground stop the service once the last process is gone.
            started = true
            mainScope.launch { graph.backgroundProcesses.stopAll(StopReason.USER) }
            return START_NOT_STICKY
        }
        if (intent?.action == actionRunScheduled(this)) {
            // Enter foreground immediately because ScheduleAlarmReceiver or ScheduleLifecycleReceiver launched via startForegroundService.
            activeHandoffs++
            enterForeground(startedByCaller = true)
            val scheduleId = intent.getStringExtra(EXTRA_SCHEDULE_ID)
            val fireAtMillis = intent.getLongExtra(EXTRA_FIRE_AT_MILLIS, -1L)
            mainScope.launch {
                try {
                    if (!scheduleId.isNullOrBlank() && fireAtMillis > 0L) {
                        withContext(graph.io) {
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
        wakeLockRenewal?.cancel()
        mainScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun updateForeground() {
        val plan = currentPlan()
        if (plan.foreground) {
            enterForeground(startedByCaller = false, plan)
        } else {
            leaveForeground()
        }
    }

    private fun enterForeground(startedByCaller: Boolean, plan: ForegroundPlan = currentPlan()) {
        // Already foreground with the same notification: nothing to do. A changed task state or process count re-posts it.
        if (foreground && !startedByCaller && plan == postedPlan) return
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
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(plan), type)
            foreground = true
            postedPlan = plan
        }
        acquireWakeLock()
        if (foreground && wakeLockRenewal?.isActive != true) {
            // The wake lock times out after an hour; renew it well before, for as long as the service stays foreground.
            wakeLockRenewal = mainScope.launch {
                while (true) {
                    delay(WAKE_LOCK_RENEW_MILLIS)
                    if (foreground) acquireWakeLock()
                }
            }
        }
    }

    /** What tasks, approvals, handoffs and background processes need from the service right now. */
    private fun currentPlan(): ForegroundPlan = foregroundPlan(
        activeHandoffs, runner.busy.value,
        hasUnsettledApprovals(runner.pendingApprovals.value.keys, graph.approvalNotifications.settledApprovals.value),
        runningCount(graph.backgroundProcesses.processes.value),
        graph.connectors.signingIn.value,
    )

    private fun acquireWakeLock() {
        attempt("acquire wake lock") {
            val lock = wakeLock ?: (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumynoid:task").apply { setReferenceCounted(false) }
            wakeLock = lock
            lock.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
        }
    }

    private fun leaveForeground() {
        if (!foreground && !started) return
        wakeLockRenewal?.cancel()
        wakeLockRenewal = null
        postedPlan = null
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

    private fun createChannels() {
        attempt("create notification channels") {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_task_running), NotificationManager.IMPORTANCE_LOW),
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    PROCESS_CHANNEL_ID, getString(R.string.notification_channel_background_process), NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun buildNotification(plan: ForegroundPlan): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val processes = if (plan.runningProcesses > 0) {
            resources.getQuantityString(R.plurals.notification_background_process_count, plan.runningProcesses, plan.runningProcesses)
        } else {
            null
        }
        val onlySignIn = plan.signingIn && !plan.taskActive && processes == null
        val builder = NotificationCompat.Builder(this, if (plan.taskActive || onlySignIn) CHANNEL_ID else PROCESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setOngoing(true)
            .setContentIntent(open)
        if (plan.taskActive) {
            builder.setContentTitle(getString(R.string.notification_task_running_title))
                .setContentText(getString(R.string.notification_task_running_text))
            if (processes != null) builder.setSubText(processes)
        } else if (onlySignIn) {
            builder.setContentTitle(getString(R.string.notification_task_running_title))
                .setContentText(getString(R.string.notification_sign_in_text))
        } else {
            builder.setContentTitle(getString(R.string.notification_background_process_title)).setContentText(processes)
        }
        if (processes != null) {
            // An explicit, immutable intent to this unexported service, with its own request code.
            val stopAll = PendingIntent.getService(
                this,
                REQUEST_STOP_ALL,
                Intent(this, AgentService::class.java).setAction(actionStopAll(this)),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, getString(R.string.notification_background_process_stop_all), stopAll)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "AgentService"
        private const val CHANNEL_ID = "task_running"
        private const val PROCESS_CHANNEL_ID = "background_process"
        private const val NOTIFICATION_ID = 1
        private const val REQUEST_STOP_ALL = 1
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 60 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MILLIS = 50 * 60 * 1000L
        const val EXTRA_SCHEDULE_ID = "schedule_id"
        const val EXTRA_FIRE_AT_MILLIS = "fire_at_millis"

        fun actionRunScheduled(context: Context): String = "${context.packageName}.action.RUN_SCHEDULED"

        fun actionStopAll(context: Context): String = "${context.packageName}.action.STOP_ALL_PROCESSES"

        fun scheduledRunIntent(context: Context, scheduleId: String, fireAtMillis: Long): Intent =
            Intent(context, AgentService::class.java)
                .setAction(actionRunScheduled(context))
                .putExtra(EXTRA_SCHEDULE_ID, scheduleId)
                .putExtra(EXTRA_FIRE_AT_MILLIS, fireAtMillis)
    }
}
