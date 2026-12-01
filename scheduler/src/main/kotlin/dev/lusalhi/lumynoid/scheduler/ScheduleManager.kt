package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.ScheduledTaskStore
import dev.lusalhi.lumynoid.core.SchedulerPort
import dev.lusalhi.lumynoid.core.SystemClock
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.UuidV7
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * Owns [ScheduledTask] writes and exact-alarm handoff into [TaskRunner] (AD-5, AD-16).
 * Never invokes `LlmPort` directly (AD-2).
 */
class ScheduleManager(
    private val store: ScheduledTaskStore,
    private val conversations: ConversationPort,
    private val alarms: AlarmScheduler,
    private val submitScheduled: suspend (TaskRequest, String) -> String?,
    private val clock: Clock = SystemClock,
    private val ids: IdGenerator = UuidV7,
) : SchedulerPort {

    override fun canScheduleExactAlarms(): Boolean = alarms.canScheduleExactAlarms()

    override fun observeAll(): Flow<List<ScheduledTask>> = store.observeAll()

    override suspend fun create(
        prompt: String,
        schedule: TaskSchedule,
        projectId: String?,
    ): ScheduleCreateResult {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) return ScheduleCreateResult.InvalidInput
        val now = clock.nowMillis()
        val fireAtMillis = when (schedule) {
            is TaskSchedule.Once -> {
                if (!isValidZoneId(schedule.zoneId)) return ScheduleCreateResult.InvalidInput
                if (schedule.triggerAtMillis <= now) return ScheduleCreateResult.InvalidInput
                schedule.triggerAtMillis
            }
        }
        if (!alarms.canScheduleExactAlarms()) return ScheduleCreateResult.ExactAlarmPermissionRequired

        val conversation = try {
            conversations.create(cleanPrompt, projectId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            return ScheduleCreateResult.ProjectUnavailable
        }

        val task = ScheduledTask(
            id = ids.next(),
            prompt = cleanPrompt,
            schedule = schedule,
            conversationId = conversation.id,
            projectId = projectId,
            enabled = true,
            nextFireAtMillis = fireAtMillis,
            createdAt = now,
        )
        try {
            store.insert(task)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                runCatching { conversations.delete(conversation.id) }
            }
            throw e
        }
        try {
            alarms.scheduleExact(task.id, fireAtMillis)
        } catch (e: SecurityException) {
            withContext(NonCancellable) {
                runCatching { store.delete(task.id) }
                runCatching { conversations.delete(conversation.id) }
            }
            return ScheduleCreateResult.ExactAlarmPermissionRequired
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                runCatching { store.delete(task.id) }
                runCatching { conversations.delete(conversation.id) }
            }
            throw e
        }
        return ScheduleCreateResult.Created(task)
    }

    /**
     * Handles an exact alarm broadcast from `AgentService` (AD-2, AD-16).
     * Submits with durable `runKey = "$scheduleId:$fireAtMillis"` and disables one-shot schedules.
     */
    suspend fun onAlarmFired(scheduleId: String, fireAtMillis: Long): String? {
        if (scheduleId.isBlank() || fireAtMillis <= 0L) return null
        val scheduled = store.get(scheduleId) ?: return null
        if (!scheduled.enabled) return null
        val runKey = runKeyFor(scheduleId, fireAtMillis)
        val request = TaskRequest(
            origin = Origin.Scheduled(scheduleId),
            conversationId = scheduled.conversationId,
            input = scheduled.prompt,
        )
        val taskId = try {
            submitScheduled(request, runKey)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            if (scheduled.schedule is TaskSchedule.Once) {
                runCatching { store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null) }
            }
            return null
        }
        when (scheduled.schedule) {
            is TaskSchedule.Once -> store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null)
        }
        return taskId
    }

    private fun isValidZoneId(zoneId: String): Boolean =
        zoneId.isNotBlank() && runCatching { ZoneId.of(zoneId) }.isSuccess

    companion object {
        fun runKeyFor(scheduleId: String, fireAtMillis: Long): String = "$scheduleId:$fireAtMillis"
    }
}
