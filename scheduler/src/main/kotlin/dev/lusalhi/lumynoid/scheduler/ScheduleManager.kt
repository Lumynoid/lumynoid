package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RearmResult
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val systemZone: () -> ZoneId = ZoneId::systemDefault,
) : SchedulerPort {

    private val rearmMutex = Mutex()

    private sealed interface PlannedAction {
        data class Cancel(val scheduleId: String) : PlannedAction
        data class CatchUpOnce(val scheduleId: String, val missedSlot: Long) : PlannedAction
        data class ArmFuture(
            val task: ScheduledTask,
            val updatedSchedule: TaskSchedule,
            val nextFireAtMillis: Long,
            val missedSlot: Long?,
        ) : PlannedAction
    }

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
        val fireAtMillis = ScheduleCalculator.nextFireAt(schedule, now)
            ?: return ScheduleCreateResult.InvalidInput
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
                runCatching { store.delete(task.id) }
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
     * Handles an exact alarm or catch-up handoff from `AgentService` (AD-2, AD-16).
     * Submits with durable `runKey = "$scheduleId:$fireAtMillis"`, then under [NonCancellable]
     * and [rearmMutex] reloads the latest persisted row and either disables one-shot rows or
     * persists and arms the next future fire for recurring schedules.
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
            withContext(NonCancellable) {
                rearmMutex.withLock {
                    val latest = store.get(scheduleId) ?: return@withLock
                    if (latest.schedule is TaskSchedule.Once) {
                        runCatching { store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null) }
                    }
                }
            }
            return null
        }
        withContext(NonCancellable) {
            rearmMutex.withLock {
                val latest = store.get(scheduleId) ?: return@withLock
                if (!latest.enabled) return@withLock
                when (val schedule = latest.schedule) {
                    is TaskSchedule.Once -> {
                        store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null)
                    }
                    is TaskSchedule.Daily, is TaskSchedule.Weekly -> {
                        val afterMillis = maxOf(clock.nowMillis(), fireAtMillis)
                        val nextFire = ScheduleCalculator.nextFireAt(schedule, afterMillis)
                        if (nextFire != null) {
                            store.updateEnabled(scheduleId, enabled = true, nextFireAtMillis = nextFire)
                            if (alarms.canScheduleExactAlarms()) {
                                try {
                                    alarms.scheduleExact(scheduleId, nextFire)
                                } catch (_: SecurityException) {
                                    // Permission revoked between check and arm; never fall back to inexact alarms (C3).
                                }
                            }
                        }
                    }
                }
            }
        }
        return taskId
    }

    /**
     * Reconciles all enabled schedules on reboot, update, clock/timezone/permission change,
     * startup, or target-lifecycle checks (AD-16, AD-24).
     */
    override suspend fun rearmAll(
        updateSystemZone: Boolean,
        targetGate: suspend (ScheduledTask) -> Boolean,
    ): RearmResult = rearmAll(
        updateSystemZone = updateSystemZone,
        overrideZoneId = null,
        targetGate = targetGate,
    )

    /**
     * Reconciles all enabled schedules with an optional explicit [overrideZoneId] (e.g. from the
     * `ACTION_TIMEZONE_CHANGED` `"time-zone"` extra) so timezone shifts do not read a stale default cache.
     */
    suspend fun rearmAll(
        updateSystemZone: Boolean,
        overrideZoneId: String?,
        targetGate: suspend (ScheduledTask) -> Boolean = { true },
    ): RearmResult = rearmMutex.withLock {
        val enabledTasks = store.listEnabled()
        val now = clock.nowMillis()
        val effectiveZoneId = overrideZoneId?.takeIf(ScheduleCalculator::isValidZoneId) ?: systemZone().id

        if (!alarms.canScheduleExactAlarms()) {
            for (task in enabledTasks) {
                alarms.cancel(task.id)
                if (updateSystemZone && targetGate(task)) {
                    val shifted = ScheduleCalculator.withRecurringZone(task.schedule, effectiveZoneId)
                    if (shifted != task.schedule) {
                        val recomputed = ScheduleCalculator.nextFireAt(shifted, now)
                        if (recomputed != null) {
                            store.updateSchedule(task.id, shifted, recomputed)
                        }
                    }
                }
            }
            return@withLock revokedResult(enabledTasks)
        }

        // Phase 1: plan actions and arm all future alarms with zero DB writes. If any arm throws
        // SecurityException, cancel all alarms and abort so overdue rows remain recoverable.
        val actions = ArrayList<PlannedAction>(enabledTasks.size)
        for (task in enabledTasks) {
            if (!targetGate(task)) {
                actions += PlannedAction.Cancel(task.id)
                continue
            }
            val currentNext = task.nextFireAtMillis
            val missedSlot = ScheduleCalculator.latestMissedSlot(task.schedule, currentNext, now)
            when (val schedule = task.schedule) {
                is TaskSchedule.Once -> {
                    actions += when {
                        missedSlot != null -> PlannedAction.CatchUpOnce(task.id, missedSlot)
                        currentNext != null && currentNext > now ->
                            PlannedAction.ArmFuture(task, schedule, currentNext, missedSlot = null)
                        else -> PlannedAction.Cancel(task.id)
                    }
                }
                is TaskSchedule.Daily, is TaskSchedule.Weekly -> {
                    val updatedSchedule = if (updateSystemZone) {
                        ScheduleCalculator.withRecurringZone(schedule, effectiveZoneId)
                    } else {
                        schedule
                    }
                    val nextFire = ScheduleCalculator.nextFireAt(updatedSchedule, now)
                    actions += if (nextFire == null) {
                        PlannedAction.Cancel(task.id)
                    } else {
                        PlannedAction.ArmFuture(task, updatedSchedule, nextFire, missedSlot)
                    }
                }
            }
        }

        for (action in actions) {
            if (action is PlannedAction.ArmFuture) {
                if (!armOrAbort(action.task.id, action.nextFireAtMillis, enabledTasks)) {
                    return@withLock revokedResult(enabledTasks)
                }
            }
        }

        // Phase 2: arming succeeded; cancel non-armed alarms, persist Daily/Weekly updates, and emit catch-ups.
        var armedCount = 0
        var cancelledCount = 0
        val catchUps = mutableListOf<CatchUpRun>()

        for (action in actions) {
            when (action) {
                is PlannedAction.Cancel -> {
                    alarms.cancel(action.scheduleId)
                    cancelledCount++
                }
                is PlannedAction.CatchUpOnce -> {
                    alarms.cancel(action.scheduleId)
                    // Keep Once row's nextFireAtMillis untouched until onAlarmFired disables it so
                    // catch-up stays retryable across dispatch failure or process death (deduped via runKey).
                    catchUps += CatchUpRun(action.scheduleId, action.missedSlot)
                }
                is PlannedAction.ArmFuture -> {
                    armedCount++
                    val task = action.task
                    if (task.schedule is TaskSchedule.Daily || task.schedule is TaskSchedule.Weekly) {
                        if (action.updatedSchedule != task.schedule) {
                            store.updateSchedule(task.id, action.updatedSchedule, action.nextFireAtMillis)
                        } else if (action.nextFireAtMillis != task.nextFireAtMillis) {
                            store.updateEnabled(task.id, enabled = true, nextFireAtMillis = action.nextFireAtMillis)
                        }
                    }
                    if (action.missedSlot != null) {
                        catchUps += CatchUpRun(task.id, action.missedSlot)
                    }
                }
            }
        }

        RearmResult(
            exactAlarmAllowed = true,
            armedCount = armedCount,
            cancelledCount = cancelledCount,
            catchUps = catchUps,
        )
    }

    private fun armOrAbort(scheduleId: String, triggerAtMillis: Long, allEnabled: List<ScheduledTask>): Boolean =
        try {
            alarms.scheduleExact(scheduleId, triggerAtMillis)
            true
        } catch (_: SecurityException) {
            for (task in allEnabled) {
                alarms.cancel(task.id)
            }
            false
        }

    private fun revokedResult(allEnabled: List<ScheduledTask>): RearmResult = RearmResult(
        exactAlarmAllowed = false,
        armedCount = 0,
        cancelledCount = allEnabled.size,
        catchUps = emptyList(),
    )

    companion object {
        fun runKeyFor(scheduleId: String, fireAtMillis: Long): String = "$scheduleId:$fireAtMillis"
    }
}
