package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.Attachment
import dev.lusalhi.lumynoid.core.AttachmentBlobPort
import dev.lusalhi.lumynoid.core.AttachmentImage
import dev.lusalhi.lumynoid.core.AttachmentPlacement
import dev.lusalhi.lumynoid.core.AttachmentPort
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.ImageMode
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PlacedAttachment
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.StagedImage
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.core.WorkspaceScope
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The router's answers to a refused image, row by row of the matrix of story 12.8 (AD-12, AD-33). */
class ImageRouterTest {
    private val unknown = """{"error":{"message":"Invalid request"}}"""
    private val openRouter404 = """{"error":{"message":"No endpoints found that support image input","code":404}}"""
    private val openAi400 = """{"error":{"message":"Invalid content type. image_url is only supported by certain models.","type":"invalid_request_error"}}"""
    private fun atMost(count: Int) = """{"error":{"message":"At most $count image(s) may be provided in one request."}}"""

    /** A chat whose running message carries [count] pictures of 300 bytes. */
    private fun chat(count: Int = 1, text: String = "what is this?", taskImages: Map<ModelRef, ImageMode> = emptyMap()): ContextRequest {
        val files = (0 until count).map {
            Attachment("attachments/p$it.jpg", "image/jpeg", 5_000, AttachmentImage("b$it", "sha-b$it", 300, 56, 56))
        }
        val events = listOf(TaskEvent.UserMessage("u", "now", 1L, Origin.User, text, attachments = files))
        return ContextAssembler.capture(events, "now", images = files.associate { it.image!!.blobId to ByteArray(300) { i -> i.toByte() } })
            .copy(taskImages = taskImages)
    }

    private fun String.imageCount() = Regex("data:image/jpeg;base64,").findAll(this).count()

    private class Fixture(val engine: MockEngine) {
        val store = MemoryStore()
        private val adapters = adaptersFor(engine)
        val router = LlmRouter(adapters, store, store)
        val admin = ProviderAdmin(adapters, store, store, router, CountingIds())

        suspend fun configure(vararg backups: Pair<String, ProviderKind>, primaryKind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE) {
            admin.save(draft(url = "https://primary.test/v1", name = "Primary", model = "primary-model", kind = primaryKind))
            backups.forEachIndexed { index, (url, kind) ->
                admin.save(draft(url = url, name = "Backup$index", key = "backup-key", model = "backup-model", kind = kind))
            }
            if (backups.isNotEmpty()) admin.setBackups(backups.indices.map { BackupModel("p${it + 2}", "backup-model") })
        }

        /** The images carried by each request that was sent, in order. */
        suspend fun sent(): List<Int> = engine.requestHistory.map { it.body.toByteArray().decodeToString().let { body -> Regex("data:image/jpeg;base64,").findAll(body).count() } }
        suspend fun hosts() = engine.requestHistory.map { it.url.host }
    }

    /** Answers with the next of [answers] by how many images the request carried; the last repeats. */
    private fun scripted(vararg answers: Pair<HttpStatusCode, String>): MockEngine {
        var next = 0
        return MockEngine { respond(answers[minOf(next++, answers.lastIndex)].let { (status, body) -> body }, answers[minOf(next - 1, answers.lastIndex)].first) }
    }

    private val ok = HttpStatusCode.OK to okStream
    private val bad = HttpStatusCode.BadRequest
    private fun List<LlmChunk>.routed() = filterIsInstance<LlmChunk.Routed>()
    private fun List<LlmChunk>.limited() = filterIsInstance<LlmChunk.ImagesLimited>()

