package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RearmResult
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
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
    private val withTargetLifecycle: suspend (suspend () -> Unit) -> Unit = { it() },
    private val isProjectActive: suspend (String) -> Boolean = { true },
    private val onScheduleCreated: (ScheduledTask, Boolean) -> Unit = { _, _ -> },
) : SchedulerPort {

    private val rearmMutex = Mutex()

    /**
     * Global lock order: target lifecycle (`admissionLock`) outer -> [rearmMutex] inner (AD-16, AD-27).
     * Never call `conversations.create`/`delete` or `submitScheduled` inside this block.
     */
    private suspend fun <T> withLifecycleAndRearmLock(block: suspend () -> T): T {
        var result: Any? = null
        withTargetLifecycle {
            rearmMutex.withLock {
                result = block()
            }
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private suspend fun isTargetActive(projectId: String?): Boolean =
        projectId == null || isProjectActive(projectId)

    private suspend fun isTargetActive(task: ScheduledTask): Boolean {
        if (!isTargetActive(task.projectId)) return false
        val workspace = conversations.workspace(task.conversationId) ?: return false
        val workspaceProjectId = (workspace as? ConversationWorkspace.Project)?.projectId
        return workspaceProjectId == null || isProjectActive(workspaceProjectId)
    }

    private sealed interface PlannedAction {
        data class Cancel(val scheduleId: String) : PlannedAction
        data class DisableExpiredPausedOnce(val scheduleId: String) : PlannedAction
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
        if (!isTargetActive(projectId)) return ScheduleCreateResult.ProjectUnavailable

        val conversation = try {
            conversations.create(cleanPrompt, projectId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            return ScheduleCreateResult.ProjectUnavailable
        }

        val baseTask = ScheduledTask(
            id = ids.next(),
            prompt = cleanPrompt,
            schedule = schedule,
            conversationId = conversation.id,
            projectId = projectId,
            enabled = true,
            nextFireAtMillis = fireAtMillis,
            createdAt = now,
        )
        var result: ScheduleCreateResult? = null
        try {
            result = withLifecycleAndRearmLock {
                if (!isTargetActive(projectId)) {
                    return@withLifecycleAndRearmLock ScheduleCreateResult.ProjectUnavailable
                }
                if (!alarms.canScheduleExactAlarms()) {
                    val pausedTask = baseTask.copy(nextFireAtMillis = null)
                    try {
                        store.insert(pausedTask)
                    } catch (e: Throwable) {
                        withContext(NonCancellable) {
                            runCatching { store.delete(pausedTask.id) }
                        }
                        throw e
                    }
                    return@withLifecycleAndRearmLock ScheduleCreateResult.Created(
                        task = pausedTask,
                        pausedForPermission = true,
                    )
                }
                try {
                    store.insert(baseTask)
                } catch (e: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { store.delete(baseTask.id) }
                    }
                    throw e
                }
                try {
                    alarms.scheduleExact(baseTask.id, fireAtMillis)
                    ScheduleCreateResult.Created(baseTask, pausedForPermission = false)
                } catch (_: SecurityException) {
                    val pausedTask = baseTask.copy(nextFireAtMillis = null)
                    try {
                        store.updateEnabled(baseTask.id, enabled = true, nextFireAtMillis = null)
                    } catch (e: Throwable) {
                        withContext(NonCancellable) {
                            runCatching { store.delete(baseTask.id) }
                        }
                        throw e
                    }
                    ScheduleCreateResult.Created(pausedTask, pausedForPermission = true)
                } catch (e: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { store.delete(baseTask.id) }
                    }
                    throw e
                }
            }
        } finally {
            if (result !is ScheduleCreateResult.Created) {
                // Roll back the result conversation outside both locks so deleteWhenIdle never re-enters admissionLock.
                withContext(NonCancellable) {
                    runCatching { conversations.delete(conversation.id) }
                }
            }
        }
        val finalResult = checkNotNull(result)
        if (finalResult is ScheduleCreateResult.Created) {
            onScheduleCreated(finalResult.task, finalResult.pausedForPermission)
        }
        return finalResult
    }

    override suspend fun update(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
    ): ScheduleUpdateResult = withLifecycleAndRearmLock {
        val existing = store.get(id) ?: return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
        if (!isTargetActive(existing)) {
            alarms.cancel(existing.id)
            return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
        }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) return@withLifecycleAndRearmLock ScheduleUpdateResult.InvalidInput
        val now = clock.nowMillis()
        val computedNextFire = ScheduleCalculator.nextFireAt(schedule, now)
            ?: return@withLifecycleAndRearmLock ScheduleUpdateResult.InvalidInput
        if (existing.enabled) {
            val armed = if (alarms.canScheduleExactAlarms()) {
                try {
                    alarms.scheduleExact(existing.id, computedNextFire)
                    true
                } catch (_: SecurityException) {
                    alarms.cancel(existing.id)
                    false
                }
            } else {
                alarms.cancel(existing.id)
                false
            }
            val persistedNextFire = if (armed) computedNextFire else null
            val persisted = try {
                store.updateDetails(
                    id = existing.id,
                    prompt = cleanPrompt,
                    schedule = schedule,
                    enabled = true,
                    nextFireAtMillis = persistedNextFire,
                )
            } catch (e: Throwable) {
                withContext(NonCancellable) { rollbackAlarm(existing) }
                throw e
            }
            if (!persisted) {
                alarms.cancel(existing.id)
                return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
            }
            ScheduleUpdateResult.Updated(
                task = existing.copy(
                    prompt = cleanPrompt,
                    schedule = schedule,
                    enabled = true,
                    nextFireAtMillis = persistedNextFire,
                ),
                pausedForPermission = !armed,
            )
        } else {
            val persisted = store.updateDetails(
                id = existing.id,
                prompt = cleanPrompt,
                schedule = schedule,
                enabled = false,
                nextFireAtMillis = null,
            )
            if (!persisted) return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
            ScheduleUpdateResult.Updated(
                task = existing.copy(
                    prompt = cleanPrompt,
                    schedule = schedule,
                    enabled = false,
                    nextFireAtMillis = null,
                ),
                pausedForPermission = false,
            )
        }
    }

    override suspend fun setEnabled(id: String, enabled: Boolean): ScheduleUpdateResult = withLifecycleAndRearmLock {
        val existing = store.get(id) ?: return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
        if (!isTargetActive(existing)) {
            alarms.cancel(existing.id)
            return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
        }
        if (!enabled) {
            alarms.cancel(existing.id)
            val persisted = try {
                store.updateEnabled(existing.id, enabled = false, nextFireAtMillis = null)
            } catch (e: Throwable) {
                withContext(NonCancellable) { rollbackAlarm(existing) }
                throw e
            }
            if (!persisted) return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
            return@withLifecycleAndRearmLock ScheduleUpdateResult.Updated(
                task = existing.copy(enabled = false, nextFireAtMillis = null),
                pausedForPermission = false,
            )
        }

        val now = clock.nowMillis()
        val nextFire = ScheduleCalculator.nextFireAt(existing.schedule, now)
            ?: return@withLifecycleAndRearmLock ScheduleUpdateResult.InvalidInput
        val armed = if (alarms.canScheduleExactAlarms()) {
            try {
                alarms.scheduleExact(existing.id, nextFire)
                true
            } catch (_: SecurityException) {
                alarms.cancel(existing.id)
                false
            }
        } else {
            alarms.cancel(existing.id)
            false
        }
        val persistedNextFire = if (armed) nextFire else null
        val persisted = try {
            store.updateEnabled(existing.id, enabled = true, nextFireAtMillis = persistedNextFire)
        } catch (e: Throwable) {
            withContext(NonCancellable) { rollbackAlarm(existing) }
            throw e
        }
        if (!persisted) {
            alarms.cancel(existing.id)
            return@withLifecycleAndRearmLock ScheduleUpdateResult.NotFound
        }
        ScheduleUpdateResult.Updated(
            task = existing.copy(enabled = true, nextFireAtMillis = persistedNextFire),
            pausedForPermission = !armed,
        )
    }

    override suspend fun delete(id: String): Boolean = withLifecycleAndRearmLock {
        val existing = store.get(id) ?: return@withLifecycleAndRearmLock false
        if (!isTargetActive(existing)) {
            alarms.cancel(existing.id)
            return@withLifecycleAndRearmLock false
        }
        alarms.cancel(existing.id)
        try {
            store.delete(existing.id)
        } catch (e: Throwable) {
            withContext(NonCancellable) { rollbackAlarm(existing) }
            throw e
        }
    }

    /**
     * Disables all schedules of a project marked `DELETING`, cancels their alarms (main + catch-up),
     * and deletes their rows in two phases so any failure leaves remaining rows retryable (AD-16, AD-27).
     * Acquires only [rearmMutex]; the caller already persisted `DELETING` under `admissionLock`.
     */
    override suspend fun cancelAndDeleteForProject(projectId: String) = rearmMutex.withLock {
        val tasks = store.listForProject(projectId)
        for (task in tasks) {
            store.updateEnabled(task.id, enabled = false, nextFireAtMillis = null)
            alarms.cancel(task.id)
        }
        for (task in tasks) {
            store.delete(task.id)
        }
    }

    private fun shouldDisableFiredOnce(latest: ScheduledTask, fireAtMillis: Long): Boolean {
        val next = latest.nextFireAtMillis
        return next == null || next == fireAtMillis || next <= maxOf(clock.nowMillis(), fireAtMillis)
    }

    private fun rollbackAlarm(previous: ScheduledTask) {
        val previousNext = previous.nextFireAtMillis
        if (previous.enabled && previousNext != null) {
            runCatching { alarms.scheduleExact(previous.id, previousNext) }
        } else {
            runCatching { alarms.cancel(previous.id) }
        }
    }

    /**
     * Handles an exact alarm or catch-up handoff from `AgentService` (AD-2, AD-16).
     * Submits with durable `runKey = "$scheduleId:$fireAtMillis"`, then under [NonCancellable]
     * and [rearmMutex] reloads the latest persisted row and either disables one-shot rows or
     * persists and arms the next future fire for recurring schedules.
     */
    suspend fun onAlarmFired(scheduleId: String, fireAtMillis: Long): String? {
        if (scheduleId.isBlank() || fireAtMillis <= 0L) return null
        val scheduled = withLifecycleAndRearmLock {
            val current = store.get(scheduleId)
            if (current == null || !current.enabled || current.nextFireAtMillis == null || !isTargetActive(current)) {
                alarms.cancel(scheduleId)
                return@withLifecycleAndRearmLock null
            }
            current
        } ?: return null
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
                withLifecycleAndRearmLock {
                    val latest = store.get(scheduleId)
                    if (latest == null || !latest.enabled || !isTargetActive(latest)) {
                        alarms.cancel(scheduleId)
                        return@withLifecycleAndRearmLock
                    }
                    if (latest.schedule is TaskSchedule.Once && shouldDisableFiredOnce(latest, fireAtMillis)) {
                        runCatching { store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null) }
                    }
                }
            }
            return null
        }
        withContext(NonCancellable) {
            withLifecycleAndRearmLock {
                val latest = store.get(scheduleId)
                if (latest == null || !latest.enabled || !isTargetActive(latest)) {
                    alarms.cancel(scheduleId)
                    return@withLifecycleAndRearmLock
                }
                when (val schedule = latest.schedule) {
                    is TaskSchedule.Once -> {
                        if (shouldDisableFiredOnce(latest, fireAtMillis)) {
                            store.updateEnabled(scheduleId, enabled = false, nextFireAtMillis = null)
                        }
                    }
                    is TaskSchedule.Daily, is TaskSchedule.Weekly -> {
                        val afterMillis = maxOf(clock.nowMillis(), fireAtMillis)
                        val nextFire = ScheduleCalculator.nextFireAt(schedule, afterMillis)
                        if (nextFire != null) {
                            val armed = if (alarms.canScheduleExactAlarms()) {
                                try {
                                    alarms.scheduleExact(scheduleId, nextFire)
                                    true
                                } catch (_: SecurityException) {
                                    // Permission revoked between check and arm; never fall back to inexact alarms (C3).
                                    false
                                }
                            } else {
                                false
                            }
                            store.updateEnabled(
                                scheduleId,
                                enabled = true,
                                nextFireAtMillis = if (armed) nextFire else null,
                            )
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
    ): RearmResult = withLifecycleAndRearmLock {
        val enabledTasks = store.listEnabled()
        val now = clock.nowMillis()
        val effectiveZoneId = overrideZoneId?.takeIf(ScheduleCalculator::isValidZoneId) ?: systemZone().id
        val isAllowedTarget: suspend (ScheduledTask) -> Boolean = { task ->
            isTargetActive(task) && targetGate(task)
        }

        if (!alarms.canScheduleExactAlarms()) {
            for (task in enabledTasks) {
                alarms.cancel(task.id)
                if (updateSystemZone && isAllowedTarget(task)) {
                    val shifted = ScheduleCalculator.withRecurringZone(task.schedule, effectiveZoneId)
                    if (shifted != task.schedule) {
                        val updatedNext = if (task.nextFireAtMillis == null) {
                            null
                        } else {
                            ScheduleCalculator.nextFireAt(shifted, now) ?: task.nextFireAtMillis
                        }
                        store.updateSchedule(task.id, shifted, updatedNext)
                    }
                }
            }
            return@withLifecycleAndRearmLock revokedResult(enabledTasks)
        }

        // Phase 1: plan actions and arm all future alarms with zero DB writes. If any arm throws
        // SecurityException, cancel all alarms and abort so overdue rows remain recoverable.
        val actions = ArrayList<PlannedAction>(enabledTasks.size)
        for (task in enabledTasks) {
            if (!isAllowedTarget(task)) {
                actions += PlannedAction.Cancel(task.id)
                continue
            }
            val currentNext = task.nextFireAtMillis
            val missedSlot = ScheduleCalculator.latestMissedSlot(task.schedule, currentNext, now)
            when (val schedule = task.schedule) {
                is TaskSchedule.Once -> {
                    actions += when {
                        currentNext == null -> {
                            // Paused Once row: arm if still in the future; otherwise disable with zero catch-up.
                            val futureFire = ScheduleCalculator.nextFireAt(schedule, now)
                            if (futureFire != null) {
                                PlannedAction.ArmFuture(task, schedule, futureFire, missedSlot = null)
                            } else {
                                PlannedAction.DisableExpiredPausedOnce(task.id)
                            }
                        }
                        missedSlot != null -> PlannedAction.CatchUpOnce(task.id, missedSlot)
                        currentNext > now ->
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
                    return@withLifecycleAndRearmLock revokedResult(enabledTasks)
                }
            }
        }

        // Phase 2: arming succeeded; cancel non-armed alarms, persist schedule/nextFire updates, and emit catch-ups.
        var armedCount = 0
        var cancelledCount = 0
        val catchUps = mutableListOf<CatchUpRun>()

        for (action in actions) {
            when (action) {
                is PlannedAction.Cancel -> {
                    alarms.cancel(action.scheduleId)
                    cancelledCount++
                }
                is PlannedAction.DisableExpiredPausedOnce -> {
                    alarms.cancel(action.scheduleId)
                    store.updateEnabled(action.scheduleId, enabled = false, nextFireAtMillis = null)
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
                    if (action.updatedSchedule != task.schedule) {
                        store.updateSchedule(task.id, action.updatedSchedule, action.nextFireAtMillis)
                    } else if (action.nextFireAtMillis != task.nextFireAtMillis) {
                        store.updateEnabled(task.id, enabled = true, nextFireAtMillis = action.nextFireAtMillis)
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
