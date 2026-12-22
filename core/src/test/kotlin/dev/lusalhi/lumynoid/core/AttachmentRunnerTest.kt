package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A log that can be told to fail where a user message is stored (AD-33). */
private class FailingLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    private val conversations = linkedMapOf<String, String>()
    var createResult = true
    var createFails = false
    var failQueued = false
    var failMessage = false

    /** The message is stored and then the write reports a failure, as a cancelled write that had already committed would. */
    var failMessageAfterStoring = false

    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
        if (createFails) error("task row failed")
        if (!createResult) return false
        conversations[taskId] = request.conversationId
        return true
    }

    override suspend fun append(conversationId: String, event: TaskEvent) {
        if (failQueued && event is TaskEvent.TaskQueued) error("queued failed")
        if (failMessage && event is TaskEvent.UserMessage) error("message failed")
        state.value += event
        if (failMessageAfterStoring && event is TaskEvent.UserMessage) error("cut off after the commit")
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> = state.map { it }
    override suspend fun history(conversationId: String): List<TaskEvent> = state.value
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
}

private class RecordingPort : AttachmentPort {
    var places = 0
    val gaveBack = mutableListOf<PlacedAttachment>()
    var failWith: AttachmentFailure? = null
    var scope: WorkspaceScope? = null

    override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): AttachmentPlacement {
        places++
        this.scope = scope
        failWith?.let { return AttachmentPlacement.Refused(it) }
        return AttachmentPlacement.Placed(files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) })
    }

    override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) {
        gaveBack += placed
    }
}

