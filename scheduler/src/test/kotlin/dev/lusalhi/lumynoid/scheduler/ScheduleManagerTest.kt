package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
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

        override suspend fun insert(task: ScheduledTask) {
            onInsert?.invoke(task)
            rows.value = rows.value + (task.id to task)
        }

        override suspend fun get(id: String): ScheduledTask? = rows.value[id]

        override fun observeAll(): Flow<List<ScheduledTask>> = rows.map { it.values.toList() }

        override suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(enabled = enabled, nextFireAtMillis = nextFireAtMillis))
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
            cancelled += scheduleId
        }
    }

    private fun manager(
        now: Long = 1_000L,
        store: FakeStore = FakeStore(),
        conversations: FakeConversations = FakeConversations(),
        alarms: FakeAlarms = FakeAlarms(),
        submit: suspend (TaskRequest, String) -> String? = { _, _ -> "task-1" },
    ): ScheduleManager {
        var seq = 1
        return ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = submit,
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
        )
    }

    @Test
    fun createWithValidOnceInputCreatesResultChatSavesScheduleAndArmsExactAlarm() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = 1_000L, store = store, conversations = conversations, alarms = alarms)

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
    fun blankPromptOrNonFutureTimeOrBadZoneReturnsInvalidInputWithNoWrites() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(now = 1_000L, store = store, conversations = conversations, alarms = alarms)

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
        val mgr = manager(now = 1_000L, store = store, conversations = conversations, alarms = alarms)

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
        val mgr = manager(now = 1_000L, store = store, conversations = conversations, alarms = alarms)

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
            now = 1_000L,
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
    fun onAlarmFiredHandlesDuplicateRunKeyRejectionCleanlyAndDisablesOnceRow() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val mgr = manager(
            now = 1_000L,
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
        val mgr1 = manager(now = 1_000L, store = store1, conversations = conversations1)

        val job1 = launch { mgr1.create("Check", TaskSchedule.Once(5_000L, "UTC")) }
        enteredInsert.await()
        job1.cancel()
        job1.join()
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
        val mgr2 = manager(now = 1_000L, store = store2, conversations = conversations2, alarms = alarms2)

        job2 = launch { mgr2.create("Check", TaskSchedule.Once(5_000L, "UTC")) }
        job2.join()
        assertTrue(store2.rows.value.isEmpty())
        assertTrue(conversations2.created.isEmpty())
        assertEquals(listOf("conv-1"), conversations2.deleted)
    }
}
