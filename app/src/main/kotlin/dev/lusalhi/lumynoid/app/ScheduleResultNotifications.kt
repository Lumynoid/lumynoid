package dev.lusalhi.lumynoid.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.lusalhi.lumynoid.core.CompletedTask
import dev.lusalhi.lumynoid.core.Origin

/** Posts `task_result` notifications for finished scheduled tasks and hands off the target chat in-process (AD-10). */
internal class ScheduleResultNotifications(private val context: Context) {
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))

    @Volatile
    var openedConversationId: String? = null

    fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_task_result),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        runCatching { manager.createNotificationChannel(channel) }
            .onFailure { Log.w(TAG, "Could not create task_result notification channel", it) }
    }

    fun notifyCompleted(completed: CompletedTask, title: String? = null) {
        if (completed.origin !is Origin.Scheduled) return
        if (completed.failureReason != null || completed.cancelled) return
        val answer = completed.answerText ?: return
        createChannel()
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val notification = buildNotification(completed, title, answer)
        try {
            manager.notify(completed.taskId, NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not post scheduled task result notification", e)
        }
    }

    private fun buildNotification(completed: CompletedTask, title: String?, answer: String): Notification {
        val intent = Intent(context, ResultLinkActivity::class.java)
            .setIdentifier(completed.taskId)
            .putExtra(EXTRA_CONVERSATION_ID, completed.conversationId)
            .putExtra(EXTRA_TASK_ID, completed.taskId)
        val open = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val contentTitle = title?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.notification_task_result_title)
        val preview = resultPreview(answer)
            .ifBlank { context.getString(R.string.notification_task_result_ready) }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setContentTitle(contentTitle)
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "task_result"
        const val NOTIFICATION_ID = 3
        private const val TAG = "ScheduleResultNotif"
    }
}

/** Private deep-link trampoline opening the scheduled task's result conversation on cold or warm start (AD-10). */
class ResultLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
        if (!conversationId.isNullOrBlank()) {
            val graph = (application as LumynoidApp).graph
            graph.scheduleResultNotifications.openedConversationId = conversationId
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}

internal fun resultPreview(answer: String, maxChars: Int = RESULT_PREVIEW_MAX_CHARS): String {
    val collapsed = answer.trim().replace(Regex("\\s+"), " ")
    if (collapsed.length <= maxChars) return collapsed
    return collapsed.take(maxChars).trimEnd() + "…"
}

private const val RESULT_PREVIEW_MAX_CHARS = 200
private const val EXTRA_CONVERSATION_ID = "conversation_id"
private const val EXTRA_TASK_ID = "task_id"