    @Test
    fun aVisionModelGetsTheImageAndNothingIsRetried() = runTest {
        val f = Fixture(scripted(ok)).also { it.configure() }
        val chunks = f.router.stream(chat()).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf(1), f.sent())
        assertEquals(listOf(false), chunks.routed().map { it.imagesLeftOut })
        assertTrue(chunks.limited().isEmpty())
    }

    @Test
    fun aCatalogThatSaysNoImagesSendsPathTextOnlyWithoutARefusedCall() = runTest {
        val f = Fixture(scripted(ok)).also { it.configure() }
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsImages = false))

        val chunks = f.router.stream(chat()).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf(0), f.sent())
        assertEquals(listOf(true), chunks.routed().map { it.imagesLeftOut })
        val body = f.engine.requestHistory.single().body.toByteArray().decodeToString()
        assertTrue("attachments/p0.jpg" in body)
        assertTrue("Images not shown to you" in body)
    }

    @Test
    fun aKnownRefusalAsksOnceMoreWithoutImagesAndSavesThatTheModelTakesNone() = runTest {
        for ((status, body) in listOf(HttpStatusCode.NotFound to openRouter404, bad to openAi400)) {
            val f = Fixture(scripted(status to body, ok)).also { it.configure() }

            val chunks = f.router.stream(chat()).toList()

            assertEquals(LlmChunk.Done(), chunks.last(), body)
            assertEquals(listOf(1, 0), f.sent())
            // Each try is a call of its own, announced before it goes out, and only the last one says images were left out.
            assertEquals(listOf(false, true), chunks.routed().map { it.imagesLeftOut })
            assertEquals(listOf(LlmChunk.ImagesLimited("p1", "primary-model", ImageMode.NONE)), chunks.limited())
            assertEquals(false, f.store.model("p1", "primary-model")?.supportsImages)
        }
    }

    @Test
    fun aSavedNoIsUsedByTheNextReplyWithoutARefusedCall() = runTest {
        val f = Fixture(scripted(HttpStatusCode.NotFound to openRouter404, ok, ok)).also { it.configure() }
        f.router.stream(chat()).toList()
        f.router.stream(chat()).toList()
        assertEquals(listOf(1, 0, 0), f.sent())
    }

    @Test
    fun anUnknownRefusalAsksOnceMoreWithoutImagesAndSavesNothing() = runTest {
        for (refusal in listOf(bad to unknown, bad to "x".repeat(20_000), HttpStatusCode.UnprocessableEntity to "")) {
            val f = Fixture(scripted(refusal, ok)).also { it.configure() }

            val chunks = f.router.stream(chat(count = 2)).toList()

            assertEquals(LlmChunk.Done(), chunks.last())
            assertEquals(listOf(2, 0), f.sent())
            assertEquals(listOf(false, true), chunks.routed().map { it.imagesLeftOut })
            assertEquals(listOf(ImageMode.NONE), chunks.limited().map { it.mode })
            assertNull(f.store.model("p1", "primary-model")?.supportsImages)
        }
    }

    @Test
    fun anErrorFrameForARequestWithImagesIsAnUnknownRefusalToo() = runTest {
        val frame = HttpStatusCode.OK to sse("""data: {"error":{"message":"Provider returned error"}}""")
        val f = Fixture(scripted(frame, ok)).also { it.configure() }

        val chunks = f.router.stream(chat()).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf(1, 0), f.sent())
        assertNull(f.store.model("p1", "primary-model")?.supportsImages)
    }

    @Test
    fun aCountOrSizeRefusalTriesTheNewestImageThenNoneAndNeverChangesWhatTheModelSupports() = runTest {
        val f = Fixture(scripted(bad to atMost(1), bad to atMost(0), ok)).also { it.configure() }

        val chunks = f.router.stream(chat(count = 3)).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf(3, 1, 0), f.sent())
        assertEquals(listOf(ImageMode.NEWEST, ImageMode.NONE), chunks.limited().map { it.mode })
        assertEquals(listOf(false, true, true), chunks.routed().map { it.imagesLeftOut })
        assertNull(f.store.model("p1", "primary-model")?.supportsImages)
        // It is the newest picture that stays.
        assertTrue("p2.jpg" in f.engine.requestHistory[1].body.toByteArray().decodeToString())
    }

    @Test
    fun aSizeRefusalWithNoNumberAlsoTriesTheNewestOnly() = runTest {
        val f = Fixture(scripted(HttpStatusCode.PayloadTooLarge to "Request Entity Too Large", ok)).also { it.configure() }
        val chunks = f.router.stream(chat(count = 4)).toList()
        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf(4, 1), f.sent())
    }

    @Test
    fun aCountRefusalOfAtMostZeroGoesStraightToNone() = runTest {
        val f = Fixture(scripted(bad to atMost(0), ok)).also { it.configure() }
        val chunks = f.router.stream(chat(count = 3)).toList()
        assertEquals(listOf(3, 0), f.sent())
        assertEquals(listOf(ImageMode.NONE), chunks.limited().map { it.mode })
    }

    @Test
    fun aCountRefusalOfASingleImageGoesStraightToNone() = runTest {
        val f = Fixture(scripted(bad to atMost(1), ok)).also { it.configure() }
        f.router.stream(chat(count = 1)).toList()
        assertEquals(listOf(1, 0), f.sent())
    }

    @Test
    fun anOutageIsNotRetriedAndKeepsTodaysFailure() = runTest {
        val f = Fixture(scripted(HttpStatusCode.ServiceUnavailable to "Service Unavailable")).also { it.configure() }
        val chunks = f.router.stream(chat()).toList()

        assertEquals(1, f.engine.requestHistory.size)
        assertEquals(LlmChunk.Failed(LlmError.Server), chunks.last())
        assertTrue(chunks.limited().isEmpty())
    }

    @Test
    fun aProviderThatRefusesWithoutImagesTooEndsWithItsOwnFailure() = runTest {
        val f = Fixture(scripted(bad to unknown)).also { it.configure() }
        val chunks = f.router.stream(chat()).toList()

        assertEquals(listOf(1, 0), f.sent())
        assertEquals(LlmChunk.Failed(LlmError.Server), chunks.last())
        assertNull(f.store.model("p1", "primary-model")?.supportsImages)
    }

    @Test
    fun whatTheTaskAlreadyLearnedKeepsTheNextRequestOfTheModelFreeOfImages() = runTest {
        val f = Fixture(scripted(ok)).also { it.configure() }
        val chunks = f.router.stream(chat(count = 2, taskImages = mapOf(ModelRef("p1", "primary-model") to ImageMode.NONE))).toList()

        assertEquals(listOf(0), f.sent())
        assertEquals(listOf(true), chunks.routed().map { it.imagesLeftOut })

        val newest = Fixture(scripted(ok)).also { it.configure() }
        newest.router.stream(chat(count = 2, taskImages = mapOf(ModelRef("p1", "primary-model") to ImageMode.NEWEST))).toList()
        assertEquals(listOf(1), newest.sent())
        // What was learned about another model does not touch this one.
        val other = Fixture(scripted(ok)).also { it.configure() }
        other.router.stream(chat(count = 2, taskImages = mapOf(ModelRef("p9", "x") to ImageMode.NONE))).toList()
        assertEquals(listOf(2), other.sent())
    }

    @Test
    fun aBackupIsJudgedOnItsOwnAndAModelWithoutImagesNeverTakesThemFromTheNext() = runTest {
        // The primary takes no images and is rate limited; the backup sees them, and no notice is due for its reply.
        val engine = MockEngine { sent ->
            if (sent.url.host == "primary.test") respond("slow down", HttpStatusCode.TooManyRequests) else respond(okStream)
        }
        val f = Fixture(engine).also { it.configure("https://backup.test/v1" to ProviderKind.OPENAI_COMPATIBLE) }
        f.store.updateModelMetadata(ModelProfile("p1", "primary-model", supportsImages = false))

        val chunks = f.router.stream(chat()).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        assertEquals(listOf("primary.test", "backup.test"), f.hosts())
        assertEquals(listOf(0, 1), f.sent())
        assertEquals(listOf(true, false), chunks.routed().map { it.imagesLeftOut })
    }

    @Test
    fun aRefusalOfOneModelIsNotCarriedToTheBackup() = runTest {
        val engine = MockEngine { sent ->
            when {
                sent.url.host == "primary.test" && sent.body.toByteArray().decodeToString().contains("data:image") ->
                    respond(unknown, bad)
                sent.url.host == "primary.test" -> respond("slow down", HttpStatusCode.TooManyRequests)
                else -> respond(okStream)
            }
        }
        val f = Fixture(engine).also { it.configure("https://backup.test/v1" to ProviderKind.OPENAI_COMPATIBLE) }

        val chunks = f.router.stream(chat()).toList()

        assertEquals(listOf("primary.test", "primary.test", "backup.test"), f.hosts())
        assertEquals(listOf(1, 0, 1), f.sent())
        assertEquals(listOf(false, true, false), chunks.routed().map { it.imagesLeftOut })
        assertEquals(listOf(ModelRef("p1", "primary-model")), chunks.limited().map { ModelRef(it.providerId, it.modelId) })
        assertNull(f.store.model("p2", "backup-model")?.supportsImages)
    }

    @Test
    fun theCallLimitOfTheReplyCountsEveryTry() = runTest {
        val f = Fixture(scripted(bad to unknown, ok)).also { it.configure() }
        val chunks = f.router.stream(chat().copy(maxAttempts = 1)).toList()

        assertEquals(1, f.engine.requestHistory.size)
        assertEquals(LlmChunk.Failed(LlmError.BudgetExhausted), chunks.last())
    }

    @Test
    fun aRefusalForLengthKeepsItsOwnHandlingEvenWhenImagesAreInTheRequest() = runTest {
        val overflow = """{"error":{"message":"This model's maximum context length is 8192 tokens. However, you requested 99999 tokens"}}"""
        val f = Fixture(scripted(bad to overflow, ok)).also { it.configure() }
        val chunks = f.router.stream(chat()).toList()

        assertTrue(chunks.limited().isEmpty())
        assertTrue(chunks.any { it is LlmChunk.LimitLearned })
        assertNull(f.store.model("p1", "primary-model")?.supportsImages)
    }

    @Test
    fun aRateLimitThatTalksOfImagesEndsExactlyAsTheSameRateLimitDoesWithoutImages() = runTest {
        val limited = HttpStatusCode.TooManyRequests to "Too many requests with image input"
        val withImages = Fixture(scripted(limited)).also { it.configure() }
        val chunks = withImages.router.stream(chat()).toList()
        val without = Fixture(scripted(limited)).also { it.configure() }
        val plain = without.router.stream(chat(count = 0)).toList()

        assertEquals(1, withImages.engine.requestHistory.size)
        assertEquals(plain.last(), chunks.last())
        assertTrue(chunks.limited().isEmpty())
        assertNull(withImages.store.model("p1", "primary-model")?.supportsImages)
    }

    @Test
    fun anthropicAsksAgainWithoutImagesAfterAnUnknownRefusalToo() = runTest {
        val refusal = """{"type":"error","error":{"type":"invalid_request_error","message":"Could not process image"}}"""
        var calls = 0
        val engine = MockEngine { if (calls++ == 0) respond(refusal, bad) else respond(anthropicStream) }
        val f = Fixture(engine)
        f.admin.save(draft(url = "https://api.anthropic.test/v1", name = "Claude", model = "claude-x", kind = ProviderKind.ANTHROPIC))

        val chunks = f.router.stream(chat()).toList()

        assertEquals(LlmChunk.Done(), chunks.last())
        val bodies = f.engine.requestHistory.map { it.body.toByteArray().decodeToString() }
        assertTrue("\"type\":\"image\"" in bodies[0])
        assertFalse("\"type\":\"image\"" in bodies[1])
        assertTrue("Images not shown to you" in bodies[1])
        assertEquals(listOf(false, true), chunks.routed().map { it.imagesLeftOut })
    }

    // --- Two tasks of one chat against a provider that refuses every image ---

    private class ChatLog : EventRepository {
        val events = MutableStateFlow<List<TaskEvent>>(emptyList())
        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = true
        override suspend fun append(conversationId: String, event: TaskEvent) { events.value += event }
        override fun observe(conversationId: String) = events
        override suspend fun history(conversationId: String) = events.value
        override suspend fun unfinishedTasks() = emptyList<UnfinishedTask>()
    }

    @Test
    fun twoTasksOfOneChatAgainstAProviderThatRefusesEveryImageAreBothAnswered() = runTest {
        // Every request that carries an image is refused with a 400 nobody can read; every other one is answered.
        val engine = MockEngine { sent ->
            if ("data:image" in sent.body.toByteArray().decodeToString()) respond("Bad Request", bad) else respond(okStream)
        }
        val f = Fixture(engine).also { it.configure() }
        val log = ChatLog()
        val blobs = object : AttachmentBlobPort {
            override suspend fun put(conversationId: String, image: StagedImage) = AttachmentImage("blob-1", "sha-1", 10, image.width, image.height)
            override suspend fun read(conversationId: String, image: AttachmentImage) = ByteArray(10) { 1 }
            override suspend fun discard(conversationId: String, image: AttachmentImage) = Unit
        }
        val files = object : AttachmentPort {
            override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>) = AttachmentPlacement.Placed(
                files.map { PlacedAttachment(Attachment("attachments/${it.name}", it.mediaType, it.size), it) },
            )
            override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) = Unit
        }
        val runner = TaskRunner(
            f.router, log, CoroutineScope(coroutineContext + kotlinx.coroutines.Job()), ids = CountingIds(),
            resolveWorkspace = { ConversationWorkspace.Plain }, attachmentPort = files, attachmentBlobs = blobs,
        )
        val photo = StagedAttachment("photo.jpg", "image/jpeg", 9_000, "/cache/1", StagedImage("/cache/2", 10, 56, 56))

        fun done(taskId: String) = log.events.value.any { it.taskId == taskId && it is TaskEvent.TaskFinished }
        val first = runner.submit(TaskRequest(Origin.User, "chat", "what is this", attachments = listOf(photo)))
        log.events.first { done(first) }
        val second = runner.submit(TaskRequest(Origin.User, "chat", "and what colour"))
        log.events.first { done(second) }

        val answers = log.events.value.filterIsInstance<TaskEvent.AssistantMessage>()
        assertEquals(listOf(first, second), answers.map { it.taskId })
        // The first message had a picture the model never saw; the second has none, so its answer needs no notice.
        assertEquals(listOf(true, false), answers.map { it.imagesLeftOut })
        // Task 1: refused, then answered. Task 2: the old picture is in the history, refused again, then answered.
        assertEquals(listOf(1, 0, 1, 0), f.sent())
        assertNull(f.store.model("p1", "primary-model")?.supportsImages)
        assertEquals(0, log.events.value.count { it is TaskEvent.TaskFailed })
    }
}
