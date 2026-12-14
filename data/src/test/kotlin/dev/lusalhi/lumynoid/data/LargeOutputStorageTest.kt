package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SpillPort
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.UuidV7
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.core.withExcerpt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A large tool output is a blob, and the log's row has the excerpt, so only opening that one result reads the blob (AD-19, AD-31). */
class LargeOutputStorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val blobRoot get() = File(folder.root, "event-blobs")
    private val blobs get() = blobRoot.walkTopDown().filter { it.isFile }.toList()
    private val events = mutableListOf<String>()

    private fun open(file: File): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(file.path) { LumynoidDatabase_Impl() }.setDriver(BundledSQLiteDriver()).build()

    private val scratch = object : ChatWorkspacePort {
        override suspend fun delete(conversationId: String) { events += "scratch $conversationId" }
        override suspend fun sweep(liveConversationIds: suspend () -> Set<String>) = error("the data layer never sweeps")
    }

    private val spills = object : SpillPort {
        var failing = false
        override suspend fun write(scope: WorkspaceScope, conversationId: String, callId: String, text: String): String? =
            "/workspace/.lumynoid/output/$conversationId/$callId.txt"

        override suspend fun delete(scope: WorkspaceScope, conversationId: String) {
            if (failing) throw IOException("busy")
            events += "spill $scope $conversationId"
        }
    }

    private fun chats(dao: LumynoidDao) = RoomConversationPort(
        dao, UuidV7, Clock { 1L }, EventBlobStore(blobRoot), { action -> action(emptySet()) }, { _, delete -> delete(); true }, scratch, spills,
    )

    private fun projects(dao: LumynoidDao, chats: RoomConversationPort) =
        RoomProjectPort(dao, UuidV7, chats, { action -> action(emptySet()) }, { events += "workspace" })

    private fun result(id: String, output: String, hint: TruncationHint? = TruncationHint.TEXT, path: String? = "/workspace/full.txt") =
        TaskEvent.ToolResult(id, "t", 3L, "call-$id", ToolOutcome(output, truncationHint = hint, succeeded = true), spillPath = path)

    private suspend fun RoomEventRepository.start(conversationId: String) =
        createTask("t", TaskRequest(Origin.User, conversationId, "x"), 1L, workspaceId = null)

    @Test
    fun aHundredLargeResultsAreListedWithoutTheirBlobsAndOpenedOneByOne() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val io = CountingDispatcher()
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot), io)
            repository.start(chat.id)
            fun stored(index: Int) = result("r$index", "$index ".padEnd(1024 * 1024, 'x'))
            for (index in 0 until 100) repository.append(chat.id, stored(index))
            assertEquals(100, blobs.size)
            assertTrue(blobs.all { it.length() >= 1024 * 1024 })
            assertTrue(db.dao().events(chat.id).all { it.payload.length < 10_000 })

            // All blob work goes through the dispatcher. Rebuilding the list for a new event does none of it.
            repository.append(chat.id, TaskEvent.AssistantMessage("a", "t", 4L, "done"))
            val before = io.dispatched.get()
            val listed = repository.observe(chat.id).first()
            assertEquals(List(100) { stored(it).withExcerpt() }, listed.dropLast(1))
            assertEquals(listed, repository.history(chat.id))
            assertEquals(listOf("t"), repository.unfinishedTasks().map { it.taskId })
            assertEquals(before, io.dispatched.get())

            // Opening one result reads one blob.
            assertEquals(stored(42), repository.event(chat.id, "r42"))
            assertEquals(before + 1, io.dispatched.get())
        } finally {
            db.close()
        }
    }

    @Test
    fun aMissingOrDamagedBlobLeavesTheExcerpt() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
            repository.start(chat.id)
            val event = result("r", "é".repeat(20_000))
            repository.append(chat.id, event)
            assertEquals(event, repository.event(chat.id, "r"))

            val blob = blobs.single()
            blob.writeBytes(blob.readBytes().also { it[100] = 'x'.code.toByte() })
            val shown = assertIs<TaskEvent.ToolResult>(repository.event(chat.id, "r"))
            assertEquals(event.withExcerpt(), shown)
            assertEquals(20_000, shown.outcome.fullOutputChars)
            assertTrue(blob.delete())
            assertEquals(event.withExcerpt(), repository.event(chat.id, "r"))
            assertNull(repository.event(chat.id, "unknown"))
        } finally {
            db.close()
        }
    }

    @Test
    fun anExcerptThatFitsARowInBytesIsKeptThereHoweverManyCharactersItHas() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val io = CountingDispatcher()
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot), io)
            repository.start(chat.id)
            val plain = result("r", "x".repeat(300_000))
            val event = plain.copy(outcome = plain.outcome.copy(sourceUrls = listOf("https://fixture.example/" + "s".repeat(150_000))))
            repository.append(chat.id, event)
            val before = io.dispatched.get()
            assertEquals(listOf<TaskEvent>(event.withExcerpt()), repository.history(chat.id))
            assertEquals(before, io.dispatched.get())
            assertEquals(event, repository.event(chat.id, "r"))
        } finally {
            db.close()
        }
    }

    @Test
    fun onlyAResultOverTheLimitWithTheTextHintGetsAnExcerptRow() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
            repository.start(chat.id)
            val inline = listOf(
                result("whole", "x".repeat(16_000)), result("unhinted", "x".repeat(50_000), hint = null),
                result("file", """{"content":"${"x".repeat(32_768)}"}""", hint = TruncationHint.FILE_CONTENT),
            )
            for (event in inline) repository.append(chat.id, event)
            assertEquals(emptyList(), blobs)
            assertEquals(inline, repository.history(chat.id))
            assertEquals(inline.map { TaskEventJson.encode(it) }, db.dao().events(chat.id).map { it.payload })

            // Too big for a row and without an excerpt: the whole event is a blob that reading the log reads, as before.
            val big = result("big", "x".repeat(300_000), hint = null)
            repository.append(chat.id, big)
            assertEquals(1, blobs.size)
            assertEquals(big, repository.history(chat.id).last())
            assertEquals(big, repository.event(chat.id, "big"))
        } finally {
            db.close()
        }
    }

    @Test
    fun aNoteChangeThatPushesTheEventOverTheLimitComesBackWholeFromTheLogAndFromOpeningIt() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
            repository.start(chat.id)
            // 16 KiB before and after is far below the limit, so the result is made large with the many characters that JSON escapes.
            val before = "\"\n".repeat(80_000)
            val after = "\\\t".repeat(80_000)
            val change = TaskEvent.ToolResult(
                "note", "t", 3L, "call-note",
                ToolOutcome("Saved.", succeeded = true, effect = MemoryChange("MEMORY.md", before, after)),
            )
            assertTrue(TaskEventJson.encode(change).length > 256 * 1024)
            repository.append(chat.id, change)
            assertEquals(1, blobs.size)
            assertEquals(change, repository.history(chat.id).last())
            assertEquals(change, repository.event(chat.id, "note"))
            assertEquals(MemoryChange("MEMORY.md", before, after), (repository.event(chat.id, "note") as TaskEvent.ToolResult).outcome.effect)
        } finally {
            db.close()
        }
    }

    @Test
    fun aProjectIsActiveForANoteWriteUntilItsDeletionStarts() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val projects = projects(db.dao(), chats(db.dao()))
            val project = assertNotNull(projects.create("Notes"))
            val dao = db.dao()
            assertEquals(project.workspaceId, dao.activeWorkspaceId(project.id))
            assertNull(dao.activeWorkspaceId("no-such-project"))
            dao.markProjectDeleting(project.id)
            assertNull(dao.activeWorkspaceId(project.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun aResultAnOlderVersionStoredInItsRowStaysWhole() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val chat = chats(db.dao()).create("x")
            val old = result("old", "x".repeat(40_000), path = null)
            db.dao().insertEvent(TaskEventEntity(id = "old", taskId = "t", conversationId = chat.id, at = 3L, payload = TaskEventJson.encode(old)))
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
            assertEquals(listOf<TaskEvent>(old), repository.history(chat.id))
            assertEquals(old, repository.event(chat.id, "old"))
        } finally {
            db.close()
        }
    }

    @Test
    fun aResultThatCannotBeInsertedLeavesNoBlob() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            assertFailsWith<Exception> {
                RoomEventRepository(db.dao(), EventBlobStore(blobRoot)).append("no-such-chat", result("r", "x".repeat(20_000)))
            }
            assertEquals(emptyList(), blobs)
        } finally {
            db.close()
        }
    }

    /** The text a running task sent for a result, and what later tasks send after the app was closed and opened again. */
    @Test
    fun theMessageBuiltFromTheLogIsTheOneTheRunningTaskSent() = runBlocking {
        val file = folder.newFile("lumynoid.db")
        val output = "0123456789é😀\n".repeat(30_000)
        val sent = mutableListOf<LlmRequest>()
        var db = open(file)
        val chatId = chats(db.dao()).create("x").id

        suspend fun ask(text: String) {
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
                val runner = TaskRunner(
                    LlmPort { request ->
                        sent += request
                        if (request.messages.any { it.role == Role.TOOL }) flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done())
                        else flowOf(LlmChunk.ToolCallDelta(0, "shell_exec", "{}"), LlmChunk.Done())
                    },
                    repository, scope, ids = UuidV7, tools = ToolRegistry(listOf(ToolProvider { listOf(Printer(output)) })),
                    resolveWorkspace = chats(db.dao())::workspace, spills = spills,
                )
                val id = runner.submit(TaskRequest(Origin.User, chatId, text))
                withTimeout(30_000) { repository.observe(chatId).first { log -> log.any { it is TaskEvent.TaskFinished && it.taskId == id } } }
            } finally {
                scope.cancel()
            }
        }

        ask("run it")
        val live = sent.last().messages.single { it.role == Role.TOOL }
        val call = sent.last().messages.flatMap { it.toolCalls }.single()
        assertTrue(live.content.endsWith("\n[Full output: /workspace/.lumynoid/output/$chatId/${call.id}.txt. Read it in parts with shell_read_file.]"))
        ask("same run, next task")
        db.close()
        // A restart, and even a lost blob, changes nothing the model gets.
        assertTrue(blobRoot.deleteRecursively())
        db = open(file)
        ask("after a restart")
        db.close()
        assertEquals(4, sent.size)
        for (request in sent.drop(2)) assertEquals(live, request.messages.single { it.role == Role.TOOL })
    }

    @Test
    fun aProjectChatsFilesAreDeletedBeforeItAndAFailureKeepsTheChat() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val port = chats(db.dao())
            val project = assertNotNull(projects(db.dao(), port).create("A"))
            val chat = port.create("x", project.id)
            val workspace = assertIs<ConversationWorkspace.Project>(port.workspace(chat.id))
            val repository = RoomEventRepository(db.dao(), EventBlobStore(blobRoot))
            repository.start(chat.id)
            repository.append(chat.id, result("r", "x".repeat(20_000)))

            spills.failing = true
            assertFailsWith<IOException> { port.delete(chat.id) }
            assertNotNull(port.workspace(chat.id))
            // Nothing of the chat is gone yet: its result still opens whole.
            assertEquals(result("r", "x".repeat(20_000)), repository.event(chat.id, "r"))

            spills.failing = false
            assertTrue(port.delete(chat.id))
            assertEquals(listOf("spill ${WorkspaceScope.Project(workspace.workspaceId, project.id)} ${chat.id}", "scratch ${chat.id}"), events)
            assertNull(port.workspace(chat.id))
            assertEquals(emptyList(), blobs)
        } finally {
            db.close()
        }
    }

    @Test
    fun aPlainChatAndADeletedProjectNeedNoFileDeleteOfTheirOwn() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            spills.failing = true
            val port = chats(db.dao())
            val plain = port.create("plain")
            assertTrue(port.delete(plain.id))
            val projects = projects(db.dao(), port)
            val project = assertNotNull(projects.create("A"))
            port.create("x", project.id)
            assertTrue(projects.delete(project.id))
            assertEquals("workspace", events.last())
            assertFalse(events.any { it.startsWith("spill") })
        } finally {
            db.close()
        }
    }
}

private class CountingDispatcher : CoroutineDispatcher() {
    val dispatched = AtomicInteger()
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatched.incrementAndGet()
        block.run()
    }
}

private class Printer(private val output: String) : Tool {
    override val name = "shell_exec"
    override val description = "Prints"
    override val inputSchema = JsonObject(emptyMap())
    override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
    override fun describe(args: JsonObject) = UiText("card.fixture")
    override suspend fun execute(args: JsonObject, context: ToolContext) =
        ToolOutcome(output, truncationHint = TruncationHint.TEXT, succeeded = true)
}
