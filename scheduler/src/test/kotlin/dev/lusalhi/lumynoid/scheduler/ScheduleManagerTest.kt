package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.IdGenerator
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
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleManagerTest {

    private class FakeStore : ScheduledTaskStore {
        val rows = MutableStateFlow<Map<String, ScheduledTask>>(emptyMap())
        var onInsert: (suspend (ScheduledTask) -> Unit)? = null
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

        override fun observeAll(): Flow<List<ScheduledTask>> = rows.map { it.values.toList() }

        override suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean {
            if (yieldOnUpdate) yield()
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
        ): Boolean {
            if (yieldOnUpdate) yield()
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (
                id to existing.copy(
                    prompt = prompt,
                    schedule = schedule,
                    enabled = enabled,
                    nextFireAtMillis = nextFireAtMillis,
                )
            )
            return true
        }

        override suspend fun delete(id: String): Boolean {
            if (yieldOnDelete) yield()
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
        private var nextId = 1

        override suspend fun create(firstMessage: String, projectId: String?): Conversation {
            if (failProject && projectId != null) error("Project unavailable")
            val conversation = Conversation("conv-${nextId++}", ConversationTitle.from(firstMessage), 100L, 100L, projectId)
            created += conversation
            return conversation
        }

        override suspend fun workspace(id: String): ConversationWorkspace? = ConversationWorkspace.Plain
        override suspend fun latest(): Conversation? = created.lastOrNull()
        override fun observeAll(): Flow<List<Conversation>> = MutableStateFlow(created.toList())
        override suspend fun rename(id: String, title: String): Boolean = true
        override suspend fun delete(id: String): Boolean {
            if (yieldOnDelete) yield()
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
    fun exactAlarmDeniedReturnsPermissionRequiredWithNoWrites() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = false)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        val result = mgr.create("Check status", TaskSchedule.Once(5_000L, "UTC"))

        assertEquals(ScheduleCreateResult.ExactAlarmPermissionRequired, result)
        assertTrue(store.rows.value.isEmpty())
        assertTrue(conversations.created.isEmpty())
        assertTrue(alarms.armed.isEmpty())
    }

    @Test
    fun securityExceptionWhenArmingRollsBackScheduleAndConversation() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true, throwSecurityOnSchedule = true)
        val mgr = manager(now = { 1_000L }, store = store, conversations = conversations, alarms = alarms)

        val result = mgr.create("Check status", TaskSchedule.Once(5_000L, "UTC"))

        assertEquals(ScheduleCreateResult.ExactAlarmPermissionRequired, result)
        assertTrue(store.rows.value.isEmpty())
        assertTrue(conversations.created.isEmpty())
        assertEquals(listOf("conv-1"), conversations.deleted)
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
            mgr.update(created.id, "  Updated prompt  ", newSchedule),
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
            mgr.update(created.id, "Edited while off", newSchedule),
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
    fun updateRejectsMissingIdInvalidInputAndPermissionDenialWithoutWrites() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val mgr = manager(now = { now }, store = store, conversations = conversations, alarms = alarms)

        assertEquals(
            ScheduleUpdateResult.NotFound,
            mgr.update("missing-id", "Prompt", TaskSchedule.Daily(9, 0, "UTC")),
        )

        val created = assertIs<ScheduleCreateResult.Created>(
            mgr.create("Original", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        alarms.armed.clear()

        // Invalid inputs leave store and alarms untouched.
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "   ", TaskSchedule.Daily(10, 0, "UTC")))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Once(now, "UTC")))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Daily(25, 0, "UTC")))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Daily(10, 0, "No/Zone")))
        assertEquals(ScheduleUpdateResult.InvalidInput, mgr.update(created.id, "Ok", TaskSchedule.Weekly(emptySet(), 10, 0, "UTC")))
        assertEquals(created, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())

        // Exact alarm denied when enabled makes no DB writes.
        alarms.allowed = false
        assertEquals(
            ScheduleUpdateResult.ExactAlarmPermissionRequired,
            mgr.update(created.id, "Changed", TaskSchedule.Daily(10, 0, "UTC")),
        )
        assertEquals(created, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())

        // SecurityException during arm-before-persist makes zero DB mutations.
        alarms.allowed = true
        alarms.throwSecurityOnSchedule = true
        assertEquals(
            ScheduleUpdateResult.ExactAlarmPermissionRequired,
            mgr.update(created.id, "Changed", TaskSchedule.Daily(10, 0, "UTC")),
        )
        assertEquals(created, store.get(created.id))
        assertTrue(alarms.armed.isEmpty())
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
    fun setEnabledTrueRejectsPastOnceAndDeniedOrThrowingExactAlarmWithoutWrites() = runTest {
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

        // Denied permission keeps daily disabled.
        alarms.allowed = false
        assertEquals(ScheduleUpdateResult.ExactAlarmPermissionRequired, mgr.setEnabled(daily.id, true))
        assertFalse(store.get(daily.id)!!.enabled)
        assertNull(store.get(daily.id)!!.nextFireAtMillis)

        // SecurityException on arm-before-persist keeps daily disabled with zero DB writes.
        alarms.allowed = true
        alarms.throwSecurityOnSchedule = true
        assertEquals(ScheduleUpdateResult.ExactAlarmPermissionRequired, mgr.setEnabled(daily.id, true))
        assertFalse(store.get(daily.id)!!.enabled)
        assertNull(store.get(daily.id)!!.nextFireAtMillis)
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
                mgr.update(once.id, "Rescheduled once", TaskSchedule.Once(newerFire, "UTC")),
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
}
