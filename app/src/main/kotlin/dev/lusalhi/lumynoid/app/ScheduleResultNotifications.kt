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
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ScheduleOutcome
import dev.lusalhi.lumynoid.core.ScheduleRun
import dev.lusalhi.lumynoid.core.ScheduleRuns
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.CancellationException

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

/** The last result of a schedule as its row shows it (AD-34). */
internal data class ScheduleRunView(
    @StringRes val outcome: Int,
    val body: ScheduleResultBody,
    /** What the rule decided, not proof of delivery: Android may hide the app's notifications. */
    @StringRes val notification: Int,
    val commandsWithoutCard: Int,
)

/** The agent's own summary is shown only for a run that finished; any other end speaks for itself. */
internal fun scheduleRunView(run: ScheduleRun): ScheduleRunView {
    val kind = scheduleResultKind(run.completed)
    val report = run.report.takeIf { kind == ScheduleResultKind.FINISHED }
    return ScheduleRunView(
        outcome = when (kind) {
            ScheduleResultKind.FINISHED -> report?.outcome?.labelRes() ?: R.string.schedule_run_finished
            ScheduleResultKind.DECLINED -> R.string.schedule_run_declined
            ScheduleResultKind.EXPIRED -> R.string.schedule_run_expired
            ScheduleResultKind.FAILED -> R.string.schedule_run_failed
            ScheduleResultKind.CANCELLED -> R.string.schedule_run_stopped
        },
        body = report?.let { ScheduleResultBody.Preview(resultPreview(it.summary)) } ?: scheduleResultBody(run.completed),
        notification = if (run.completed.silent) R.string.schedule_run_silent else R.string.schedule_run_notified,
        commandsWithoutCard = run.commandsWithoutCard,
    )
}

/**
 * The last ended run of each schedule, by schedule ID, from [chats] (schedule ID to conversation ID) and the log [history] reads. A
 * schedule that has no ended run, or whose log cannot be read, has no entry.
 */
internal suspend fun readLastRuns(
    chats: List<Pair<String, String>>,
    history: suspend (String) -> List<TaskEvent>,
): Map<String, ScheduleRun> = buildMap {
    for ((scheduleId, conversationId) in chats) {
        val run = try {
            ScheduleRuns.lastEnded(history(conversationId), conversationId, scheduleId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (run != null) put(scheduleId, run)
    }
}

@StringRes
internal fun ScheduleOutcome.labelRes(): Int = when (this) {
    ScheduleOutcome.CHANGED -> R.string.schedule_outcome_changed
    ScheduleOutcome.UNCHANGED -> R.string.schedule_outcome_unchanged
    ScheduleOutcome.ACTION_NEEDED -> R.string.schedule_outcome_action_needed
}

/** The notification title of a goal that ended by itself or by a problem; the runner never announces a goal the user stopped (AD-35). */
@StringRes
internal fun goalNotificationTitleRes(status: GoalStatus): Int = when (status) {
    GoalStatus.DONE -> R.string.notification_goal_done
    GoalStatus.BLOCKED -> R.string.notification_goal_blocked
    GoalStatus.LIMIT_REACHED -> R.string.notification_goal_limit
    GoalStatus.PAUSED, GoalStatus.ACTIVE, GoalStatus.STOPPED -> R.string.notification_goal_paused
}

/** The text under the title: the agent's own words when it gave any, else a preview of the goal. */
internal fun goalNotificationBody(goal: ProjectGoal): String? =
    (goal.reason?.takeIf { it.isNotBlank() } ?: goal.text).let(::resultPreview).takeIf { it.isNotBlank() }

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

    /** Posts nothing for a run that found nothing new (AD-34); its result is in the conversation and under Scheduled tasks. */
    fun notifyCompleted(completed: CompletedTask, title: String? = null) {
        if (completed.origin !is Origin.Scheduled || completed.silent) return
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

    /** One notification when a goal is done, blocked, paused by a problem or at its limit; a tap opens the goal's chat (AD-35). */
    fun notifyGoalEnded(goal: ProjectGoal) {
        if (goal.status == GoalStatus.ACTIVE || goal.status == GoalStatus.STOPPED) return
        createChannel()
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val intent = Intent(context, ResultLinkActivity::class.java)
            .setIdentifier("goal:${goal.id}")
            .putExtra(EXTRA_CONVERSATION_ID, goal.conversationId)
        val open = PendingIntent.getActivity(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = goalNotificationBody(goal) ?: context.getString(R.string.notification_goal_open)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setContentTitle(context.getString(goalNotificationTitleRes(goal.status)))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .build()
        try {
            manager.notify("goal:${goal.id}", NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not post goal notification", e)
        }
    }

    private fun buildNotification(completed: CompletedTask, title: String?): Notification {
        val intent = Intent(context, ResultLinkActivity::class.java)
            .setIdentifier(completed.taskId)
            .putExtra(EXTRA_CONVERSATION_ID, completed.conversationId)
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
