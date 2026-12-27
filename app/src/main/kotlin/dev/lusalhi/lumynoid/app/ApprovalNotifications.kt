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
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.TaskRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ApprovalTarget(
    val taskId: String,
    val eventId: String,
    val conversationId: String? = null,
) {
    fun matches(approval: PendingApproval) = approval.event.taskId == taskId && approval.event.id == eventId
}

internal sealed interface ApprovalNavigation {
    data class FocusCard(val conversationId: String, val eventId: String) : ApprovalNavigation
    data class OpenConversation(val conversationId: String) : ApprovalNavigation
}

internal fun resolveApprovalNavigation(
    target: ApprovalTarget,
    pendingApprovals: Map<String, PendingApproval>,
): ApprovalNavigation? {
    val approval = pendingApprovals[target.eventId]
    if (approval != null) {
        return if (target.matches(approval)) {
            ApprovalNavigation.FocusCard(approval.conversationId, target.eventId)
        } else {
            null
        }
    }
    val fallbackConversationId = target.conversationId?.takeIf { it.isNotBlank() } ?: return null
    return ApprovalNavigation.OpenConversation(fallbackConversationId)
}

internal data class ApprovalNotificationContent(
    val title: String,
    val text: String,
)

internal fun approvalNotificationContent(
    origin: Origin,
    scheduleTitle: String?,
    toolTitleText: String,
    userTitle: String,
    scheduledTitle: String,
    scheduledNamedTitle: (String) -> String,
): ApprovalNotificationContent {
    val cleanScheduleTitle = scheduleTitle?.trim()?.takeIf { it.isNotEmpty() }
    val title = when (origin) {
        Origin.User, is Origin.Continue, is Origin.Goal, is Origin.Canvas, is Origin.Form -> userTitle
        is Origin.Scheduled -> if (cleanScheduleTitle != null) {
            scheduledNamedTitle(cleanScheduleTitle)
        } else {
            scheduledTitle
        }
    }
    return ApprovalNotificationContent(title = title, text = toolTitleText)
}

/**
 * What the notifications follow: no approvals at all until recovery is done, then the approvals. Before that the approvals are
 * still empty, and a notification of a card that comes back is not stale (AD-22): cancelling it would take away the way back.
 */
internal fun approvalsAfterRecovery(runner: TaskRunner): Flow<Map<String, PendingApproval>> = flow {
    runner.awaitRecovery()
    emitAll(runner.pendingApprovals)
}

/** Where a tapped notification leads: nothing is read before recovery is done, so a card that came back is found (AD-22). */
internal suspend fun resolveTappedApproval(runner: TaskRunner, target: ApprovalTarget): ApprovalNavigation? {
    runner.awaitRecovery()
    return resolveApprovalNavigation(target, runner.pendingApprovals.value)
}

internal fun hasUnsettledApprovals(pendingIds: Set<String>, settledIds: Set<String>): Boolean =
    pendingIds.any { it !in settledIds }

/** Lives with the runner, not the foreground service. The private entry point hands off only in-process. */
internal class ApprovalNotifications(
    private val context: Context,
    private val scheduleTitle: suspend (String) -> String? = { null },
) {
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val permissionChecks = MutableStateFlow(0L)
    private val _settledApprovals = MutableStateFlow<Set<String>>(emptySet())
    internal val settledApprovals: StateFlow<Set<String>> = _settledApprovals.asStateFlow()

    @Volatile
    var openedTarget: ApprovalTarget? = null

    fun refreshPermission() {
        permissionChecks.update { it + 1L }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.notification_channel_approval),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        runCatching { manager.createNotificationChannel(channel) }
            .onFailure { Log.w(TAG, "Could not create task_approval notification channel", it) }
    }

    private fun isPostingAllowed(): Boolean =
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun observe(runner: TaskRunner, scope: CoroutineScope) {
        scope.launch {
            createChannel()
            val posted = runCatching {
                manager.activeNotifications.filter { it.id == ID }.mapNotNull { it.tag }.toMutableSet()
            }.getOrElse { mutableSetOf() }
            combine(approvalsAfterRecovery(runner), permissionChecks) { pending, _ -> pending }.collect { pending ->
                try {
                    createChannel()
                    val allowed = isPostingAllowed()
                    val tags = posted.iterator()
                    while (tags.hasNext()) {
                        val tag = tags.next()
                        if (!allowed || tag !in pending) {
                            manager.cancel(tag, ID)
                            tags.remove()
                        }
                    }
                    if (allowed) {
                        for ((tag, approval) in pending) {
                            if (tag in posted) continue
                            val built = notification(approval)
                            if (tag !in runner.pendingApprovals.value) continue
                            try {
                                manager.notify(tag, ID, built)
                                posted.add(tag)
                            } catch (e: SecurityException) {
                                Log.w(TAG, "Could not post approval notification", e)
                            }
                        }
                    }
                } finally {
                    _settledApprovals.value = pending.keys.toSet()
                }
            }
        }
    }

    private suspend fun notification(approval: PendingApproval): Notification {
        val event = approval.event
        val intent = Intent(context, ApprovalLinkActivity::class.java)
            .setIdentifier(event.id) // PendingIntent identity ignores extras.
            .putExtra(EXTRA_TASK, event.taskId)
            .putExtra(EXTRA_EVENT, event.id)
            .putExtra(EXTRA_CONVERSATION, approval.conversationId)
        val open = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val resolvedScheduleTitle = when (val origin = approval.origin) {
            Origin.User, is Origin.Continue, is Origin.Goal, is Origin.Canvas, is Origin.Form -> null
            is Origin.Scheduled -> try {
                scheduleTitle(origin.scheduleId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val content = approvalNotificationContent(
            origin = approval.origin,
            scheduleTitle = resolvedScheduleTitle,
            toolTitleText = toolTitleText(event.approval.call.description, context::getString),
            userTitle = context.getString(R.string.notification_approval_title),
            scheduledTitle = context.getString(R.string.notification_approval_scheduled_title),
            scheduledNamedTitle = { name ->
                context.getString(R.string.notification_approval_scheduled_named_title, name)
            },
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_task)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .build()
    }

    private companion object {
        const val CHANNEL = "task_approval"
        const val ID = 2
        const val TAG = "ApprovalNotifications"
    }
}

class ApprovalLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val taskId = intent.getStringExtra(EXTRA_TASK)
        val eventId = intent.getStringExtra(EXTRA_EVENT)
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION)?.takeIf { it.isNotBlank() }
        if (taskId != null && eventId != null) {
            val graph = (application as LumynoidApp).graph
            graph.approvalNotifications.openedTarget = ApprovalTarget(taskId, eventId, conversationId)
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}

private const val EXTRA_TASK = "task_id"
private const val EXTRA_EVENT = "event_id"
private const val EXTRA_CONVERSATION = "conversation_id"
