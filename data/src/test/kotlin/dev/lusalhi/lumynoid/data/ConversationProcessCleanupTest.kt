package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.UuidV7
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Story 11.3: deleting a chat or a project stops its background processes first (AD-29). The registry, the admission gate and
 * the scratch and workspace deletion are fakes that write to one shared log, so the order of the steps is what is asserted.
 */
class ConversationProcessCleanupTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val blobRoot get() = File(folder.root, "event-blobs")

    private val log = mutableListOf<String>()

    /** Conversations whose shell grant was revoked (AD-29), in order. Kept apart from [log]. */
    private val revoked = mutableListOf<String>()

    /** True while the fake admission gate is held. */
    private var inGate = false

    /** Conversations the runner reports as having unfinished work. */
    private val pending = mutableSetOf<String>()

    private inner class RecordingProcesses : BackgroundProcessPort {
        override val processes: StateFlow<List<BackgroundProcess>> = MutableStateFlow(emptyList())
        val blocked = mutableSetOf<String>()

        /** Runs when [stopFor] is called, to play out what happens while the processes are being stopped. */
        var onStop: suspend (String) -> Unit = {}

        override suspend fun stop(processId: String, reason: StopReason) = error("not used")
        override suspend fun stopAll(reason: StopReason) = error("not used")

        override suspend fun stopFor(conversationId: String, reason: StopReason) {
            assertFalse(inGate, "stopFor must run outside the admission gate")
            assertTrue(conversationId in blocked, "starts must be refused while the processes stop")
            assertTrue(conversationId in revoked, "the shell grant ends before the processes stop")
            log += "stop $conversationId $reason"
            onStop(conversationId)
        }

        override fun blockStarts(conversationId: String) {
            blocked += conversationId
            log += "block $conversationId${if (inGate) " (gate)" else ""}"
        }

        override fun unblockStarts(conversationId: String) {
            blocked -= conversationId
            log += "unblock $conversationId"
        }

        override suspend fun forget(conversationId: String) {
            log += "forget $conversationId"
        }

        override suspend fun logTail(conversationId: String, processId: String): String? = null
    }

    private val processes = RecordingProcesses()

    private val scratch = object : ChatWorkspacePort {
        var failing = false
        override suspend fun delete(conversationId: String) {
            if (failing) throw IOException("scratch tree is busy")
            log += "scratch $conversationId"
        }

        override suspend fun sweep(liveConversationIds: suspend () -> Set<String>) = error("the data layer never sweeps")
    }

    private val withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit = { action ->
        inGate = true
        try {
            action(pending)
        } finally {
            inGate = false
        }
    }

    private val deleteWhenIdle: suspend (String, suspend () -> Unit) -> Boolean = { id, delete ->
        if (id in pending) {
            false
        } else {
            inGate = true
            try {
                delete()
            } finally {
                inGate = false
            }
            true
        }
    }

    private fun open(): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(folder.newFile("lumynoid.db").path) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()

    private fun chats(dao: LumynoidDao) = RoomConversationPort(
        dao, UuidV7, Clock { 1L }, EventBlobStore(blobRoot), withLifecycle, deleteWhenIdle, scratch, processes = { processes },
        revokeConversationGrant = { revoked += it },
    )

    private fun projects(dao: LumynoidDao, chats: RoomConversationPort, deleteWorkspace: suspend (String) -> Unit = { log += "workspace $it" }) =
        RoomProjectPort(dao, UuidV7, chats, withLifecycle, deleteWorkspace, processes = { processes })

    private suspend fun seedEvent(dao: LumynoidDao, conversationId: String, workspaceId: String?) {
        val events = RoomEventRepository(dao, EventBlobStore(blobRoot))
        events.createTask("t-$conversationId", TaskRequest(Origin.User, conversationId, "x"), 1L, workspaceId)
        events.append(conversationId, TaskEvent.UserMessage("e-$conversationId", "t-$conversationId", 2L, Origin.User, "x"))
    }

    @Test
    fun aPlainChatBlocksInsideTheGateThenStopsOutsideItThenDeletesThenForgets() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("plain")
        seedEvent(db.dao(), chat.id, null)

        assertTrue(port.delete(chat.id))

        assertEquals(
            listOf(
                "block ${chat.id} (gate)",
                "stop ${chat.id} CHAT_DELETED",
                "scratch ${chat.id}",
                "forget ${chat.id}",
                "unblock ${chat.id}",
            ),
            log,
        )
        assertTrue(db.dao().conversationIds().isEmpty())
        db.close()
    }

    @Test
    fun deletingAChatRevokesItsShellGrantAndANeighbourKeepsIt() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("granted")
        val neighbour = port.create("neighbour")

        assertTrue(port.delete(chat.id))

        // Revoked before the processes stop and again once the data is gone; ending a grant twice is harmless.
        assertEquals(setOf(chat.id), revoked.toSet())
        assertTrue(neighbour.id !in revoked)
        db.close()
    }

    @Test
    fun aGrantMadeBetweenThePhasesIsRevokedOnceTheChatDataIsDeleted() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("granted late")
        // After the processes stopped, a task is admitted and the user grants all commands; the chat is then deleted anyway.
        processes.onStop = { revoked.clear() }

        assertTrue(port.delete(chat.id))

        assertEquals(listOf(chat.id), revoked)
        db.close()
    }

    @Test
    fun deletingAProjectRevokesTheShellGrantOfEveryMember() = runTest {
        val db = open()
        val port = chats(db.dao())
        val projects = projects(db.dao(), port)
        val project = assertNotNull(projects.create("P"))
        val first = port.create("one", project.id)
        val second = port.create("two", project.id)

        assertTrue(projects.delete(project.id))

        assertEquals(setOf(first.id, second.id), revoked.toSet())
        db.close()
    }

    @Test
    fun aBusyChatKeepsItsShellGrant() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("busy")
        pending += chat.id

        assertFalse(port.delete(chat.id))

        assertEquals(emptyList(), revoked)
        db.close()
    }

    @Test
    fun aBusyChatIsNeitherBlockedNorStopped() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("busy")
        pending += chat.id

        assertFalse(port.delete(chat.id))

        assertEquals(emptyList(), log)
        assertEquals(setOf(chat.id), db.dao().conversationIds().toSet())
        db.close()
    }

    @Test
    fun aChatReferencedBySchedulesKeepsItsProcessesAndItsData() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("scheduled")
        RoomScheduledTaskStore(db.dao()).insert(
            ScheduledTask(
                id = "sched", prompt = "p", schedule = TaskSchedule.Daily(9, 0, "UTC"), conversationId = chat.id,
                projectId = null, enabled = true, nextFireAtMillis = 1_800_000_000_000L, createdAt = 1L,
            ),
        )

        assertFalse(port.delete(chat.id))

        assertEquals(emptyList(), log)
        assertEquals(setOf(chat.id), db.dao().conversationIds().toSet())
        db.close()
    }

    @Test
    fun aTaskAdmittedWhileTheProcessesStopKeepsTheDataAndLiftsTheBlock() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("raced")
        processes.onStop = { pending += it }

        assertFalse(port.delete(chat.id))

        assertEquals(listOf("block ${chat.id} (gate)", "stop ${chat.id} CHAT_DELETED", "unblock ${chat.id}"), log)
        assertEquals(setOf(chat.id), db.dao().conversationIds().toSet())
        assertTrue(processes.blocked.isEmpty())
        db.close()
    }

    @Test
    fun aFailedDataDeleteLiftsTheBlockAndKeepsTheEntriesForTheRetry() = runTest {
        val db = open()
        val port = chats(db.dao())
        val chat = port.create("failing")
        scratch.failing = true

        assertFailsWith<IOException> { port.delete(chat.id) }
        assertEquals(listOf("block ${chat.id} (gate)", "stop ${chat.id} CHAT_DELETED", "unblock ${chat.id}"), log)
        assertEquals(setOf(chat.id), db.dao().conversationIds().toSet())

        scratch.failing = false
        log.clear()
        assertTrue(port.delete(chat.id))
        assertTrue(log.contains("forget ${chat.id}"))
        // Already gone: a repeat neither blocks nor stops anything.
        log.clear()
        assertTrue(port.delete(chat.id))
        assertEquals(emptyList(), log)
        db.close()
    }

    @Test
    fun deletingAProjectChatStopsItsProcessesAndKeepsTheProjectWorkspace() = runTest {
        val db = open()
        val port = chats(db.dao())
        val projects = projects(db.dao(), port)
        val project = assertNotNull(projects.create("P"))
        val chat = port.create("member", project.id)

        assertTrue(port.delete(chat.id))

        assertEquals(
            listOf("block ${chat.id} (gate)", "stop ${chat.id} CHAT_DELETED", "scratch ${chat.id}", "forget ${chat.id}", "unblock ${chat.id}"),
            log,
        )
        assertTrue(log.none { it.startsWith("workspace") })
        assertEquals(listOf(project.id), projects.observeAll().first().map { it.id })
        db.close()
    }

    @Test
    fun deletingAProjectStopsEveryMemberBeforeAnyChatDataAndTheWorkspace() = runTest {
        val db = open()
        val port = chats(db.dao())
        val projects = projects(db.dao(), port)
        val project = assertNotNull(projects.create("P"))
        val first = port.create("one", project.id)
        val second = port.create("two", project.id)
        seedEvent(db.dao(), first.id, project.workspaceId)
        seedEvent(db.dao(), second.id, project.workspaceId)
        processes.onStop = { id ->
            // Every chat row is still there while any process ends.
            assertTrue(db.dao().conversationIds().containsAll(listOf(first.id, second.id)), id)
        }

        assertTrue(projects.delete(project.id))

        val stops = log.indices.filter { log[it].startsWith("stop ") }
        val firstData = log.indexOfFirst { it.startsWith("scratch ") }
        val workspace = log.indexOf("workspace ${project.workspaceId}")
        assertEquals(setOf("stop ${first.id} PROJECT_DELETED", "stop ${second.id} PROJECT_DELETED"), stops.map { log[it] }.toSet())
        assertTrue(stops.all { it < firstData }, log.toString())
        assertTrue(firstData < workspace, log.toString())
        assertEquals(
            setOf("block ${first.id} (gate)", "block ${second.id} (gate)"),
            log.filter { it.startsWith("block ") }.toSet(),
        )
        assertTrue(log.indexOf("block ${second.id} (gate)") < log.indexOfFirst { it.startsWith("stop ") }, log.toString())
        assertTrue(log.indexOf("forget ${first.id}") < workspace && log.indexOf("forget ${second.id}") < workspace, log.toString())
        assertTrue(processes.blocked.isEmpty())
        assertTrue(db.dao().conversationIds().isEmpty())
        db.close()
    }

    @Test
    fun aBusyProjectBlocksAndStopsNothing() = runTest {
        val db = open()
        val port = chats(db.dao())
        val projects = projects(db.dao(), port)
        val project = assertNotNull(projects.create("P"))
        val chat = port.create("working", project.id)
        pending += chat.id

        assertFalse(projects.delete(project.id))

        assertEquals(emptyList(), log)
        db.close()
    }

    @Test
    fun aFailedProjectDeletionLiftsTheBlockAndTheRetryFindsNoMemberLeft() = runTest {
        val db = open()
        val port = chats(db.dao())
        var fail = true
        val projects = projects(db.dao(), port) { id -> if (fail) throw IOException("volume gone") else log += "workspace $id" }
        val project = assertNotNull(projects.create("P"))
        val chat = port.create("member", project.id)

        assertFailsWith<IOException> { projects.delete(project.id) }
        assertEquals("unblock ${chat.id}", log.last())
        assertTrue(processes.blocked.isEmpty())
        log.clear()

        fail = false
        assertTrue(projects.delete(project.id))
        // The chat is gone already: the resume has no member left to block, and still ends in the workspace delete.
        assertEquals(listOf("workspace ${project.workspaceId}"), log)
        db.close()
    }

    @Test
    fun resumingBlocksTheMembersThatStillExist() = runTest {
        val db = open()
        val port = chats(db.dao())
        val projects = projects(db.dao(), port)
        val project = assertNotNull(projects.create("P"))
        val chat = port.create("member", project.id)
        db.dao().markProjectDeleting(project.id)

        assertTrue(projects.delete(project.id))

        assertEquals("block ${chat.id} (gate)", log.first())
        assertTrue(log.contains("stop ${chat.id} PROJECT_DELETED"))
        db.close()
    }
}
