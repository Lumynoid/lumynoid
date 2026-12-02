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
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import dev.lusalhi.lumynoid.core.CompletedTask
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.Origin

internal enum class ScheduleResultKind {
    FINISHED,
    DECLINED,
    EXPIRED,
    FAILED,
    CANCELLED,
}

internal sealed interface ScheduleResultBody {
    data class Preview(val text: String) : ScheduleResultBody
    data class Resource(@StringRes val resId: Int) : ScheduleResultBody
}

internal fun scheduleResultKind(completed: CompletedTask): ScheduleResultKind = when {
    completed.cancelled -> ScheduleResultKind.CANCELLED
    completed.failureReason == FailureReason.APPROVAL_EXPIRED -> ScheduleResultKind.EXPIRED
    completed.failureReason == FailureReason.APPROVAL_DENIED -> ScheduleResultKind.DECLINED
    completed.failureReason != null -> ScheduleResultKind.FAILED
    completed.approvalDeclined -> ScheduleResultKind.DECLINED
    else -> ScheduleResultKind.FINISHED
}

@StringRes
internal fun scheduleResultTitleRes(kind: ScheduleResultKind): Int = when (kind) {
    ScheduleResultKind.FINISHED -> R.string.notification_task_result_title
    ScheduleResultKind.DECLINED -> R.string.notification_task_result_declined_title
    ScheduleResultKind.EXPIRED -> R.string.notification_task_result_expired_title
    ScheduleResultKind.FAILED -> R.string.notification_task_result_failed_title
    ScheduleResultKind.CANCELLED -> R.string.notification_task_result_cancelled_title
}

@StringRes
internal fun scheduleResultNamedTitleRes(kind: ScheduleResultKind): Int? = when (kind) {
    ScheduleResultKind.FINISHED -> null
    ScheduleResultKind.DECLINED -> R.string.notification_task_result_named_declined_title
    ScheduleResultKind.EXPIRED -> R.string.notification_task_result_named_expired_title
    ScheduleResultKind.FAILED -> R.string.notification_task_result_named_failed_title
    ScheduleResultKind.CANCELLED -> R.string.notification_task_result_named_cancelled_title
}

internal fun scheduleResultBody(completed: CompletedTask): ScheduleResultBody = when (scheduleResultKind(completed)) {
    ScheduleResultKind.FINISHED -> {
        val preview = completed.answerText?.let(::resultPreview).orEmpty()
        if (preview.isNotBlank()) ScheduleResultBody.Preview(preview)
        else ScheduleResultBody.Resource(R.string.notification_task_result_ready)
    }
    ScheduleResultKind.DECLINED -> {
        val preview = completed.answerText?.let(::resultPreview).orEmpty()
        if (preview.isNotBlank()) ScheduleResultBody.Preview(preview)
        else ScheduleResultBody.Resource(
            (completed.failureReason ?: FailureReason.APPROVAL_DENIED).messageRes(),
        )
    }
    ScheduleResultKind.EXPIRED -> ScheduleResultBody.Resource(
        (completed.failureReason ?: FailureReason.APPROVAL_EXPIRED).messageRes(),
    )
    ScheduleResultKind.FAILED -> ScheduleResultBody.Resource(
        (completed.failureReason ?: FailureReason.SERVER).messageRes(),
    )
    ScheduleResultKind.CANCELLED -> ScheduleResultBody.Resource(R.string.task_cancelled)
}

/** Posts `task_result` notifications for completed scheduled tasks and hands off the target chat in-process (AD-10). */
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
        createChannel()
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val notification = buildNotification(completed, title)
        try {
            manager.notify(completed.taskId, NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not post scheduled task result notification", e)
        }
    }

    private fun buildNotification(completed: CompletedTask, title: String?): Notification {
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
        val kind = scheduleResultKind(completed)
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val contentTitle = if (cleanTitle != null) {
            scheduleResultNamedTitleRes(kind)?.let { context.getString(it, cleanTitle) } ?: cleanTitle
        } else {
            context.getString(scheduleResultTitleRes(kind))
        }
        val body = when (val resolved = scheduleResultBody(completed)) {
            is ScheduleResultBody.Preview -> resolved.text
            is ScheduleResultBody.Resource -> context.getString(resolved.resId)
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setContentTitle(contentTitle)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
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
