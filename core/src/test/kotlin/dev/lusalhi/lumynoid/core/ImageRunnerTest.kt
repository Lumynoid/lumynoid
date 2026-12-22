package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class PictureLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    var createResult = true
    var failMessage = false
    var failMessageAfterStoring = false

    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = createResult

    override suspend fun append(conversationId: String, event: TaskEvent) {
        if (failMessage && event is TaskEvent.UserMessage) error("message failed")
        state.value += event
        if (failMessageAfterStoring && event is TaskEvent.UserMessage) error("cut off after the commit")
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> = state.map { it }
    override suspend fun history(conversationId: String): List<TaskEvent> = state.value
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
}

/** Records the order of what happened to files and copies, and keeps the copies' bytes like a store would. */
private class Journal {
    val steps = mutableListOf<String>()
}

private class PicturePort(private val journal: Journal, var failWith: AttachmentFailure? = null) : AttachmentPort {
    override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): AttachmentPlacement {
        journal.steps += "place"
        failWith?.let { return AttachmentPlacement.Refused(it) }
        return AttachmentPlacement.Placed(files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) })
    }

    override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) {
        journal.steps += "giveBack"
    }
}

private class PictureBlobs(private val journal: Journal) : AttachmentBlobPort {
    val stored = linkedMapOf<String, ByteArray>()
    var failPut = false
    /** The number of the `put` that fails (1 is the first), or 0. */
    var failOnPut = 0
    private var puts = 0
    var lost = mutableSetOf<String>()
    private var next = 0

    override suspend fun put(conversationId: String, image: StagedImage): AttachmentImage {
        journal.steps += "put"
        puts++
        if (failPut || puts == failOnPut) throw java.io.IOException("disk full")
        val id = "blob-${next++}"
        stored[id] = ByteArray(image.size.toInt()) { 7 }
        return AttachmentImage(id, "sha-$id", image.size, image.width, image.height)
    }

    override suspend fun read(conversationId: String, image: AttachmentImage): ByteArray? =
        if (image.blobId in lost) null else stored[image.blobId]

    override suspend fun discard(conversationId: String, image: AttachmentImage) {
        journal.steps += "discard"
        stored.remove(image.blobId)
    }
}

private class Ids : IdGenerator {
    private var n = 0
    override fun next() = "id-${n++}"
}