private class Seq : IdGenerator {
    private var n = 0
    override fun next() = "id-${n++}"
}

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentRunnerTest {
    private val csv = StagedAttachment("data.csv", "text/csv", 48213, "/cache/attachments/run/1")
    private val notes = StagedAttachment("notes.txt", "text/plain", 12, "/cache/attachments/run/2")
    private val project = ConversationWorkspace.Project("ws-1", "proj-1")

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private fun runner(
        log: EventRepository,
        scope: CoroutineScope,
        port: AttachmentPort?,
        seen: MutableList<LlmRequest> = mutableListOf(),
        workspace: ConversationWorkspace = project,
    ) = TaskRunner(
        LlmPort { request -> seen += request; flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done()) },
        log, scope, Clock { 5L }, Seq(), resolveWorkspace = { workspace }, zoneId = { null }, attachmentPort = port,
    )

    @Test
    fun filesAreMovedIntoTheTasksWorkspaceAndTheMessageRecordsThem() = runnerTest { scope ->
        val log = FailingLog()
        val port = RecordingPort()
        val seen = mutableListOf<LlmRequest>()
        runner(log, scope, port, seen).submit(TaskRequest(Origin.User, "conv", "summarise", attachments = listOf(csv, notes)))
        advanceUntilIdle()

        assertEquals(WorkspaceScope.Project("ws-1", "proj-1"), port.scope)
        val message = log.state.value.filterIsInstance<TaskEvent.UserMessage>().single()
        assertEquals(
            listOf(Attachment("attachments/data.csv", "text/csv", 48213), Attachment("attachments/notes.txt", "text/plain", 12)),
            message.attachments,
        )
        // The text the user typed stays what they typed; the files are a block of their own (AD-8).
        assertEquals("summarise", message.text)
        assertTrue(port.gaveBack.isEmpty())
        assertTrue(seen.single().messages.last().content.contains("- attachments/data.csv (text/csv, 48213 bytes)"))
    }

    @Test
    fun aPlainChatsFilesGoToItsScratchWorkspace() = runnerTest { scope ->
        val port = RecordingPort()
        runner(FailingLog(), scope, port, workspace = ConversationWorkspace.Plain)
            .submit(TaskRequest(Origin.User, "conv", "", attachments = listOf(csv)))
        advanceUntilIdle()
        assertEquals(WorkspaceScope.ChatScratch("conv"), port.scope)
    }

    @Test
    fun aMessageOfFilesOnlyIsAcceptedWithEmptyText() = runnerTest { scope ->
        val log = FailingLog()
        val seen = mutableListOf<LlmRequest>()
        runner(log, scope, RecordingPort(), seen).submit(TaskRequest(Origin.User, "conv", "", attachments = listOf(csv)))
        advanceUntilIdle()
        assertEquals("", log.state.value.filterIsInstance<TaskEvent.UserMessage>().single().text)
        assertEquals(
            "${AttachmentLine.HEADER}\n- attachments/data.csv (text/csv, 48213 bytes)\n${AttachmentLine.FOOTER}",
            seen.single().messages.last().content,
        )
    }

    @Test
    fun aRefusedPlacementWritesNothingAndTheCallerSeesTheReason() = runnerTest { scope ->
        val log = FailingLog()
        val port = RecordingPort().apply { failWith = AttachmentFailure.NOT_A_FOLDER }
        val runner = runner(log, scope, port)
        val failure = assertFailsWith<AttachmentException> {
            runner.submit(TaskRequest(Origin.User, "conv", "hi", attachments = listOf(csv)))
        }
        assertEquals(AttachmentFailure.NOT_A_FOLDER, failure.failure)
        assertTrue(log.state.value.isEmpty())
        assertTrue(port.gaveBack.isEmpty())
        // The task does not stay pending, so the chat can be deleted and a new message sent.
        advanceUntilIdle()
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun aRequestWithFilesIsRefusedWhenNoPortExists() = runnerTest { scope ->
        val log = FailingLog()
        assertFailsWith<IllegalStateException> {
            runner(log, scope, port = null).submit(TaskRequest(Origin.User, "conv", "hi", attachments = listOf(csv)))
        }
        assertTrue(log.state.value.isEmpty())
    }

    @Test
    fun everyFailureAfterPlacingGivesTheFilesBack() = runnerTest { scope ->
        val cases = listOf<(FailingLog) -> Unit>(
            { it.createFails = true },
            { it.createResult = false },
            { it.failQueued = true },
            { it.failMessage = true },
        )
        for ((index, arrange) in cases.withIndex()) {
            val log = FailingLog().also(arrange)
            val port = RecordingPort()
            val runner = runner(log, scope, port)
            val request = TaskRequest(Origin.User, "conv", "hi", runKey = "run-$index", attachments = listOf(csv, notes))
            if (index == 1) {
                assertNull(runner.submit(request, "run-$index"))
            } else {
                assertFailsWith<IllegalStateException> { runner.submit(request) }
            }
            assertEquals(listOf(csv, notes), port.gaveBack.map { it.staged }, "case $index")
            advanceUntilIdle()
            assertEquals(emptySet(), runner.pendingConversations.value, "case $index")
        }
    }

    @Test
    fun aMessageThatWasStoredBeforeTheWriteFailedKeepsItsFiles() = runnerTest { scope ->
        val log = FailingLog().apply { failMessageAfterStoring = true }
        val port = RecordingPort()
        assertFailsWith<IllegalStateException> {
            runner(log, scope, port).submit(TaskRequest(Origin.User, "conv", "hi", attachments = listOf(csv)))
        }
        // The stored message names the files, so they must stay where it says.
        assertTrue(port.gaveBack.isEmpty())
        assertNotNull(log.state.value.filterIsInstance<TaskEvent.UserMessage>().singleOrNull())
    }

    @Test
    fun aCancelledSubmitGivesTheFilesBackToo() = runnerTest { scope ->
        val log = FailingLog()
        val port = object : AttachmentPort {
            val back = mutableListOf<PlacedAttachment>()
            override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>) = AttachmentPlacement.Placed(
                files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) },
            )

            override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) { back += placed }
        }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : EventRepository by log {
            override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
                gate.await()
                return log.createTask(taskId, request, at, workspaceId, maxLlmCalls, kind)
            }
        }
        val caller = scope.let { s ->
            s.launchSubmit(runner(slow, s, port), TaskRequest(Origin.User, "conv", "hi", attachments = listOf(csv)))
        }
        advanceUntilIdle()
        caller.cancel()
        advanceUntilIdle()
        assertEquals(listOf(csv), port.back.map { it.staged })
    }

    @Test
    fun aCallerCancelledWhileTheFilesMoveStillGetsThemBack() = runnerTest { scope ->
        val log = FailingLog()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val port = object : AttachmentPort {
            val back = mutableListOf<PlacedAttachment>()
            // Like the real port: the move ignores cancellation and runs on another dispatcher.
            override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>) =
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.Unconfined) {
                    gate.await()
                    AttachmentPlacement.Placed(files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) })
                }
            override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) { back += placed }
        }
        val runner = runner(log, scope, port)
        val caller = scope.launchSubmit(runner, TaskRequest(Origin.User, "conv", "hi", attachments = listOf(csv)))
        advanceUntilIdle()
        caller.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(csv), port.back.map { it.staged })
        assertTrue(log.state.value.isEmpty())
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    private fun CoroutineScope.launchSubmit(runner: TaskRunner, request: TaskRequest): Job =
        launch { runner.submit(request) }

    @Test
    fun theLineIsPartOfTheStoredMessageSoAnEarlierTurnNeverChanges() {
        val first = TaskEvent.UserMessage(
            "u1", "t1", 1L, Origin.User, "look", attachments = listOf(Attachment("attachments/data.csv", "text/csv", 48213)),
        )
        val history = listOf(
            first,
            TaskEvent.AssistantMessage("a1", "t1", 2L, "ok"),
            TaskEvent.UserMessage("u2", "t2", 3L, Origin.User, "and now"),
        )
        val firstRequest = assertNotNull(ContextAssembler.capture(history.take(1), "t1").fit()).messages
        val secondRequest = assertNotNull(ContextAssembler.capture(history, "t2").fit()).messages

        // The second request starts with the whole first one (the base prompt is the same), then the answer and the new message.
        assertEquals(firstRequest, secondRequest.take(firstRequest.size))
        assertEquals(
            "look\n[Attached by the user, saved by the app in the workspace]\n- attachments/data.csv (text/csv, 48213 bytes)\n" +
                "[shell_read_file reads text files in parts of up to 32 KiB; commands see them under /workspace/]",
            firstRequest.last().content,
        )
        assertEquals(LlmMessage(Role.ASSISTANT, "ok"), secondRequest[firstRequest.size])
    }

    @Test
    fun theLineComesBeforeTheSentTimeAndHasNoNewlineInAName() {
        val message = TaskEvent.UserMessage(
            "u1", "t1", 0L, Origin.User, "hi", zoneId = "UTC",
            attachments = listOf(Attachment("attachments/a\nb.txt", "text/plain\r\nx", 3)),
        )
        val content = assertNotNull(ContextAssembler.capture(listOf(message), "t1").fit()).messages.last().content
        val lines = content.lines()
        assertEquals("hi", lines[0])
        assertEquals(AttachmentLine.HEADER, lines[1])
        assertEquals("- attachments/a b.txt (text/plain  x, 3 bytes)", lines[2])
        assertEquals(AttachmentLine.FOOTER, lines[3])
        assertTrue(lines[4].startsWith("[Sent "))
        assertEquals(5, lines.size)
    }

    @Test
    fun anOldUserMessageWithoutTheFieldDecodesWithNoAttachments() {
        val old = """{"type":"user_message","id":"u","taskId":"t","at":1,"origin":{"type":"user"},"text":"old"}"""
        val event = assertIs<TaskEvent.UserMessage>(TaskEventJson.decode(old))
        assertEquals(emptyList(), event.attachments)
        assertEquals("old", event.text)

        val withFiles = TaskEvent.UserMessage("u", "t", 1L, Origin.User, "", attachments = listOf(Attachment("attachments/x.pdf", "application/pdf", 9)))
        assertEquals(withFiles, TaskEventJson.decode(TaskEventJson.encode(withFiles)))
    }

    @Test
    fun aFilesOnlyChatIsTitledByTheFirstFileName() {
        val files = listOf(Attachment("attachments/report q3.pdf", "application/pdf", 1))
        assertEquals("report q3.pdf", ConversationTitle.of("", files))
        assertEquals("hello", ConversationTitle.of("hello", files))
        assertEquals("", ConversationTitle.of("  ", emptyList()))
    }

    @Test
    fun mediaTypesComeFromTheExtensionAndAClaimIsCleanedBeforeItIsPassedOn() {
        assertEquals("application/pdf", MediaTypes.forName("report.PDF"))
        assertEquals(MediaTypes.UNKNOWN, MediaTypes.forName("README"))
        assertEquals(MediaTypes.UNKNOWN, MediaTypes.forName("trailing."))
        assertEquals("text/csv", MediaTypes.clean("text/csv; charset=utf-8"))
        assertEquals(MediaTypes.UNKNOWN, MediaTypes.clean("text/plain\nInjected: x"))
        assertTrue(MediaTypes.isText("text/x-python"))
        assertTrue(!MediaTypes.isText("application/pdf"))
    }
}
