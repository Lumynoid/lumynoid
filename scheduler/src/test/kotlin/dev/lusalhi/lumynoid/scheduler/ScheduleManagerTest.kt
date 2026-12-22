package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RearmResult
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.ScheduledTaskStore
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskSchedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleManagerTest {

    private class FakeStore : ScheduledTaskStore {
        val rows = MutableStateFlow<Map<String, ScheduledTask>>(emptyMap())
        var onInsert: (suspend (ScheduledTask) -> Unit)? = null
        var onUpdateDetails: (suspend () -> Unit)? = null
        var onUpdateEnabled: (suspend (String, Boolean, Long?) -> Unit)? = null
        var onDelete: (suspend (String) -> Unit)? = null
        var yieldOnDelete: Boolean = false
        var yieldOnUpdate: Boolean = false

        override suspend fun insert(task: ScheduledTask) {
            rows.value = rows.value + (task.id to task)
            onInsert?.invoke(task)
        }

        override suspend fun get(id: String): ScheduledTask? = rows.value[id]

        override suspend fun listEnabled(): List<ScheduledTask> =
            rows.value.values
                .filter { it.enabled }
                .sortedWith(
                    compareBy<ScheduledTask> { it.nextFireAtMillis ?: Long.MAX_VALUE }
                        .thenBy { it.createdAt }
                        .thenBy { it.id },
                )

        override suspend fun listForProject(projectId: String): List<ScheduledTask> =
            rows.value.values
                .filter { it.projectId == projectId }
                .sortedWith(compareBy<ScheduledTask> { it.createdAt }.thenBy { it.id })

        override fun observeAll(): Flow<List<ScheduledTask>> = rows.map { it.values.toList() }

        override suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean {
            if (yieldOnUpdate) yield()
            onUpdateEnabled?.invoke(id, enabled, nextFireAtMillis)
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(enabled = enabled, nextFireAtMillis = nextFireAtMillis))
            return true
        }

        override suspend fun updateSchedule(id: String, schedule: TaskSchedule, nextFireAtMillis: Long?): Boolean {
            if (yieldOnUpdate) yield()
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(schedule = schedule, nextFireAtMillis = nextFireAtMillis))
            return true
        }

        override suspend fun updateDetails(
            id: String,
            prompt: String,
            schedule: TaskSchedule,
            enabled: Boolean,
            nextFireAtMillis: Long?,
            allowShell: Boolean,
        ): Boolean {
            if (yieldOnUpdate) yield()
            onUpdateDetails?.invoke()
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (
                id to existing.copy(
                    prompt = prompt,
                    schedule = schedule,
                    enabled = enabled,
                    nextFireAtMillis = nextFireAtMillis,
                    allowShell = allowShell,
                )
            )
            return true
        }

        override suspend fun updateAllowShell(id: String, allowShell: Boolean): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(allowShell = allowShell))
            return true
        }

        override suspend fun delete(id: String): Boolean {
            if (yieldOnDelete) yield()
            onDelete?.invoke(id)
            if (id !in rows.value) return false
            rows.value = rows.value - id
            return true
        }
    }

    private class FakeConversations : ConversationPort {
        val created = mutableListOf<Conversation>()
        val deleted = mutableListOf<String>()
        var failProject: Boolean = false
        var yieldOnDelete: Boolean = false
        var onCreate: (suspend (String?) -> Unit)? = null
        var onDelete: (suspend (String) -> Unit)? = null
        var workspaceFor: (String) -> ConversationWorkspace? = { ConversationWorkspace.Plain }
        private var nextId = 1

        override suspend fun create(firstMessage: String, projectId: String?, pickedModel: ModelRef?): Conversation {
            if (failProject && projectId != null) error("Project unavailable")
            val conversation = Conversation("conv-${nextId++}", ConversationTitle.from(firstMessage), 100L, 100L, projectId, pickedModel)
            created += conversation
            onCreate?.invoke(projectId)
            return conversation
        }

        override suspend fun setPickedModel(id: String, model: ModelRef?): Boolean {
            val index = created.indexOfFirst { it.id == id }
            if (index < 0) return false
            created[index] = created[index].copy(pickedModel = model)
            return true
        }

        override suspend fun pickedModel(id: String): ModelRef? =
            created.firstOrNull { it.id == id }?.pickedModel

        override suspend fun workspace(id: String): ConversationWorkspace? = workspaceFor(id)
        override suspend fun latest(): Conversation? = created.lastOrNull()
        override fun observeAll(): Flow<List<Conversation>> = MutableStateFlow(created.toList())
        override suspend fun rename(id: String, title: String): Boolean = true
        override suspend fun delete(id: String): Boolean {
            if (yieldOnDelete) yield()
            onDelete?.invoke(id)
            deleted += id
            created.removeAll { it.id == id }
            return true
        }
    }

    private class FakeAlarms(
        var allowed: Boolean = true,
        var throwSecurityOnSchedule: Boolean = false,
        var onSchedule: ((String, Long) -> Unit)? = null,
        var onCancel: ((String) -> Unit)? = null,
    ) : AlarmScheduler {
        val armed = mutableListOf<Pair<String, Long>>()
        val cancelled = mutableListOf<String>()

        override fun canScheduleExactAlarms(): Boolean = allowed

        override fun scheduleExact(scheduleId: String, triggerAtMillis: Long) {
            onSchedule?.invoke(scheduleId, triggerAtMillis)
            if (throwSecurityOnSchedule) throw SecurityException("Exact alarm revoked")
            armed += scheduleId to triggerAtMillis
        }

        override fun cancel(scheduleId: String) {
            onCancel?.invoke(scheduleId)
            cancelled += scheduleId
        }
    }

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: String = "UTC"): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun manager(
        now: () -> Long = { 1_000L },
        store: FakeStore = FakeStore(),
        conversations: FakeConversations = FakeConversations(),
        alarms: FakeAlarms = FakeAlarms(),
        systemZone: () -> ZoneId = { ZoneId.of("UTC") },
        submit: suspend (TaskRequest, String) -> String? = { _, _ -> "task-1" },
        withTargetLifecycle: suspend (suspend () -> Unit) -> Unit = { it() },
        isProjectActive: suspend (String) -> Boolean = { true },
        onScheduleCreated: (ScheduledTask, Boolean) -> Unit = { _, _ -> },
    ): ScheduleManager {
        var seq = 1
        return ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = submit,
            clock = Clock { now() },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = systemZone,
            withTargetLifecycle = withTargetLifecycle,
            isProjectActive = isProjectActive,
            onScheduleCreated = onScheduleCreated,
        )
    }

    @Test
    fun createWithValidOnceInputCreatesResultChatSavesScheduleAndArmsExactAlarm() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        val result = mgr.create("  Summarize inbox  ", TaskSchedule.Once(61_000L, "UTC"), projectId = null)

        val created = assertIs<ScheduleCreateResult.Created>(result).task
        assertEquals("sched-1", created.id)
        assertEquals("Summarize inbox", created.prompt)
        assertEquals("conv-1", created.conversationId)
        assertNull(created.projectId)
        assertTrue(created.enabled)
        assertEquals(61_000L, created.nextFireAtMillis)
        assertEquals(listOf(created), store.observeAll().first())
        assertEquals(1, conversations.created.size)
        assertEquals(listOf("sched-1" to 61_000L), alarms.armed)
    }

    @Test
    fun createDailyAndWeeklyComputesNextFireAndRejectsInvalidInputs() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        // 2026-12-01 is Tuesday.
        val now = millis(2026, 12, 1, 10, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily digest", TaskSchedule.Daily(9, 0, "UTC")),
        ).task
        assertEquals(millis(2026, 12, 2, 9, 0, "UTC"), daily.nextFireAtMillis)

        val weekly = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Weekly review", TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 30, "UTC")),
        ).task
        assertEquals(millis(2026, 12, 3, 15, 30, "UTC"), weekly.nextFireAtMillis)

        assertEquals(
            listOf(
                daily.id to millis(2026, 12, 2, 9, 0, "UTC"),
                weekly.id to millis(2026, 12, 3, 15, 30, "UTC"),
            ),
            alarms.armed,
        )

        // Invalid daily/weekly inputs leave store and alarms untouched.
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Bad hour", TaskSchedule.Daily(24, 0, "UTC")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Bad min", TaskSchedule.Daily(8, 60, "UTC")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Bad zone", TaskSchedule.Daily(8, 0, "No/Zone")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("No days", TaskSchedule.Weekly(emptySet(), 8, 0, "UTC")))
        assertEquals(2, store.rows.value.size)
        assertEquals(2, alarms.armed.size)
    }

    @Test
    fun blankPromptOrNonFutureTimeOrBadZoneReturnsInvalidInputWithNoWrites() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("   ", TaskSchedule.Once(5_000L, "UTC")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Check", TaskSchedule.Once(1_000L, "UTC")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Check", TaskSchedule.Once(999L, "UTC")))
        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("Check", TaskSchedule.Once(5_000L, "Not/A_Zone")))
        assertTrue(store.rows.value.isEmpty())
        assertTrue(conversations.created.isEmpty())
        assertTrue(alarms.armed.isEmpty())
    }

    @Test
    fun exactAlarmDeniedPersistsPausedScheduleWithoutArmingAndNotifiesOnCreated() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = false)
        val createdEvents = mutableListOf<Pair<ScheduledTask, Boolean>>()
        val mgr = manager(
            now = { 1_000L },
            store = store,
            conversations = conversations,
            alarms = alarms,
            onScheduleCreated = { task, paused -> createdEvents += task to paused },
        )

        val result = mgr.create("Check status", TaskSchedule.Once(5_000L, "UTC"))

        val created = assertIs<ScheduleCreateResult.Created>(result)
        assertTrue(created.pausedForPermission)
        assertTrue(created.task.enabled)
        assertNull(created.task.nextFireAtMillis)
        assertEquals(created.task, store.get(created.task.id))
        assertEquals(1, conversations.created.size)
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(created.task to true), createdEvents)
    }

    @Test
    fun securityExceptionWhenArmingPersistsPausedScheduleAndKeepsConversation() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true, throwSecurityOnSchedule = true)
        val createdEvents = mutableListOf<Pair<ScheduledTask, Boolean>>()
        val mgr = manager(
            now = { 1_000L },
            store = store,
            conversations = conversations,
            alarms = alarms,
            onScheduleCreated = { task, paused -> createdEvents += task to paused },
        )

        val result = mgr.create("Check status", TaskSchedule.Once(5_000L, "UTC"))

        val created = assertIs<ScheduleCreateResult.Created>(result)
        assertTrue(created.pausedForPermission)
        assertTrue(created.task.enabled)
        assertNull(created.task.nextFireAtMillis)
        assertEquals(created.task, store.get(created.task.id))
        assertEquals(1, conversations.created.size)
        assertTrue(conversations.deleted.isEmpty())
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(created.task to true), createdEvents)
    }

    @Test
    fun onAlarmFiredSubmitsWithScheduledOriginAndRunKeyAndDisablesOnceRow() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        val seenKeys = mutableSetOf<String>()
        val mgr = manager(
            now = { 1_000L },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                if (seenKeys.add(key)) "task-${seenKeys.size}" else null
            },
        )
        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily weather", TaskSchedule.Once(5_000L, "UTC")),
        ).task

        val taskId = mgr.onAlarmFired(created.id, 5_000L)

        assertEquals("task-1", taskId)
        assertEquals(1, submissions.size)
        assertEquals(
            TaskRequest(Origin.Scheduled(created.id), created.conversationId, "Daily weather") to "${created.id}:5000",
            submissions.single(),
        )
        val after = store.get(created.id)!!
        assertFalse(after.enabled)
        assertNull(after.nextFireAtMillis)

        // Firing again after disabling does nothing.
        assertNull(mgr.onAlarmFired(created.id, 5_000L))
        assertEquals(1, submissions.size)
    }

    @Test
    fun onAlarmFiredForRecurringScheduleStaysEnabledAdvancesNextFireAndArmsUnderNonCancellable() = runTest {
        val store = FakeStore().apply { yieldOnUpdate = true }
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        lateinit var fireJob: kotlinx.coroutines.Job
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                // Cancel the caller coroutine right as submit finishes; NonCancellable must still persist & arm next fire.
                fireJob.cancel()
                "task-recurring"
            },
        )
        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Morning summary", TaskSchedule.Daily(9, 0, "UTC")),
        ).task
        val firstFire = millis(2026, 12, 1, 9, 0, "UTC")
        assertEquals(firstFire, daily.nextFireAtMillis)
        alarms.armed.clear()

        // Simulate firing 1ms early: afterMillis = max(now, fireAtMillis) must still advance to Dec 2 09:00.
        currentTime = firstFire - 1L
        fireJob = launch { mgr.onAlarmFired(daily.id, firstFire) }
        fireJob.join()

        val expectedNext = millis(2026, 12, 2, 9, 0, "UTC")
        assertEquals(
            listOf(TaskRequest(Origin.Scheduled(daily.id), daily.conversationId, "Morning summary") to "${daily.id}:$firstFire"),
            submissions,
        )
        val updated = store.get(daily.id)!!
        assertTrue(updated.enabled)
        assertEquals(expectedNext, updated.nextFireAtMillis)
        assertEquals(listOf(daily.id to expectedNext), alarms.armed)
    }

    @Test
    fun onAlarmFiredHandlesDuplicateRunKeyRejectionCleanlyAndDisablesOnceRow() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(
            now = { 1_000L },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { _, _ -> null }, // simulates duplicate runKey rejected by SQLite UNIQUE index
        )
        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Check", TaskSchedule.Once(5_000L, "UTC")),
        ).task

        val result = mgr.onAlarmFired(created.id, 5_000L)

        assertNull(result)
        assertFalse(store.get(created.id)!!.enabled)
        assertNull(store.get(created.id)!!.nextFireAtMillis)
    }

    @Test
    fun rearmAllArmsEnabledFutureSchedulesRespectingTargetGateAndCancelsWhenDenied() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        val keepDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Keep daily", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-active"),
        ).task
        val blockedProject = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Deleting project task", TaskSchedule.Daily(10, 0, "UTC"), projectId = "proj-deleting"),
        ).task
        val disabledOnce = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Disabled once", TaskSchedule.Once(millis(2026, 12, 1, 11, 0, "UTC"), "UTC")),
        ).task
        store.updateEnabled(disabledOnce.id, enabled = false, nextFireAtMillis = null)
        alarms.armed.clear()
        alarms.cancelled.clear()

        val allowedResult = mgr.rearmAll(
            updateSystemZone = false,
            targetGate = { it.projectId != "proj-deleting" },
        )

        assertEquals(
            RearmResult(exactAlarmAllowed = true, armedCount = 1, cancelledCount = 1, catchUps = emptyList()),
            allowedResult,
        )
        assertEquals(listOf(keepDaily.id to millis(2026, 12, 1, 9, 0, "UTC")), alarms.armed)
        assertEquals(listOf(blockedProject.id), alarms.cancelled)

        // When exact-alarm permission is revoked, cancel all enabled alarms and arm zero without inexact fallback.
        alarms.allowed = false
        alarms.armed.clear()
        alarms.cancelled.clear()

        val deniedResult = mgr.rearmAll(updateSystemZone = false)

        assertEquals(
            RearmResult(exactAlarmAllowed = false, armedCount = 0, cancelledCount = 2, catchUps = emptyList()),
            deniedResult,
        )
        assertTrue(alarms.armed.isEmpty())
        assertEquals(setOf(keepDaily.id, blockedProject.id), alarms.cancelled.toSet())
    }

    @Test
    fun rearmAllSecurityExceptionMidLoopCancelsAllAndReturnsDeniedWithNoCatchUps() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { currentTime }, store = store, conversations = conversations, alarms = alarms)

        val overdueDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Overdue first", TaskSchedule.Daily(9, 0, "UTC")),
        ).task
        val overdueNext = overdueDaily.nextFireAtMillis!!
        val second = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Second", TaskSchedule.Daily(10, 0, "UTC")),
        ).task

        // Advance time past the first schedule so it is overdue when rearmAll runs.
        currentTime = millis(2026, 12, 2, 9, 30, "UTC")
        alarms.armed.clear()
        alarms.cancelled.clear()
        alarms.onSchedule = { id, _ ->
            if (id == second.id) throw SecurityException("Permission revoked mid-rearm")
        }

        val revoked = mgr.rearmAll(updateSystemZone = false)

        assertEquals(
            RearmResult(exactAlarmAllowed = false, armedCount = 0, cancelledCount = 2, catchUps = emptyList()),
            revoked,
        )
        assertEquals(setOf(overdueDaily.id, second.id), alarms.cancelled.toSet())
        // Zero DB writes occurred on SecurityException, so overdue rows remain recoverable.
        assertEquals(overdueNext, store.get(overdueDaily.id)!!.nextFireAtMillis)

        // When permission is restored, the missed catch-up is recovered cleanly.
        alarms.onSchedule = null
        alarms.armed.clear()
        val recovered = mgr.rearmAll(updateSystemZone = false)
        assertTrue(recovered.exactAlarmAllowed)
        assertEquals(
            listOf(
                CatchUpRun(overdueDaily.id, millis(2026, 12, 2, 9, 0, "UTC")),
                CatchUpRun(second.id, millis(2026, 12, 1, 10, 0, "UTC")),
            ),
            recovered.catchUps,
        )
    }

    @Test
    fun onAlarmFiredReloadsLatestZoneUnderMutexWhenRearmAllRunsDuringSubmit() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        // 2026-12-01 02:00Z = 09:00 Asia/Jakarta = 11:00 Asia/Tokyo.
        val fireMillis = millis(2026, 12, 1, 9, 0, "Asia/Jakarta")
        var currentTime = millis(2026, 12, 1, 8, 0, "Asia/Jakarta")
        var currentZone = ZoneId.of("Asia/Jakarta")
        val enteredSubmit = CompletableDeferred<Unit>()
        val releaseSubmit = CompletableDeferred<Unit>()
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            systemZone = { currentZone },
            submit = { _, _ ->
                enteredSubmit.complete(Unit)
                releaseSubmit.await()
                "task-1"
            },
        )

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Morning digest", TaskSchedule.Daily(9, 0, "Asia/Jakarta")),
        ).task
        assertEquals(fireMillis, daily.nextFireAtMillis)
        alarms.armed.clear()

        currentTime = fireMillis
        val fireJob = launch { mgr.onAlarmFired(daily.id, fireMillis) }
        enteredSubmit.await()

        // While submitScheduled is suspended, timezone changes to Asia/Tokyo and rearmAll runs.
        currentZone = ZoneId.of("Asia/Tokyo")
        mgr.rearmAll(updateSystemZone = true)

        releaseSubmit.complete(Unit)
        fireJob.join()

        val expectedTokyoNext = millis(2026, 12, 2, 9, 0, "Asia/Tokyo")
        val after = store.get(daily.id)!!
        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Tokyo"), after.schedule)
        assertEquals(expectedTokyoNext, after.nextFireAtMillis)
        assertEquals(daily.id to expectedTokyoNext, alarms.armed.last())
    }

    @Test
    fun rearmAllUsesOverrideZoneIdEvenWhenSystemZoneIsStale() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        // 2026-12-01 03:00Z = 10:00 Asia/Jakarta = 12:00 Asia/Tokyo.
        val now = millis(2026, 12, 1, 3, 0, "UTC")
        // systemZone() stays stale at Asia/Jakarta.
        val mgr = manager(
            now = { now },
            store = store,
            conversations = conversations,
            alarms = alarms,
            systemZone = { ZoneId.of("Asia/Jakarta") },
        )

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Morning", TaskSchedule.Daily(9, 0, "Asia/Jakarta")),
        ).task
        alarms.armed.clear()

        val result = mgr.rearmAll(updateSystemZone = true, overrideZoneId = "Asia/Tokyo")

        val expectedTokyoNext = millis(2026, 12, 2, 9, 0, "Asia/Tokyo")
        assertTrue(result.exactAlarmAllowed)
        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Tokyo"), store.get(daily.id)!!.schedule)
        assertEquals(expectedTokyoNext, store.get(daily.id)!!.nextFireAtMillis)
        assertEquals(listOf(daily.id to expectedTokyoNext), alarms.armed)

        // Invalid override falls back to systemZone() (Asia/Jakarta).
        alarms.armed.clear()
        mgr.rearmAll(updateSystemZone = true, overrideZoneId = "Not/A_Zone")
        val expectedJakartaNext = millis(2026, 12, 2, 9, 0, "Asia/Jakarta")
        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Jakarta"), store.get(daily.id)!!.schedule)
        assertEquals(expectedJakartaNext, store.get(daily.id)!!.nextFireAtMillis)
    }

    @Test
    fun rearmAllWithUpdateSystemZoneShiftsDailyAndWeeklyZonePersistsAndRearms() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        // 2026-12-01 03:00Z = 10:00 Asia/Jakarta = 12:00 Asia/Tokyo.
        val now = millis(2026, 12, 1, 3, 0, "UTC")
        var currentZone = ZoneId.of("Asia/Jakarta")
        val mgr = manager(
            now = { now },
            store = store,
            conversations = conversations,
            alarms = alarms,
            systemZone = { currentZone },
        )

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Morning", TaskSchedule.Daily(9, 0, "Asia/Jakarta")),
        ).task
        val weekly = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Thursday", TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 0, "Asia/Jakarta")),
        ).task
        val onceTrigger = millis(2026, 12, 1, 18, 0, "Asia/Jakarta")
        val once = assertIs<ScheduleCreateResult.Created>(
            mgr.create("One time", TaskSchedule.Once(onceTrigger, "Asia/Jakarta")),
        ).task
        alarms.armed.clear()

        currentZone = ZoneId.of("Asia/Tokyo")
        val result = mgr.rearmAll(updateSystemZone = true)

        assertEquals(
            RearmResult(exactAlarmAllowed = true, armedCount = 3, cancelledCount = 0, catchUps = emptyList()),
            result,
        )
        val expectedDailyNext = millis(2026, 12, 2, 9, 0, "Asia/Tokyo")
        val expectedWeeklyNext = millis(2026, 12, 3, 15, 0, "Asia/Tokyo")

        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Tokyo"), store.get(daily.id)!!.schedule)
        assertEquals(expectedDailyNext, store.get(daily.id)!!.nextFireAtMillis)
        assertEquals(
            TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 0, "Asia/Tokyo"),
            store.get(weekly.id)!!.schedule,
        )
        assertEquals(expectedWeeklyNext, store.get(weekly.id)!!.nextFireAtMillis)
        // Once keeps its original absolute instant and zone.
        assertEquals(TaskSchedule.Once(onceTrigger, "Asia/Jakarta"), store.get(once.id)!!.schedule)
        assertEquals(onceTrigger, store.get(once.id)!!.nextFireAtMillis)
        assertEquals(
            setOf(
                daily.id to expectedDailyNext,
                weekly.id to expectedWeeklyNext,
                once.id to onceTrigger,
            ),
            alarms.armed.toSet(),
        )
    }

    @Test
    fun rearmAllAcrossMultipleMissedSlotsEmitsAtMostOneCatchUpAdvancesNextFireAndArmsFuture() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC") // Tuesday
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                "task-${submissions.size}"
            },
        )

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily brief", TaskSchedule.Daily(9, 0, "UTC")),
        ).task
        val onceTrigger = millis(2026, 12, 1, 10, 0, "UTC")
        val once = assertIs<ScheduleCreateResult.Created>(
            mgr.create("One-off reminder", TaskSchedule.Once(onceTrigger, "UTC")),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        // Device powered off across Tue Dec 1 09:00, Wed Dec 2 09:00, Thu Dec 3 09:00; boots Thu Dec 3 14:00.
        currentTime = millis(2026, 12, 3, 14, 0, "UTC")
        val firstRearm = mgr.rearmAll(updateSystemZone = false)

        val expectedDailyCatchUp = millis(2026, 12, 3, 9, 0, "UTC")
        val expectedDailyFuture = millis(2026, 12, 4, 9, 0, "UTC")
        assertEquals(
            RearmResult(
                exactAlarmAllowed = true,
                armedCount = 1,
                cancelledCount = 0,
                catchUps = listOf(
                    CatchUpRun(daily.id, expectedDailyCatchUp),
                    CatchUpRun(once.id, onceTrigger),
                ),
            ),
            firstRearm,
        )
        assertEquals(expectedDailyFuture, store.get(daily.id)!!.nextFireAtMillis)
        assertTrue(store.get(daily.id)!!.enabled)
        assertEquals(listOf(daily.id to expectedDailyFuture), alarms.armed)
        // Once keeps its overdue nextFireAtMillis untouched until onAlarmFired disables it, so a
        // failed dispatch or process death remains retryable (deduped via durable runKey).
        assertTrue(store.get(once.id)!!.enabled)
        assertEquals(onceTrigger, store.get(once.id)!!.nextFireAtMillis)

        // Running rearmAll again before catch-up finishes emits zero duplicates for Daily while keeping Once retryable.
        alarms.armed.clear()
        val secondRearm = mgr.rearmAll(updateSystemZone = false)
        assertEquals(listOf(CatchUpRun(once.id, onceTrigger)), secondRearm.catchUps)
        assertEquals(listOf(daily.id to expectedDailyFuture), alarms.armed)

        // Dispatching each CatchUpRun through onAlarmFired executes once and disables the Once task.
        for (catchUp in firstRearm.catchUps) {
            mgr.onAlarmFired(catchUp.scheduleId, catchUp.fireAtMillis)
        }
        assertEquals(2, submissions.size)
        assertEquals("${daily.id}:$expectedDailyCatchUp", submissions[0].second)
        assertEquals("${once.id}:$onceTrigger", submissions[1].second)
        assertTrue(store.get(daily.id)!!.enabled)
        assertEquals(expectedDailyFuture, store.get(daily.id)!!.nextFireAtMillis)
        assertFalse(store.get(once.id)!!.enabled)
        assertNull(store.get(once.id)!!.nextFireAtMillis)

        // Once disabled by onAlarmFired, subsequent rearmAll emits no catch-ups.
        assertEquals(emptyList(), mgr.rearmAll(updateSystemZone = false).catchUps)
    }

    @Test
    fun cancellationDuringInsertOrAlarmArmingCompletesSuspendingRollback() = runTest {
        val enteredInsert = CompletableDeferred<Unit>()
        val store1 = FakeStore().apply {
            yieldOnDelete = true
            onInsert = {
                enteredInsert.complete(Unit)
                awaitCancellation()
            }
        }
        val conversations1 = FakeConversations().apply { yieldOnDelete = true }
        val mgr1 = manager(now = { 1_000L }, store = store1, conversations = conversations1)

        val job1 = launch { mgr1.create("Check", TaskSchedule.Once(5_000L, "UTC")) }
        enteredInsert.await()
        job1.cancel()
        job1.join()
        assertTrue(store1.rows.value.isEmpty())
        assertTrue(conversations1.created.isEmpty())
        assertEquals(listOf("conv-1"), conversations1.deleted)

        val store2 = FakeStore().apply { yieldOnDelete = true }
        val conversations2 = FakeConversations().apply { yieldOnDelete = true }
        lateinit var job2: kotlinx.coroutines.Job
        val alarms2 = FakeAlarms(
            allowed = true,
            onSchedule = { _, _ ->
                job2.cancel()
                throw CancellationException("cancelled during arm")
            },
        )
        val mgr2 = manager(now = { 1_000L }, store = store2, conversations = conversations2, alarms = alarms2)

        job2 = launch { mgr2.create("Check", TaskSchedule.Once(5_000L, "UTC")) }
        job2.join()
        assertTrue(store2.rows.value.isEmpty())
        assertTrue(conversations2.created.isEmpty())
        assertEquals(listOf("conv-1"), conversations2.deleted)
    }

    @Test
    fun createWithProjectIdCreatesProjectMemberChatAndReturnsProjectUnavailableWhenRejected() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Review project files", TaskSchedule.Once(61_000L, "UTC"), projectId = "proj-a"),
        ).task
        assertEquals("proj-a", created.projectId)
        assertEquals("proj-a", conversations.created.single().projectId)
        assertEquals(created.conversationId, conversations.created.single().id)

        conversations.failProject = true
        val unavailable = mgr.create("Blocked project", TaskSchedule.Once(62_000L, "UTC"), projectId = "proj-deleting")
        assertEquals(ScheduleCreateResult.ProjectUnavailable, unavailable)
        assertEquals(1, store.rows.value.size)
        assertEquals(1, alarms.armed.size)
    }

    @Test
    fun updateEnabledScheduleUpdatesPromptAndScheduleRearmsAndPreservesProjectAndConversation() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC") // Tuesday
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Original prompt", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()

        val newSchedule = TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 14, 30, "UTC")
        val updated = assertIs<ScheduleUpdateResult.Updated>(
            mgr.update(created.id, "  Updated prompt  ", newSchedule, allowShell = null),
        ).task

        val expectedNext = millis(2026, 12, 3, 14, 30, "UTC")
        assertEquals("Updated prompt", updated.prompt)
        assertEquals(newSchedule, updated.schedule)
        assertEquals("proj-a", updated.projectId)
        assertEquals(created.conversationId, updated.conversationId)
        assertEquals(created.createdAt, updated.createdAt)
        assertTrue(updated.enabled)
        assertEquals(expectedNext, updated.nextFireAtMillis)
        assertEquals(updated, store.get(created.id))
        assertEquals(listOf(created.id to expectedNext), alarms.armed)
    }

    @Test
    fun theShellPermissionIsStoredWithANewScheduleAndOffUnlessAsked() = runTest {
        val store = FakeStore()
        val mgr = manager(store = store)
        val plain = assertIs<ScheduleCreateResult.Created>(mgr.create("A", TaskSchedule.Daily(9, 0, "UTC"))).task
        val granted = assertIs<ScheduleCreateResult.Created>(
            mgr.create("B", TaskSchedule.Once(61_000L, "UTC"), allowShell = true),
        ).task
        assertFalse(assertNotNull(store.get(plain.id)).allowShell)
        assertTrue(assertNotNull(store.get(granted.id)).allowShell)
        // Firing keeps the permission, though a schedule that runs once is switched off as it fires.
        mgr.onAlarmFired(granted.id, 61_000L)
        val fired = assertNotNull(store.get(granted.id))
        assertTrue(fired.allowShell)
        assertFalse(fired.enabled)
    }

    @Test
    fun setAllowShellChangesOnlyThePermissionAndLeavesTheAlarmAlone() = runTest {
        val store = FakeStore()
        val alarms = FakeAlarms(allowed = true)
        val active = mutableSetOf("proj-a")
        val mgr = manager(store = store, alarms = alarms, isProjectActive = { it in active })
        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("A", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()

        for (allow in listOf(true, false, true)) {
            val updated = assertIs<ScheduleUpdateResult.Updated>(mgr.setAllowShell(created.id, allow)).task
            assertEquals(created.copy(allowShell = allow), updated)
            assertEquals(updated, store.get(created.id))
        }
        assertTrue(alarms.armed.isEmpty())
        assertTrue(alarms.cancelled.isEmpty())
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setAllowShell("missing", true))
        active.clear()
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setAllowShell(created.id, false))
        assertTrue(assertNotNull(store.get(created.id)).allowShell)
    }

    @Test
    fun updateWritesThePermissionWithTheRestAndNullKeepsWhatIsStored() = runTest {
        val store = FakeStore()
        val mgr = manager(store = store)
        val daily = TaskSchedule.Daily(9, 0, "UTC")
        val id = assertIs<ScheduleCreateResult.Created>(mgr.create("A", daily)).task.id
        suspend fun update(allowShell: Boolean?, enabled: Boolean? = null) {
            assertIs<ScheduleUpdateResult.Updated>(mgr.update(id, "A", daily, allowShell, enabled))
        }
        update(true)
        assertTrue(assertNotNull(store.get(id)).allowShell)
        update(null, enabled = false)
        assertNotNull(store.get(id)).let { assertTrue(it.allowShell); assertFalse(it.enabled) }
        update(null)
        assertFalse(assertNotNull(store.get(id)).enabled)
        // The permission was taken away while an untouched form was open: its save does not bring it back.
        mgr.setAllowShell(id, false)
        update(null, enabled = true)
        assertNotNull(store.get(id)).let { assertFalse(it.allowShell); assertTrue(it.enabled); assertNotNull(it.nextFireAtMillis) }
    }

    @Test
    fun anUpdateThatIsRefusedOrFailsToSaveChangesNothingAndRestoresTheAlarm() = runTest {
        val store = FakeStore()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(store = store, alarms = alarms)
        val daily = TaskSchedule.Daily(9, 0, "UTC")
        val before = assertIs<ScheduleCreateResult.Created>(mgr.create("A", daily)).task

        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(before.id, "B", TaskSchedule.Once(1L, "UTC"), true, false))
        assertEquals(before, store.get(before.id))
        assertTrue(alarms.cancelled.isEmpty())

        store.onUpdateDetails = { throw IllegalStateException("disk full") }
        for (enabled in listOf(true, false)) {
            alarms.armed.clear()
            assertFailsWith<IllegalStateException> { mgr.update(before.id, "B", TaskSchedule.Daily(10, 0, "UTC"), true, enabled) }
            assertEquals(before, store.get(before.id))
            assertEquals(before.id to before.nextFireAtMillis, alarms.armed.last())
        }
    }

    @Test
    fun updateDisabledSchedulePersistsWithNullNextFireWithoutArmingEvenWhenExactAlarmDenied() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Old prompt", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(created.id, false))
        alarms.allowed = false
        alarms.armed.clear()
        alarms.cancelled.clear()

        val newSchedule = TaskSchedule.Daily(11, 15, "UTC")
        val updated = assertIs<ScheduleUpdateResult.Updated>(
            mgr.update(created.id, "Edited while off", newSchedule, allowShell = null),
        ).task

        assertEquals("Edited while off", updated.prompt)
        assertEquals(newSchedule, updated.schedule)
        assertEquals("proj-a", updated.projectId)
        assertEquals(created.conversationId, updated.conversationId)
        assertFalse(updated.enabled)
        assertNull(updated.nextFireAtMillis)
        assertEquals(updated, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())
    }

    @Test
    fun updateRejectsMissingIdAndInvalidInputAndSavesPausedOnPermissionDenialOrSecurityException() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        assertEquals(
            ScheduleUpdateResult.NotFound,
            mgr.update("missing-id", "Prompt", TaskSchedule.Daily(9, 0, "UTC"), allowShell = null),
        )

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Original", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        // Invalid inputs leave store and alarms untouched.
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "   ", TaskSchedule.Daily(10, 0, "UTC"), allowShell = null))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Once(now, "UTC"), allowShell = null))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Daily(25, 0, "UTC"), allowShell = null))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Daily(10, 0, "No/Zone"), allowShell = null))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Weekly(emptySet(), 10, 0, "UTC"), allowShell = null))
        assertEquals(created, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())

        // Exact alarm denied when enabled saves paused, cancels old alarm, and arms nothing.
        alarms.allowed = false
        val pausedOnDeny = assertIs<ScheduleUpdateResult.Updated>(
            mgr.update(created.id, "Changed while denied", TaskSchedule.Daily(10, 0, "UTC"), allowShell = null),
        )
        assertTrue(pausedOnDeny.pausedForPermission)
        assertTrue(pausedOnDeny.task.enabled)
        assertNull(pausedOnDeny.task.nextFireAtMillis)
        assertEquals("Changed while denied", pausedOnDeny.task.prompt)
        assertEquals(TaskSchedule.Daily(10, 0, "UTC"), pausedOnDeny.task.schedule)
        assertEquals(pausedOnDeny.task, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(created.id), alarms.cancelled)

        // SecurityException during arm saves paused with zero alarms armed.
        alarms.allowed = true
        alarms.throwSecurityOnSchedule = true
        alarms.cancelled.clear()
        val pausedOnSec = assertIs<ScheduleUpdateResult.Updated>(
            mgr.update(created.id, "Changed on SecurityException", TaskSchedule.Daily(11, 0, "UTC"), allowShell = null),
        )
        assertTrue(pausedOnSec.pausedForPermission)
        assertTrue(pausedOnSec.task.enabled)
        assertNull(pausedOnSec.task.nextFireAtMillis)
        assertEquals("Changed on SecurityException", pausedOnSec.task.prompt)
        assertEquals(TaskSchedule.Daily(11, 0, "UTC"), pausedOnSec.task.schedule)
        assertEquals(pausedOnSec.task, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(created.id), alarms.cancelled)
    }

    @Test
    fun setEnabledDisablesCancellingAlarmAndReenablesWithNextFutureFire() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { currentTime }, store = store, conversations = conversations, alarms = alarms)

        assertEquals(ScheduleUpdateResult.NotFound, mgr.setEnabled("missing", false))
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setEnabled("missing", true))

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily check", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        val disabled = assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, false)).task
        assertFalse(disabled.enabled)
        assertNull(disabled.nextFireAtMillis)
        assertEquals("proj-a", disabled.projectId)
        assertEquals(listOf(daily.id), alarms.cancelled)
        assertEquals(disabled, store.get(daily.id))

        // Advance past today's 09:00 and re-enable: must arm tomorrow's 09:00.
        currentTime = millis(2026, 12, 1, 10, 0, "UTC")
        val reenabled = assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, true)).task
        val expectedTomorrow = millis(2026, 12, 2, 9, 0, "UTC")
        assertTrue(reenabled.enabled)
        assertEquals(expectedTomorrow, reenabled.nextFireAtMillis)
        assertEquals(listOf(daily.id to expectedTomorrow), alarms.armed)
        assertEquals(reenabled, store.get(daily.id))
    }

    @Test
    fun setEnabledTrueRejectsPastOnceAndSavesPausedOnDeniedOrThrowingExactAlarm() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { currentTime }, store = store, conversations = conversations, alarms = alarms)

        val once = assertIs<ScheduleCreateResult.Created>(
            mgr.create("One time", TaskSchedule.Once(millis(2026, 12, 1, 9, 0, "UTC"), "UTC")),
        ).task
        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily", TaskSchedule.Daily(10, 0, "UTC")),
        ).task
        assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(once.id, false))
        assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, false))
        alarms.armed.clear()

        // Past Once cannot be re-enabled.
        currentTime = millis(2026, 12, 1, 9, 30, "UTC")
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.setEnabled(once.id, true))
        assertFalse(store.get(once.id)!!.enabled)
        assertNull(store.get(once.id)!!.nextFireAtMillis)
        assertTrue(alarms.armed.isEmpty())

        // Denied permission persists daily as paused (enabled = true, nextFireAtMillis = null).
        alarms.allowed = false
        val pausedOnDeny = assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, true))
        assertTrue(pausedOnDeny.pausedForPermission)
        assertTrue(store.get(daily.id)!!.enabled)
        assertNull(store.get(daily.id)!!.nextFireAtMillis)
        assertTrue(alarms.armed.isEmpty())

        // Disable again, then trigger SecurityException on re-enable -> also persists paused with zero alarms armed.
        assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, false))
        alarms.allowed = true
        alarms.throwSecurityOnSchedule = true
        val pausedOnSec = assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(daily.id, true))
        assertTrue(pausedOnSec.pausedForPermission)
        assertTrue(store.get(daily.id)!!.enabled)
        assertNull(store.get(daily.id)!!.nextFireAtMillis)
        assertTrue(alarms.armed.isEmpty())
    }

    @Test
    fun deleteCancelsAlarmRemovesRowKeepsResultConversationAndReturnsFalseWhenMissing() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        assertFalse(mgr.delete("missing-id"))
        assertTrue(alarms.cancelled.isEmpty())

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Keep chat", TaskSchedule.Once(5_000L, "UTC"), projectId = "proj-a"),
        ).task
        alarms.cancelled.clear()

        assertTrue(mgr.delete(created.id))
        assertEquals(listOf(created.id), alarms.cancelled)
        assertNull(store.get(created.id))
        // Result conversation remains untouched and is now deletable by caller.
        assertEquals(listOf(created.conversationId), conversations.created.map { it.id })
        assertTrue(conversations.deleted.isEmpty())
        assertFalse(mgr.delete(created.id))
    }

    @Test
    fun onAlarmFiredKeepsOnceEnabledWhenConcurrentUpdateReschedulesToNewerFutureTime() = runTest {
        suspend fun verifyPreserved(failSubmit: Boolean) {
            val store = FakeStore()
            val conversations = FakeConversations()
            val alarms = FakeAlarms(allowed = true)
            val firstFire = millis(2026, 12, 1, 9, 0, "UTC")
            val newerFire = millis(2026, 12, 1, 12, 0, "UTC")
            var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
            val enteredSubmit = CompletableDeferred<Unit>()
            val releaseSubmit = CompletableDeferred<Unit>()
            val mgr = manager(
                now = { currentTime },
                store = store,
                conversations = conversations,
                alarms = alarms,
                submit = { _, _ ->
                    enteredSubmit.complete(Unit)
                    releaseSubmit.await()
                    if (failSubmit) throw IllegalStateException("Transient failure")
                    "task-1"
                },
            )

            val once = assertIs<ScheduleCreateResult.Created>(
                mgr.create("Initial once", TaskSchedule.Once(firstFire, "UTC")),
            ).task
            alarms.armed.clear()
            alarms.cancelled.clear()

            currentTime = firstFire
            val fireJob = launch { mgr.onAlarmFired(once.id, firstFire) }
            enteredSubmit.await()

            val updated = assertIs<ScheduleUpdateResult.Updated>(
                mgr.update(once.id, "Rescheduled once", TaskSchedule.Once(newerFire, "UTC"), allowShell = null),
            ).task
            assertEquals(newerFire, updated.nextFireAtMillis)

            releaseSubmit.complete(Unit)
            fireJob.join()

            val after = store.get(once.id)!!
            assertTrue(after.enabled)
            assertEquals("Rescheduled once", after.prompt)
            assertEquals(TaskSchedule.Once(newerFire, "UTC"), after.schedule)
            assertEquals(newerFire, after.nextFireAtMillis)
            assertEquals(listOf(once.id to newerFire), alarms.armed)
            assertTrue(alarms.cancelled.isEmpty())
        }

        verifyPreserved(failSubmit = false)
        verifyPreserved(failSubmit = true)
    }

    @Test
    fun deleteWaitsForCreateToFinishArmingUnderRearmMutexLeavingNoZombieAlarm() = runTest {
        val enteredInsert = CompletableDeferred<Unit>()
        val releaseInsert = CompletableDeferred<Unit>()
        val alarmEvents = mutableListOf<String>()
        val store = FakeStore().apply {
            onInsert = {
                enteredInsert.complete(Unit)
                releaseInsert.await()
            }
        }
        val conversations = FakeConversations()
        val alarms = FakeAlarms(
            allowed = true,
            onSchedule = { id, trigger -> alarmEvents += "arm:$id:$trigger" },
            onCancel = { id -> alarmEvents += "cancel:$id" },
        )
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        val createJob = launch {
            assertIs<ScheduleCreateResult.Created>(
                mgr.create("Race schedule", TaskSchedule.Once(61_000L, "UTC")),
            )
        }
        enteredInsert.await()

        var deleted = false
        val deleteJob = launch { deleted = mgr.delete("sched-1") }
        yield()
        assertFalse(deleteJob.isCompleted)
        assertTrue(alarmEvents.isEmpty())

        releaseInsert.complete(Unit)
        createJob.join()
        deleteJob.join()

        assertTrue(deleted)
        assertNull(store.get("sched-1"))
        assertEquals(listOf("arm:sched-1:61000", "cancel:sched-1"), alarmEvents)
    }

    @Test
    fun cancelAndDeleteForProjectDisablesCancelsThenDeletesOnlyTargetProjectAndRetriesAfterFailure() = runTest {
        val log = mutableListOf<String>()
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        val aOnce = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project A once", TaskSchedule.Once(millis(2026, 12, 1, 9, 0, "UTC"), "UTC"), projectId = "proj-a"),
        ).task
        val aDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project A daily", TaskSchedule.Daily(10, 0, "UTC"), projectId = "proj-a"),
        ).task
        val bDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project B daily", TaskSchedule.Daily(11, 0, "UTC"), projectId = "proj-b"),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        // Fail mid-Phase 1 during alarm cancellation on the second schedule.
        var failCancel = true
        store.onUpdateEnabled = { id, enabled, _ -> log += "disable:$id:$enabled" }
        alarms.onCancel = { id ->
            log += "cancel:$id"
            if (failCancel && id == aDaily.id) error("AlarmManager transient failure")
        }
        store.onDelete = { id -> log += "delete:$id" }

        assertFailsWith<IllegalStateException> { mgr.cancelAndDeleteForProject("proj-a") }
        // Phase 2 never started; both Project A rows remain (already disabled) for retry.
        assertFalse(store.get(aOnce.id)!!.enabled)
        assertFalse(store.get(aDaily.id)!!.enabled)
        assertTrue(store.get(bDaily.id)!!.enabled)
        assertFalse(log.any { it.startsWith("delete:") })

        // Retry with failure mid-Phase 2 (during delete of second row).
        failCancel = false
        var failDelete = true
        store.onDelete = { id ->
            log += "delete:$id"
            if (failDelete && id == aDaily.id) error("DB transient failure")
        }
        log.clear()
        assertFailsWith<IllegalStateException> { mgr.cancelAndDeleteForProject("proj-a") }
        assertNull(store.get(aOnce.id))
        assertFalse(store.get(aDaily.id)!!.enabled)
        assertTrue(store.get(bDaily.id)!!.enabled)

        // Final retry finds the remaining already-disabled schedule, cancels its alarm, and deletes it.
        failDelete = false
        log.clear()
        mgr.cancelAndDeleteForProject("proj-a")
        assertNull(store.get(aOnce.id))
        assertNull(store.get(aDaily.id))
        assertEquals(bDaily, store.get(bDaily.id))
        assertEquals(
            listOf("disable:${aDaily.id}:false", "cancel:${aDaily.id}", "delete:${aDaily.id}"),
            log,
        )
    }

    @Test
    fun deletingProjectRejectsCreateUpdateSetEnabledAndRearmAllWithoutDeadlock() = runTest {
        val admissionLock = Mutex()
        val activeProjects = mutableSetOf("proj-a", "proj-b")
        val store = FakeStore()
        val conversations = FakeConversations().apply {
            // Simulate RoomConversationPort.delete acquiring admissionLock (deleteWhenIdle).
            onDelete = { admissionLock.withLock { /* must not deadlock */ } }
        }
        val alarms = FakeAlarms(allowed = true)
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            withTargetLifecycle = { action -> admissionLock.withLock { action() } },
            isProjectActive = { it in activeProjects },
        )

        val aDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project A daily", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        val bDaily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project B daily", TaskSchedule.Daily(10, 0, "UTC"), projectId = "proj-b"),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        // Race: project becomes DELETING right after conversations.create succeeds, before lifecycle lock.
        conversations.onCreate = { projectId ->
            if (projectId == "proj-a") activeProjects.remove("proj-a")
        }
        val racedCreate = mgr.create("Late schedule", TaskSchedule.Once(millis(2026, 12, 1, 12, 0, "UTC"), "UTC"), projectId = "proj-a")
        assertEquals(ScheduleCreateResult.ProjectUnavailable, racedCreate)
        assertEquals(setOf(aDaily.id, bDaily.id), store.rows.value.keys)
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf("conv-3"), conversations.deleted)
        assertTrue(conversations.created.none { it.id == "conv-3" })

        // Fast-path create when project is already DELETING creates zero conversations/schedules/alarms.
        conversations.onCreate = null
        val blockedCreate = mgr.create("After deleting", TaskSchedule.Once(millis(2026, 12, 1, 12, 0, "UTC"), "UTC"), projectId = "proj-a")
        assertEquals(ScheduleCreateResult.ProjectUnavailable, blockedCreate)
        assertEquals(2, conversations.created.size)

        // update, setEnabled, and delete cancel stale alarms and reject without mutating store or re-arming.
        store.onDelete = { error("store.delete must not run for DELETING project") }
        assertEquals(ScheduleUpdateResult.NotFound, mgr.update(aDaily.id, "Edited", TaskSchedule.Daily(12, 0, "UTC"), allowShell = null))
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setEnabled(aDaily.id, false))
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setEnabled(aDaily.id, true))
        assertFalse(mgr.delete(aDaily.id))
        store.onDelete = null
        assertEquals(aDaily, store.get(aDaily.id))
        assertEquals(listOf(aDaily.id, aDaily.id, aDaily.id, aDaily.id), alarms.cancelled)
        assertTrue(alarms.armed.isEmpty())

        // Advance time so BOTH Project A and Project B schedules are overdue; rearmAll cancels A with zero
        // catch-ups while still arming B and returning B's catch-up.
        currentTime = millis(2026, 12, 1, 11, 0, "UTC")
        alarms.armed.clear()
        alarms.cancelled.clear()
        val rearm = mgr.rearmAll(updateSystemZone = false)
        assertEquals(
            RearmResult(
                exactAlarmAllowed = true,
                armedCount = 1,
                cancelledCount = 1,
                catchUps = listOf(CatchUpRun(bDaily.id, millis(2026, 12, 1, 10, 0, "UTC"))),
            ),
            rearm,
        )
        assertEquals(listOf(aDaily.id), alarms.cancelled)
        assertEquals(listOf(bDaily.id to millis(2026, 12, 2, 10, 0, "UTC")), alarms.armed)
    }

    @Test
    fun staleAlarmFireForMissingDisabledOrDeletingProjectCancelsAlarmAndNeverRearms() = runTest {
        val admissionLock = Mutex()
        val activeProjects = mutableSetOf("proj-a")
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        val fireAt = millis(2026, 12, 1, 9, 0, "UTC")
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        var onSubmit: (suspend () -> String?)? = null
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                val handler = onSubmit
                if (handler != null) handler() else "task-${submissions.size}"
            },
            withTargetLifecycle = { action -> admissionLock.withLock { action() } },
            isProjectActive = { it in activeProjects },
        )

        // 1) Missing schedule cancels stale alarm and submits nothing.
        assertNull(mgr.onAlarmFired("ghost-schedule", fireAt))
        assertEquals(listOf("ghost-schedule"), alarms.cancelled)
        assertTrue(submissions.isEmpty())

        // 2) Disabled schedule cancels stale alarm and submits nothing.
        val disabled = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Disabled daily", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        assertIs<ScheduleUpdateResult.Updated>(mgr.setEnabled(disabled.id, false))
        alarms.armed.clear()
        alarms.cancelled.clear()
        assertNull(mgr.onAlarmFired(disabled.id, fireAt))
        assertEquals(listOf(disabled.id), alarms.cancelled)
        assertTrue(alarms.armed.isEmpty())
        assertTrue(submissions.isEmpty())

        // 3) DELETING project detected at pre-check cancels alarm, submits nothing, and does not re-arm.
        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Project A daily", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()
        activeProjects.remove("proj-a")
        currentTime = fireAt
        assertNull(mgr.onAlarmFired(daily.id, fireAt))
        assertEquals(listOf(daily.id), alarms.cancelled)
        assertTrue(alarms.armed.isEmpty())
        assertTrue(submissions.isEmpty())

        // 4) Concurrent race: project becomes DELETING between pre-check and TaskRunner.submit returning null.
        activeProjects.add("proj-a")
        alarms.armed.clear()
        alarms.cancelled.clear()
        onSubmit = {
            activeProjects.remove("proj-a")
            null
        }
        assertNull(mgr.onAlarmFired(daily.id, fireAt))
        assertEquals(listOf(daily.id), alarms.cancelled)
        assertTrue(alarms.armed.isEmpty())
        assertEquals(fireAt, store.get(daily.id)!!.nextFireAtMillis)
    }

    @Test
    fun taskWithNullOrStaleProjectIdWhoseConversationBelongsToDeletingProjectIsTreatedAsInactive() = runTest {
        val activeProjects = mutableSetOf("proj-active")
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        val fireAt = millis(2026, 12, 1, 9, 0, "UTC")
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(
            now = { now },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                "task-1"
            },
            isProjectActive = { it in activeProjects },
        )

        // Seed two rows: one with projectId = null whose conversation workspace is null (project DELETING),
        // and one with a stale active projectId whose conversation workspace resolves to a DELETING project.
        val nullProjTask = ScheduledTask(
            id = "sched-null-proj",
            prompt = "Orphaned null projectId",
            schedule = TaskSchedule.Daily(9, 0, "UTC"),
            conversationId = "conv-deleting-null",
            projectId = null,
            enabled = true,
            nextFireAtMillis = fireAt,
            createdAt = 10L,
        )
        val staleProjTask = ScheduledTask(
            id = "sched-stale-proj",
            prompt = "Stale projectId",
            schedule = TaskSchedule.Daily(10, 0, "UTC"),
            conversationId = "conv-deleting-stale",
            projectId = "proj-active",
            enabled = true,
            nextFireAtMillis = fireAt,
            createdAt = 20L,
        )
        store.insert(nullProjTask)
        store.insert(staleProjTask)
        conversations.workspaceFor = { id ->
            when (id) {
                "conv-deleting-null" -> null
                "conv-deleting-stale" -> ConversationWorkspace.Project("ws-del", projectId = "proj-deleting")
                else -> ConversationWorkspace.Plain
            }
        }

        val rearm = mgr.rearmAll(updateSystemZone = false)
        assertEquals(0, rearm.armedCount)
        assertEquals(2, rearm.cancelledCount)
        assertTrue(rearm.catchUps.isEmpty())
        assertEquals(listOf(nullProjTask.id, staleProjTask.id), alarms.cancelled)

        alarms.cancelled.clear()
        assertNull(mgr.onAlarmFired(nullProjTask.id, fireAt))
        assertNull(mgr.onAlarmFired(staleProjTask.id, fireAt))
        assertTrue(submissions.isEmpty())
        assertEquals(listOf(nullProjTask.id, staleProjTask.id), alarms.cancelled)

        assertEquals(ScheduleUpdateResult.NotFound, mgr.update(nullProjTask.id, "Edit", TaskSchedule.Daily(11, 0, "UTC"), allowShell = null))
        assertEquals(ScheduleUpdateResult.NotFound, mgr.setEnabled(staleProjTask.id, true))
        assertFalse(mgr.delete(nullProjTask.id))
        assertTrue(alarms.armed.isEmpty())
    }

    @Test
    fun rearmAllArmsPausedFutureOnceDailyWeeklyAndDisablesExpiredPausedOnceWithoutCatchUp() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = false)
        val submissions = mutableListOf<Pair<TaskRequest, String>>()
        // 2026-12-01 is Tuesday.
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(
            now = { currentTime },
            store = store,
            conversations = conversations,
            alarms = alarms,
            submit = { req, key ->
                submissions += req to key
                "task-${submissions.size}"
            },
        )

        val onceExpiredFire = millis(2026, 12, 1, 9, 0, "UTC")
        val onceFutureFire = millis(2026, 12, 1, 12, 0, "UTC")
        val onceExpired = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Expired while paused", TaskSchedule.Once(onceExpiredFire, "UTC")),
        ).also { assertTrue(it.pausedForPermission) }.task
        val onceFuture = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Still future once", TaskSchedule.Once(onceFutureFire, "UTC")),
        ).also { assertTrue(it.pausedForPermission) }.task
        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Paused daily", TaskSchedule.Daily(9, 30, "UTC")),
        ).also { assertTrue(it.pausedForPermission) }.task
        val weekly = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Paused weekly", TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 0, "UTC")),
        ).also { assertTrue(it.pausedForPermission) }.task

        assertTrue(alarms.armed.isEmpty())
        // A paused schedule must never run even if a stale alarm fires for it.
        assertNull(mgr.onAlarmFired(onceExpired.id, onceExpiredFire))
        assertTrue(submissions.isEmpty())

        // Advance time past onceExpired (09:00) and daily's 09:30 slot before granting permission.
        currentTime = millis(2026, 12, 1, 10, 0, "UTC")
        alarms.allowed = true
        alarms.armed.clear()
        alarms.cancelled.clear()

        val result = mgr.rearmAll(updateSystemZone = false)

        val expectedDailyNext = millis(2026, 12, 2, 9, 30, "UTC")
        val expectedWeeklyNext = millis(2026, 12, 3, 15, 0, "UTC")
        assertEquals(
            RearmResult(
                exactAlarmAllowed = true,
                armedCount = 3,
                cancelledCount = 1,
                catchUps = emptyList(),
            ),
            result,
        )
        assertEquals(
            setOf(
                onceFuture.id to onceFutureFire,
                daily.id to expectedDailyNext,
                weekly.id to expectedWeeklyNext,
            ),
            alarms.armed.toSet(),
        )
        assertEquals(listOf(onceExpired.id), alarms.cancelled)

        // Expired paused Once is disabled with zero catch-ups; others persist their computed nextFireAtMillis.
        assertFalse(store.get(onceExpired.id)!!.enabled)
        assertNull(store.get(onceExpired.id)!!.nextFireAtMillis)
        assertTrue(store.get(onceFuture.id)!!.enabled)
        assertEquals(onceFutureFire, store.get(onceFuture.id)!!.nextFireAtMillis)
        assertTrue(store.get(daily.id)!!.enabled)
        assertEquals(expectedDailyNext, store.get(daily.id)!!.nextFireAtMillis)
        assertTrue(store.get(weekly.id)!!.enabled)
        assertEquals(expectedWeeklyNext, store.get(weekly.id)!!.nextFireAtMillis)
    }

    @Test
    fun rearmAllZoneShiftWhilePermissionDeniedUpdatesZoneAndKeepsNextFireNull() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = false)
        val now = millis(2026, 12, 1, 3, 0, "UTC")
        val mgr = manager(
            now = { now },
            store = store,
            conversations = conversations,
            alarms = alarms,
            systemZone = { ZoneId.of("Asia/Jakarta") },
        )

        val daily = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Daily", TaskSchedule.Daily(9, 0, "Asia/Jakarta")),
        ).task
        val weekly = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Weekly", TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 0, "Asia/Jakarta")),
        ).task
        assertNull(store.get(daily.id)!!.nextFireAtMillis)
        assertNull(store.get(weekly.id)!!.nextFireAtMillis)

        val deniedRearm = mgr.rearmAll(updateSystemZone = true, overrideZoneId = "Asia/Tokyo")

        assertEquals(
            RearmResult(exactAlarmAllowed = false, armedCount = 0, cancelledCount = 2, catchUps = emptyList()),
            deniedRearm,
        )
        assertTrue(alarms.armed.isEmpty())
        assertEquals(TaskSchedule.Daily(9, 0, "Asia/Tokyo"), store.get(daily.id)!!.schedule)
        assertNull(store.get(daily.id)!!.nextFireAtMillis)
        assertEquals(TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.THURSDAY), 15, 0, "Asia/Tokyo"), store.get(weekly.id)!!.schedule)
        assertNull(store.get(weekly.id)!!.nextFireAtMillis)

        // Granting permission afterwards arms using the updated Asia/Tokyo zone with zero catch-ups.
        alarms.allowed = true
        val grantedRearm = mgr.rearmAll(updateSystemZone = false)
        assertEquals(
            RearmResult(exactAlarmAllowed = true, armedCount = 2, cancelledCount = 0, catchUps = emptyList()),
            grantedRearm,
        )
        assertEquals(millis(2026, 12, 2, 9, 0, "Asia/Tokyo"), store.get(daily.id)!!.nextFireAtMillis)
        assertEquals(millis(2026, 12, 3, 15, 0, "Asia/Tokyo"), store.get(weekly.id)!!.nextFireAtMillis)
    }

    @Test
    fun onScheduleCreatedHookFiresOnSuccessAndNeverOnInvalidOrUnavailableCreate() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = mutableListOf<Pair<String, Boolean>>()
        val mgr = manager(
            now = { 1_000L },
            store = store,
            conversations = conversations,
            alarms = alarms,
            isProjectActive = { it != "proj-dead" },
            onScheduleCreated = { task, paused -> events += task.id to paused },
        )

        assertEquals(ScheduleCreateResult.InvalidInput, mgr.create("   ", TaskSchedule.Once(5_000L, "UTC")))
        assertEquals(ScheduleCreateResult.ProjectUnavailable, mgr.create("Dead", TaskSchedule.Once(5_000L, "UTC"), "proj-dead"))
        assertTrue(events.isEmpty())

        val active = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Active", TaskSchedule.Once(5_000L, "UTC")),
        ).task
        alarms.allowed = false
        val paused = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Paused", TaskSchedule.Once(6_000L, "UTC")),
        ).task

        assertEquals(listOf(active.id to false, paused.id to true), events)
    }
}