private class LookupTool : Tool {
    override val name = "web_peek"
    override val description = "Look something up"
    override val inputSchema = JsonObject(emptyMap())
    override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
    override fun describe(args: JsonObject) = UiText("card.peek")
    override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome("peeked", succeeded = true)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ImageRunnerTest {
    private val photo = StagedAttachment(
        "photo.jpg", "image/jpeg", 2_000_000, "/cache/attachments/run/1", StagedImage("/cache/attachments/run/2", 300, 1_176, 1_568),
    )
    private val csv = StagedAttachment("data.csv", "text/csv", 12, "/cache/attachments/run/3")
    private val project = ConversationWorkspace.Project("ws-1", "proj-1")
    private val model = ModelRef("p", "m")

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private class Fixture {
        val log = PictureLog()
        val journal = Journal()
        val port = PicturePort(journal)
        val blobs = PictureBlobs(journal)
        val sent = mutableListOf<LlmRequest>()
        val contexts = mutableListOf<ContextRequest>()

        /** What the model says for each of its replies, by the number of requests before it. */
        var replies: (Int) -> List<LlmChunk> = { listOf(LlmChunk.TextDelta("done"), LlmChunk.Done()) }
    }

    private fun runner(f: Fixture, scope: CoroutineScope, blobs: AttachmentBlobPort? = f.blobs) = TaskRunner(
        object : LlmPort {
            override fun stream(request: LlmRequest): Flow<LlmChunk> {
                f.sent += request
                return flowOf(*f.replies(f.sent.size - 1).toTypedArray())
            }

            override fun stream(request: ContextRequest): Flow<LlmChunk> {
                f.contexts += request
                return request.fit()?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
            }
        },
        f.log, scope, Clock { 5L }, Ids(),
        tools = ToolRegistry(listOf(ToolProvider { listOf(LookupTool()) })),
        resolveWorkspace = { project }, zoneId = { null },
        attachmentPort = f.port, attachmentBlobs = blobs,
    )

    private fun TaskRunner.send(text: String, vararg files: StagedAttachment, key: String? = null) =
        TaskRequest(Origin.User, "conv", text, key, files.toList())

    private fun Fixture.user() = log.state.value.filterIsInstance<TaskEvent.UserMessage>()
    private fun Fixture.answers() = log.state.value.filterIsInstance<TaskEvent.AssistantMessage>()
    private fun LlmRequest.picture() = messages.filter { it.role == Role.USER }.flatMap { it.images }

    @Test
    fun theCopyIsStoredBeforeTheFileMovesAndTheMessageRecordsIt() = runnerTest { scope ->
        val f = Fixture()
        val runner = runner(f, scope)
        runner.submit(runner.send("what is this", photo, csv))
        advanceUntilIdle()

        assertEquals(listOf("put", "place"), f.journal.steps)
        val attachments = f.user().single().attachments
        assertEquals("attachments/photo.jpg", attachments[0].path)
        assertEquals(AttachmentImage("blob-0", "sha-blob-0", 300, 1_176, 1_568), attachments[0].image)
        assertNull(attachments[1].image)
        // The model gets the copy, and the path of the original in the workspace.
        val sent = f.sent.single()
        assertEquals(1, sent.picture().size)
        assertEquals(300, sent.picture().single().data.size)
        assertTrue("- attachments/photo.jpg (image/jpeg, 2000000 bytes)" in sent.messages.last().content)
        assertFalse(f.answers().single().imagesLeftOut)
    }

    @Test
    fun aCopyThatCannotBeStoredFailsTheSubmitAndLeavesTheFilesStagedAndNothingPlaced() = runnerTest { scope ->
        val f = Fixture().apply { blobs.failPut = true }
        val runner = runner(f, scope)

        assertFailsWith<java.io.IOException> { runner.submit(runner.send("what is this", photo)) }
        advanceUntilIdle()

        // Nothing moved, nothing was written, and the chat is free for the next try.
        assertEquals(listOf("put"), f.journal.steps)
        assertTrue(f.log.state.value.isEmpty())
        assertTrue(f.sent.isEmpty())
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun aLaterCopyThatFailsDiscardsTheOnesAlreadyStored() = runnerTest { scope ->
        val f = Fixture()
        val second = photo.copy(name = "second.jpg", location = "/cache/attachments/run/5", image = StagedImage("/cache/attachments/run/6", 200, 56, 56))
        f.blobs.failOnPut = 2
        val runner = runner(f, scope)

        assertFailsWith<java.io.IOException> { runner.submit(runner.send("two", photo, second)) }

        assertEquals(listOf("put", "put", "discard"), f.journal.steps)
        assertTrue(f.blobs.stored.isEmpty())
        assertTrue(f.log.state.value.isEmpty())
    }

    @Test
    fun withoutAStoreAPictureIsAnOrdinaryFile() = runnerTest { scope ->
        val f = Fixture()
        val runner = runner(f, scope, blobs = null)
        runner.submit(runner.send("what is this", photo))
        advanceUntilIdle()
        assertNull(f.user().single().attachments.single().image)
        assertEquals(listOf("place"), f.journal.steps)
    }

    @Test
    fun everyFailureAfterStoringTheCopyDiscardsItAndGivesTheFileBack() = runnerTest { scope ->
        val cases = listOf<(Fixture) -> Unit>(
            { it.port.failWith = AttachmentFailure.FAILED },
            { it.log.createResult = false },
            { it.log.failMessage = true },
        )
        for ((index, arrange) in cases.withIndex()) {
            val f = Fixture().also(arrange)
            val runner = runner(f, scope)
            val request = TaskRequest(Origin.User, "conv", "hi", "run-$index", listOf(photo))
            if (index == 1) assertNull(runner.submit(request, "run-$index")) else assertFailsWith<Exception> { runner.submit(request) }

            assertTrue("discard" in f.journal.steps, "case $index: ${f.journal.steps}")
            assertTrue(f.blobs.stored.isEmpty(), "case $index")
            assertEquals(index != 0, "giveBack" in f.journal.steps, "case $index: ${f.journal.steps}")
            advanceUntilIdle()
            assertEquals(emptySet(), runner.pendingConversations.value, "case $index")
        }
    }

    @Test
    fun aMessageThatWasStoredBeforeTheWriteFailedKeepsItsCopy() = runnerTest { scope ->
        val f = Fixture().apply { log.failMessageAfterStoring = true }
        val runner = runner(f, scope)
        assertFailsWith<IllegalStateException> { runner.submit(runner.send("hi", photo)) }

        assertFalse("discard" in f.journal.steps)
        assertEquals(1, f.blobs.stored.size)
        assertNotNull(f.user().singleOrNull()?.attachments?.single()?.image)
    }

    @Test
    fun aLaterMessageOfTheChatStillCarriesTheEarlierPicture() = runnerTest { scope ->
        val f = Fixture()
        val runner = runner(f, scope)
        runner.submit(runner.send("what is this", photo))
        advanceUntilIdle()
        runner.submit(runner.send("and what colour is it"))
        advanceUntilIdle()

        assertEquals(2, f.sent.size)
        assertEquals(1, f.sent.last().picture().size)
        assertEquals("and what colour is it", f.sent.last().messages.last().content)
        assertFalse(f.answers().last().imagesLeftOut)
    }

    @Test
    fun aMissingCopyBecomesPathTextAndTheReplyRecordsThatTheModelCouldNotSeeIt() = runnerTest { scope ->
        val f = Fixture()
        val runner = runner(f, scope)
        runner.submit(runner.send("what is this", photo))
        advanceUntilIdle()
        f.blobs.lost += "blob-0"
        runner.submit(runner.send("again?"))
        advanceUntilIdle()

        val second = f.sent.last()
        assertTrue(second.picture().isEmpty())
        assertTrue("[Images not shown to you: attachments/photo.jpg" in second.messages.first { "what is this" in it.content }.content)
        // The picture belongs to an earlier message, so the answer to this one needs no notice.
        assertFalse(f.answers().last().imagesLeftOut)
    }

    @Test
    fun theNoticeIsStoredWithTheReplyOfTheLastRequestAndASwitchToAModelThatSeesClearsIt() = runnerTest { scope ->
        val f = Fixture().apply {
            replies = {
                listOf(
                    LlmChunk.Routed("p", "no-vision", imagesLeftOut = true),
                    LlmChunk.Routed("q", "vision", imagesLeftOut = false),
                    LlmChunk.TextDelta("a cat"), LlmChunk.Done(),
                )
            }
        }
        val runner = runner(f, scope)
        runner.submit(runner.send("what is this", photo))
        advanceUntilIdle()
        assertFalse(f.answers().single().imagesLeftOut)

        f.replies = { listOf(LlmChunk.Routed("p", "no-vision", imagesLeftOut = true), LlmChunk.TextDelta("no idea"), LlmChunk.Done()) }
        runner.submit(runner.send("and this", photo))
        advanceUntilIdle()
        assertTrue(f.answers().last().imagesLeftOut)
    }

    @Test
    fun whatARefusalShowedIsKeptForThatModelUntilTheTaskEndsAndNoLonger() = runnerTest { scope ->
        val f = Fixture().apply {
            replies = { index ->
                when (index) {
                    // The first reply of the first task learns that the model gets no images, and asks for a tool.
                    0 -> listOf(
                        LlmChunk.Routed("p", "m"), LlmChunk.ImagesLimited("p", "m", ImageMode.NONE),
                        LlmChunk.ToolCallDelta(0, "web_peek", "{}"), LlmChunk.Done(),
                    )
                    else -> listOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("done"), LlmChunk.Done())
                }
            }
        }
        val runner = runner(f, scope)
        runner.submit(runner.send("what is this", photo))
        advanceUntilIdle()
        runner.submit(runner.send("and again"))
        advanceUntilIdle()

        // Request 1 and 2 are of the first task: the second one already knows. The next task starts afresh.
        assertEquals(emptyMap(), f.contexts[0].taskImages)
        assertEquals(mapOf(model to ImageMode.NONE), f.contexts[1].taskImages)
        assertEquals(emptyMap(), f.contexts[2].taskImages)
    }

    @Test
    fun deletingNothingIsNeededForAMessageWithoutPictures() = runnerTest { scope ->
        val f = Fixture()
        val runner = runner(f, scope)
        runner.submit(runner.send("hi", csv))
        advanceUntilIdle()
        assertEquals(listOf("place"), f.journal.steps)
        assertTrue(f.sent.single().picture().isEmpty())
    }
}
