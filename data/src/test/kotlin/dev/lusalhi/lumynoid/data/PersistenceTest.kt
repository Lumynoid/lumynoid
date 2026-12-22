package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.room3.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.Attachment
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CanvasAnswer
import dev.lusalhi.lumynoid.core.CanvasField
import dev.lusalhi.lumynoid.core.CanvasFieldType
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.CompletedTask
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.FormAnswer
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectPort
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleOutcome
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.StoredCanvas
import dev.lusalhi.lumynoid.core.StoredForm
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.core.UuidV7
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runs the real Room schema on a real SQLite file, closing and reopening it like a process restart. */
class PersistenceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val blobRoot get() = File(folder.root, "event-blobs")

    private fun repository(dao: LumynoidDao): RoomEventRepository =
        RoomEventRepository(dao, EventBlobStore(blobRoot))

    private fun conversationPort(
        dao: LumynoidDao,
        clock: Clock = Clock { 1L },
        withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit = { action -> action(emptySet()) },
        deleteWhenIdle: suspend (String, suspend () -> Unit) -> Boolean = { _, delete -> delete(); true },
        chatWorkspaces: ChatWorkspacePort = RecordingChatWorkspaces(),
    ): RoomConversationPort =
        RoomConversationPort(dao, UuidV7, clock, EventBlobStore(blobRoot), withLifecycle, deleteWhenIdle, chatWorkspaces)

    /** Records each scratch delete with what still existed at that moment; [failing] makes the next deletes throw. */
    private class RecordingChatWorkspaces(var onDelete: suspend (String) -> Unit = {}) : ChatWorkspacePort {
        val deleted = mutableListOf<String>()
        var failing = false
        override suspend fun delete(conversationId: String) {
            onDelete(conversationId)
            if (failing) throw java.io.IOException("scratch tree is busy")
            deleted += conversationId
        }

        override suspend fun sweep(liveConversationIds: suspend () -> Set<String>) = error("the data layer never sweeps")
    }

    private fun projectPort(
        dao: LumynoidDao,
        conversations: RoomConversationPort = conversationPort(dao),
        withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit = { action -> action(emptySet()) },
        deleteWorkspace: suspend (String) -> Unit = {},
        deleteProjectSchedules: (suspend (String) -> Unit)? = null,
    ): RoomProjectPort = RoomProjectPort(dao, UuidV7, conversations, withLifecycle, deleteWorkspace, deleteProjectSchedules)

    private fun open(file: File): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(file.path) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()

    @Test
    fun conversationAndEventsSurviveClosingAndReopeningTheDatabase() = runTest {
        val file = folder.newFile("lumynoid.db")

        val first = open(file)
        val conversation = conversationPort(first.dao(), Clock { 10L }).create("hello")
        val events = repository(first.dao())
        events.createTask("t1", TaskRequest(Origin.User, conversation.id, "hello"), 10L, workspaceId = null)
        events.append(conversation.id, TaskEvent.UserMessage("e1", "t1", 10L, Origin.User, "hello"))
        events.append(conversation.id, TaskEvent.AssistantMessage("e2", "t1", 11L, "world"))
        events.append(conversation.id, TaskEvent.TaskFinished("e3", "t1", 12L))
        first.close()

        val second = open(file)
        val reopened = repository(second.dao()).observe(conversation.id).first()
        assertEquals(listOf("e1", "e2", "e3"), reopened.map { it.id })
        assertEquals("world", (reopened[1] as TaskEvent.AssistantMessage).text)
        assertEquals(conversation.id, conversationPort(second.dao(), Clock { 20L }).latest()?.id)
        second.close()
    }

    @Test
    fun aChatKeepsItsPickedModelAndFollowsTheDefaultWhenCleared() = runTest {
        val file = folder.newFile("picked-model.db")
        val picked = ModelRef("p1", "m1")
        val first = open(file)
        val port = conversationPort(first.dao(), Clock { 10L })
        val chat = port.create("hello", null, picked)
        assertEquals(picked, chat.pickedModel)
        assertEquals(picked, port.latest()?.pickedModel)
        assertEquals(picked, port.pickedModel(chat.id))

        val other = ModelRef("p2", "m2")
        assertTrue(port.setPickedModel(chat.id, other))
        assertEquals(other, port.observeAll().first().single { it.id == chat.id }.pickedModel)
        assertTrue(port.setPickedModel(chat.id, null))
        assertNull(port.pickedModel(chat.id))
        assertFalse(port.setPickedModel("missing", other))
        first.close()

        val second = open(file)
        assertNull(conversationPort(second.dao(), Clock { 20L }).pickedModel(chat.id))
        second.close()
    }

    @Test
    fun aSummaryRecordedBeforeAClosedDatabaseStillShapesTheContextAfterItReopens() = runTest {
        val file = folder.newFile("compacted.db")
        val first = open(file)
        val conversation = conversationPort(first.dao(), Clock { 10L }).create("hello")
        val events = repository(first.dao())
        events.createTask("t1", TaskRequest(Origin.User, conversation.id, "first question"), 10L, workspaceId = null)
        events.append(conversation.id, TaskEvent.UserMessage("e1", "t1", 10L, Origin.User, "first question"))
        events.append(conversation.id, TaskEvent.AssistantMessage("e2", "t1", 11L, "first answer"))
        events.append(conversation.id, TaskEvent.TaskFinished("e3", "t1", 12L))
        events.createTask("t2", TaskRequest(Origin.User, conversation.id, "second question"), 13L, workspaceId = null)
        events.append(conversation.id, TaskEvent.UserMessage("e4", "t2", 13L, Origin.User, "second question"))
        val compacted = TaskEvent.ContextCompacted(
            "e5", "t2", 14L, "The user asked a first question.", listOf("t1"), partialTaskId = null, partialLastEventId = null,
            estimateBefore = 90_000, estimateAfter = 12_000,
        )
        events.append(conversation.id, compacted)
        first.close()

        val second = open(file)
        val log = repository(second.dao()).history(conversation.id)
        second.close()

        assertEquals(compacted, log.last())
        // Every original event is still in the log; the request leaves the covered task out and carries the summary.
        assertEquals(listOf("e1", "e2", "e3", "e4", "e5"), log.map { it.id })
        val messages = requireNotNull(ContextAssembler.capture(log, "t2").fit(400_000)).messages.map { it.content }
        assertFalse(messages.any { it == "first question" || it == "first answer" })
        assertTrue(messages.any { it.endsWith(compacted.summary) })
        assertTrue("second question" in messages)
    }

    /**
     * Approval events for `skill_run` and `skill_financial_execute`, encoded by the baseline (dae932b) serializer before
     * 6.12 removed the skill runtime. Old chats must still read them as approvals, not as [TaskEvent.Unknown].
     */
    @Test
    fun storedSkillRuntimeApprovalsFromBefore612StillDecode() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val dao = db.dao()
        val payloads = assertNotNull(javaClass.getResourceAsStream("/legacy-skill/skill-approval-events.jsonl"))
            .use { it.readBytes().decodeToString() }.lines().filter { it.isNotBlank() }
        assertEquals(2, payloads.size)
        payloads.forEachIndexed { index, payload ->
            val id = (Json.parseToJsonElement(payload) as JsonObject).getValue("id").jsonPrimitive.content
            dao.insertEvent(TaskEventEntity(id = id, taskId = "t1", conversationId = "c", at = 10L + index, payload = payload))
        }

        val (run, execute) = repository(dao).history("c").map { assertIs<TaskEvent.ApprovalRequested>(it).approval }
        assertEquals(RiskAssessment.EGRESS, run.risk)
        assertEquals("skill_run", run.call.call.name)
        assertEquals("skill_run", run.call.description.key)
        assertEquals(
            setOf("skill", "skillVersion", "skillSha256", "skillArchiveSha256", "skillCommand", "skillInternet"),
            run.call.description.args.keys,
        )
        assertEquals("""["node","index.cjs","status"]""", run.call.description.args.getValue("skillCommand").content)
        assertEquals(JsonPrimitive(true), run.call.description.args["skillInternet"])

        assertEquals(RiskAssessment.FINANCIAL, execute.risk)
        assertEquals("skill_run", execute.call.call.name)
        assertEquals("skill_financial_execute", execute.call.description.key)
        assertEquals(
            mapOf(
                "financialAsset" to "USDT", "financialAmount" to "1000.5",
                "financialDestination" to "fixture-target", "financialNetwork" to "fixture-net",
            ),
            execute.call.description.args.filterKeys { it.startsWith("financial") }.mapValues { it.value.content },
        )
        assertEquals("fixture", execute.call.description.args.getValue("skill").content)
        db.close()
    }

    @Test
    fun anUnreadableStoredEventBecomesUnknownInsteadOfCrashing() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val dao = db.dao()
        dao.insertEvent(TaskEventEntity(id = "bad", taskId = "t", conversationId = "c", at = 1L, payload = "{not json"))
        val future = """{"type":"from_the_future","id":"new","taskId":"t","at":2}"""
        dao.insertEvent(TaskEventEntity(id = "new", taskId = "t", conversationId = "c", at = 2L, payload = future))

        val read = repository(dao).observe("c").first()

        assertEquals(2, read.size)
        read.forEach { assertIs<TaskEvent.Unknown>(it) }
        db.close()
    }

    @Test
    fun largeUtf8EventUsesAReferenceOnFirstInsertAndReadsFullyAfterReopen() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val c = conversationPort(first.dao()).create("x")
        val events = repository(first.dao())
        events.createTask("t", TaskRequest(Origin.User, c.id, "x"), 1L, workspaceId = null)
        val call = ToolCall("call", "web_read", "{}")
        val requested = TaskEvent.ToolCallRequested(
            "request", "t", 2L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup"))),
        )
        val tail = "END OF FULL TOOL OUTPUT"
        val source = "https://fixture.example/full-page"
        // Without a hint the model gets all of it, so the row has no excerpt and reading the log reads the blob.
        val outcome = ToolOutcome("界".repeat(90_000) + tail, sourceUrls = listOf(source))
        val result = TaskEvent.ToolResult("result", "t", 3L, call.id, outcome)
        events.append(c.id, requested)
        events.append(c.id, result)
        val rows = first.dao().events(c.id)
        val fullJson = TaskEventJson.encode(result)
        assertEquals(TaskEventJson.encode(requested), rows.first().payload)
        assertTrue(rows.last().payload.encodeToByteArray().size < 4096)
        assertFalse(tail in rows.last().payload)
        assertTrue(fullJson.length < 256 * 1024)
        assertTrue(fullJson.encodeToByteArray().size > 256 * 1024)
        first.close()

        val second = open(file)
        try {
            val reopened = repository(second.dao())
            assertEquals(listOf(requested, result), reopened.history(c.id))
            assertEquals(listOf(requested, result), reopened.observe(c.id).first())
            val blob = blobRoot.walkTopDown().single { it.isFile }
            assertEquals(7, UUID.fromString(blob.name).version())
            RandomAccessFile(blob, "rw").use { it.writeByte('x'.code) }
            assertEquals(TaskEvent.Unknown(result.id, result.taskId, result.at), reopened.history(c.id).last())
            assertEquals(listOf("t"), reopened.unfinishedTasks().map { it.taskId })
            assertTrue(blob.delete())
            assertEquals(TaskEvent.Unknown(result.id, result.taskId, result.at), reopened.history(c.id).last())
            assertEquals(listOf("t"), reopened.unfinishedTasks().map { it.taskId })
        } finally {
            second.close()
        }
    }

    @Test
    fun shellGrantFieldsRoundTripAndEventsWithoutThemStillDecode() = runTest {
        val file = folder.newFile("lumynoid.db")
        val db = open(file)
        try {
            val conversation = conversationPort(db.dao()).create("grants")
            val events = repository(db.dao())
            val call = TaskEvent.RequestedToolCall(ToolCall("shell-call", "shell_exec", "{}"), UiText("card.shell"))
            val approval = ToolApproval("shell-approval", call, RiskAssessment.DESTRUCTIVE, 43_200_002L)
            // Stored the way an older version wrote them: the new fields are at their defaults and are not written.
            val old = listOf(
                TaskEvent.ApprovalRequested("old-request", "old", 2L, approval),
                TaskEvent.ApprovalResolved("old-resolution", "old", 3L, approval.id, call.call.id, ApprovalResolution.APPROVED),
                TaskEvent.ToolResult("old-result", "old", 4L, call.call.id, ToolOutcome("ran")),
            )
            val granted = listOf(
                TaskEvent.ApprovalRequested("new-request", "new", 5L, approval, conversationGrantOffered = true),
                TaskEvent.ApprovalResolved(
                    "new-resolution", "new", 6L, approval.id, call.call.id, ApprovalResolution.APPROVED, conversationGrant = true,
                ),
                TaskEvent.ToolResult("new-result", "new", 7L, call.call.id, ToolOutcome("ran"), viaConversationGrant = true),
            )
            for (taskId in listOf("old", "new")) {
                events.createTask(taskId, TaskRequest(Origin.User, conversation.id, "x"), 1L, workspaceId = null)
            }
            for (event in old + granted) events.append(conversation.id, event)

            val payloads = db.dao().events(conversation.id).map { it.payload }
            assertTrue(payloads.take(3).none { it.contains("onversationGrant") })
            assertTrue(payloads.drop(3).all { it.contains("\"conversationGrant") || it.contains("\"viaConversationGrant") })
            assertEquals(old + granted, events.history(conversation.id))
            val stored = events.history(conversation.id)
            assertFalse((stored[0] as TaskEvent.ApprovalRequested).conversationGrantOffered)
            assertFalse((stored[1] as TaskEvent.ApprovalResolved).conversationGrant)
            assertFalse((stored[2] as TaskEvent.ToolResult).viaConversationGrant)
            assertTrue((stored[3] as TaskEvent.ApprovalRequested).conversationGrantOffered)
            assertTrue((stored[4] as TaskEvent.ApprovalResolved).conversationGrant)
            assertTrue((stored[5] as TaskEvent.ToolResult).viaConversationGrant)
        } finally {
            db.close()
        }
    }

    @Test
    fun recoveryClosesPersistedApprovalRequestsAndResolutionsWithoutReplayingEither() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversation = conversationPort(first.dao()).create("approvals")
        val events = repository(first.dao())
        val waitingCall = TaskEvent.RequestedToolCall(
            ToolCall("wait-call", "web_fixture", """{"text":"${"界".repeat(90_000)}"}"""),
            UiText("card.fixture"),
        )
        val resolvedCall = waitingCall.copy(call = ToolCall("resolved-call", "web_fixture", "{}"))
        val waiting = TaskEvent.ApprovalRequested(
            "request-wait", "waiting", 2L, ToolApproval("wait-id", waitingCall, RiskAssessment.EGRESS, 43_200_002L),
        )
        val request = TaskEvent.ApprovalRequested(
            "request-resolved", "resolved", 3L, ToolApproval("resolved-id", resolvedCall, RiskAssessment.EGRESS, 43_200_003L),
        )
        val resolution = TaskEvent.ApprovalResolved(
            "resolution", "resolved", 4L, request.approval.id, resolvedCall.call.id, ApprovalResolution.APPROVED,
        )
        for (taskId in listOf(waiting.taskId, request.taskId)) {
            events.createTask(taskId, TaskRequest(Origin.User, conversation.id, "x"), 1L, workspaceId = null)
        }
        for (event in listOf(waiting, request, resolution)) events.append(conversation.id, event)
        val rows = first.dao().events(conversation.id)
        assertTrue(StoredEventBlob.isEnvelope(rows.first().payload))
        assertTrue(rows[1].payload.startsWith("""{"type":"approval_requested""""))
        assertTrue(rows.last().payload.startsWith("""{"type":"approval_resolved""""))
        first.close()

        val second = open(file)
        try {
            val reopened = repository(second.dao())
            assertEquals(listOf(waiting, request, resolution), reopened.observe(conversation.id).first())
            assertTrue(blobRoot.walkTopDown().single { it.isFile }.delete())
            val pending = reopened.unfinishedTasks()
            assertEquals(setOf(waiting.taskId, request.taskId), pending.map { it.taskId }.toSet())
            var modelCalls = 0
            var registrySnapshots = 0
            val runner = TaskRunner(
                LlmPort { modelCalls++; emptyFlow() }, reopened, backgroundScope,
                tools = ToolRegistry(listOf(ToolProvider { registrySnapshots++; emptyList() })),
                resolveWorkspace = conversationPort(second.dao())::workspace,
            )
            runner.pendingConversations.first { it != null }

            val afterRecovery = reopened.history(conversation.id).drop(3).map { assertIs<TaskEvent.TaskFailed>(it) }
            assertEquals(pending.map { it.taskId }.toSet(), afterRecovery.map { it.taskId }.toSet())
            assertTrue(afterRecovery.all { it.reason == FailureReason.INTERRUPTED })
            assertTrue(reopened.unfinishedTasks().isEmpty())
            assertFalse(runner.resolve(waiting.approval.id, ApprovalDecision.APPROVE))
            assertEquals(0, modelCalls)
            assertEquals(0, registrySnapshots)
        } finally {
            second.close()
        }
    }

    @Test
    fun recoveryClosesTasksEndingInRejectionRetryOrExecutionDenialWithoutReplaying() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversation = conversationPort(first.dao()).create("retries")
        val events = repository(first.dao())
        val rejected = TaskEvent.ToolCallRejected("reject-only", "rejected", 2L, 1)
        val retryRejection = TaskEvent.ToolCallRejected("reject-before-retry", "retrying", 3L, 1)
        val retry = TaskEvent.LlmRetry("retry", retryRejection.taskId, 4L, 2)
        val denied = TaskEvent.ToolExecutionDenied("denied-only", "denied", 5L, "call-denied")
        val audit = listOf(rejected, retryRejection, retry, denied)
        val taskIds = setOf(rejected.taskId, retry.taskId, denied.taskId)
        for (taskId in taskIds) {
            events.createTask(taskId, TaskRequest(Origin.User, conversation.id, "x"), 1L, workspaceId = null)
        }
        for (event in audit) events.append(conversation.id, event)
        val rows = first.dao().events(conversation.id)
        assertTrue(rows.first().payload.startsWith("""{"type":"tool_call_rejected""""))
        assertTrue(rows[2].payload.startsWith("""{"type":"llm_retry""""))
        assertTrue(rows.last().payload.startsWith("""{"type":"tool_execution_denied""""))
        first.close()

        val second = open(file)
        try {
            val reopened = repository(second.dao())
            assertEquals(audit, reopened.history(conversation.id))
            assertEquals(taskIds, reopened.unfinishedTasks().map { it.taskId }.toSet())
            var modelCalls = 0
            var registrySnapshots = 0
            val runner = TaskRunner(
                LlmPort { modelCalls++; emptyFlow() }, reopened, backgroundScope,
                tools = ToolRegistry(listOf(ToolProvider { registrySnapshots++; emptyList() })),
                resolveWorkspace = conversationPort(second.dao())::workspace,
            )
            runner.pendingConversations.first { it != null }

            val interrupted = reopened.history(conversation.id).drop(audit.size).map { assertIs<TaskEvent.TaskFailed>(it) }
            assertEquals(taskIds, interrupted.map { it.taskId }.toSet())
            assertTrue(interrupted.all { it.reason == FailureReason.INTERRUPTED })
            assertTrue(reopened.unfinishedTasks().isEmpty())
            assertEquals(0, modelCalls)
            assertEquals(0, registrySnapshots)
        } finally {
            second.close()
        }
    }

    @Test
    fun providerConfigKeepsOnlyASecretReferenceNotTheKey() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val store = RoomProviderConfigStore(db.dao())

        store.save(ProviderConfig("p1", "Mine", null, "https://example.test/v1", SecretRef("provider_key_p1")))
        val row = db.dao().provider("p1")

        assertNotNull(row)
        assertEquals("provider_key_p1", row.secretRef)
        assertFalse(row.toString().contains("sk-"))
        assertEquals(SecretRef("provider_key_p1"), store.provider("p1")?.apiKey)
        db.close()
    }

    @Test
    fun providersModelsAndTheActiveChoiceRoundTrip() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val store = RoomProviderConfigStore(db.dao())
        assertEquals(null, store.active())

        store.save(ProviderConfig("p1", "One", "openrouter", "https://one.test/v1", SecretRef("k1")))
        store.save(ProviderConfig("p2", "Two", "anthropic", "https://two.test/v1", SecretRef("k2"), ProviderKind.ANTHROPIC))
        store.saveModel(ModelProfile("p1", "a"))
        store.saveModel(ModelProfile("p1", "b"))
        store.saveModel(ModelProfile("p1", "a")) // saved again: now the most recent
        store.setActive(ActiveModel("p1", "b"))
        store.setActive(ActiveModel("p2", "z"))

        assertEquals(listOf("p1", "p2"), store.providers().map { it.id })
        assertEquals("openrouter", store.provider("p1")?.presetId)
        assertEquals(ProviderKind.OPENAI_COMPATIBLE, store.provider("p1")?.kind)
        assertEquals(ProviderKind.ANTHROPIC, store.provider("p2")?.kind)
        assertEquals(listOf("b", "a"), store.models("p1").map { it.modelId })
        assertEquals(ActiveModel("p2", "z"), store.active())
        db.close()
    }

    @Test
    fun deletingAProviderRemovesItsRowAndModelsAndMovesTheChoiceInOneStep() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val store = RoomProviderConfigStore(db.dao())
        store.save(ProviderConfig("p1", "One", null, "https://one.test/v1", SecretRef("k1")))
        store.save(ProviderConfig("p2", "Two", null, "https://two.test/v1", SecretRef("k2")))
        store.save(ProviderConfig("p3", "Three", null, "https://three.test/v1", SecretRef("k3")))
        for (p in listOf("p1", "p2", "p3")) store.saveModel(ModelProfile(p, "m-$p"))
        store.setBackups(listOf(BackupModel("p2", "m-p2"), BackupModel("p3", "m-p3")))
        store.setActive(ActiveModel("p1", "m-p1"))

        // Another provider: the choice stays, the backup order of the rest holds (rank gaps are fine).
        store.deleteProvider("p2", ActiveModel("p3", "m-p3"))
        assertEquals(listOf("p1", "p3"), store.providers().map { it.id })
        assertTrue(store.models("p2").isEmpty())
        assertEquals(ActiveModel("p1", "m-p1"), store.active())
        assertEquals(listOf("p3"), store.providers().filter { it.backupRank != null }.map { it.id })
        assertEquals(listOf("m-p3"), store.models("p3").map { it.modelId })

        // The chat provider: the choice becomes the replacement.
        store.deleteProvider("p1", ActiveModel("p3", "m-p3"))
        assertEquals(listOf("p3"), store.providers().map { it.id })
        assertEquals(ActiveModel("p3", "m-p3"), store.active())

        // The last one, no replacement: the choice row is removed. A missing provider changes nothing.
        store.deleteProvider("nope", null)
        assertEquals(ActiveModel("p3", "m-p3"), store.active())
        store.deleteProvider("p3", null)
        assertTrue(store.providers().isEmpty())
        assertEquals(null, store.active())
        assertTrue(store.models("p3").isEmpty())
        db.close()
    }

    @Test
    fun conversationsAreOrderedByLastActivityAndTitledFromTheFirstMessage() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        var now = 0L
        val port = conversationPort(db.dao(), Clock { now })
        val events = repository(db.dao())
        now = 1; val a = port.create("  first\nline  ")
        now = 2; val b = port.create("second")
        assertEquals(listOf(b.id, a.id), port.observeAll().first().map { it.id })
        assertEquals("first", a.title)

        events.append(a.id, TaskEvent.TaskQueued("q", "t", 50L))
        val all = port.observeAll().first()
        assertEquals(listOf(a.id, b.id), all.map { it.id })
        assertEquals(50L, all.first().lastActivityAt)
        assertEquals(2L, all.last().lastActivityAt)
        assertEquals(a.id, port.latest()?.id)
        db.close()
    }

    @Test
    fun anAuditOnlyChatGetsItsTitleFromItsFirstRealMessage() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val port = conversationPort(db.dao())
            val events = repository(db.dao())
            val chat = port.create("")
            events.append(chat.id, TaskEvent.TaskQueued("install-queued", "install", 2L))
            assertEquals("", port.latest()?.title)

            events.append(chat.id, TaskEvent.UserMessage("first", "first-task", 3L, Origin.User, " first question \nextra"))
            events.append(chat.id, TaskEvent.UserMessage("second", "second-task", 4L, Origin.User, "other question"))
            assertEquals("first question", port.latest()?.title)
        } finally {
            db.close()
        }
    }

    @Test
    fun aMessageKeepsItsAttachmentsAcrossARestartAndAFilesOnlyOneTitlesAnUntitledChat() = runTest {
        val file = folder.newFile("lumynoid.db")
        val files = listOf(
            Attachment("attachments/q3 report.pdf", "application/pdf", 2048),
            Attachment("attachments/data.csv", "text/csv", 10),
        )
        val first = open(file)
        val chat = conversationPort(first.dao()).create("")
        repository(first.dao()).append(chat.id, TaskEvent.UserMessage("m1", "t1", 3L, Origin.User, "", attachments = files))
        first.close()

        val second = open(file)
        try {
            val message = repository(second.dao()).history(chat.id).filterIsInstance<TaskEvent.UserMessage>().single()
            assertEquals(files, message.attachments)
            assertEquals("", message.text)
            assertEquals("q3 report.pdf", conversationPort(second.dao()).latest()?.title)
        } finally {
            second.close()
        }
    }

    @Test
    fun renameKeepsTheOldTitleWhenBlank() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val c = port.create("old")

        assertFalse(port.rename(c.id, "   "))
        assertEquals("old", port.latest()?.title)
        assertEquals(true, port.rename(c.id, "  new name "))
        assertEquals("new name", port.latest()?.title)
        db.close()
    }

    @Test
    fun projectRenameSavesTheTrimmedNameAndKeepsTheOldOneWhenBlank() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db.dao())
        val project = assertNotNull(projects.create("Old"))
        val other = assertNotNull(projects.create("Other"))
        assertTrue(projects.saveInstructions(project.id, "Rules"))

        assertFalse(projects.rename(project.id, "   "))
        assertFalse(projects.rename("no-such-project", "New"))
        assertEquals(listOf(project.copy(instructions = "Rules"), other), projects.observeAll().first())

        // Only the name changes: the workspace and the instructions stay, and so does the other project.
        assertTrue(projects.rename(project.id, "  New name "))
        assertEquals(listOf(project.copy(name = "New name", instructions = "Rules"), other), projects.observeAll().first())
        db.close()
    }

    @Test
    fun aProjectBeingDeletedKeepsItsName() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db.dao())
        val project = assertNotNull(projects.create("Doomed"))
        db.dao().markProjectDeleting(project.id)

        assertFalse(projects.rename(project.id, "New name"))
        assertEquals(listOf(project.copy(deleting = true)), projects.observeAll().first())
        db.close()
    }

    @Test
    fun deleteRemovesTheConversationItsTasksAndEventsAndLeavesOthersIntact() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val gone = port.create("gone")
        val kept = port.create("kept")
        for ((c, t) in listOf(gone.id to "t1", kept.id to "t2")) {
            events.createTask(t, TaskRequest(Origin.User, c, "x"), 1L, workspaceId = null)
            events.append(c, TaskEvent.UserMessage("e-$t", t, 2L, Origin.User, "x"))
        }

        assertTrue(port.delete(gone.id))

        assertEquals(listOf(kept.id), port.observeAll().first().map { it.id })
        assertEquals(emptyList(), events.history(gone.id))
        assertEquals(listOf("e-t2"), events.history(kept.id).map { it.id })
        assertEquals(1, db.dao().taskCount())

        assertTrue(port.delete(gone.id)) // already gone: cleanup stays idempotent
        assertEquals(listOf(kept.id), port.observeAll().first().map { it.id })
        db.close()
    }

    @Test
    fun deletingAPlainChatRemovesBlobsThenItsScratchThenTheRowAndAFailedScratchDeleteKeepsTheRowForRetry() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val events = repository(db.dao())
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        val scratch = RecordingChatWorkspaces()
        val port = conversationPort(db.dao(), chatWorkspaces = scratch)
        scratch.onDelete = { id ->
            // Blobs are already gone, the row is still there.
            seen += (blobRoot.list().orEmpty().isNotEmpty() to (db.dao().conversationWorkspace(id) != null))
        }
        val chat = port.create("plain")
        val kept = port.create("kept")
        events.createTask("t1", TaskRequest(Origin.User, chat.id, "x"), 1L, workspaceId = null)
        events.append(chat.id, TaskEvent.ToolResult("big", "t1", 2L, "call", ToolOutcome("x".repeat(300_000))))
        assertTrue(blobRoot.list().orEmpty().isNotEmpty())

        scratch.failing = true
        assertFailsWith<java.io.IOException> { port.delete(chat.id) }
        assertEquals(setOf(chat.id, kept.id), port.observeAll().first().map { it.id }.toSet())
        assertEquals(setOf(chat.id, kept.id), port.liveConversationIds())

        scratch.failing = false
        assertTrue(port.delete(chat.id))
        assertEquals(listOf(chat.id), scratch.deleted)
        assertEquals(listOf(false to true, false to true), seen)
        assertEquals(listOf(kept.id), port.observeAll().first().map { it.id })
        assertEquals(setOf(kept.id), port.liveConversationIds())
        // A retry after success finds no row and deletes nothing more.
        assertTrue(port.delete(chat.id))
        assertEquals(listOf(chat.id), scratch.deleted)
        db.close()
    }

    @Test
    fun deletingOneProjectChatKeepsSharedFilesAndTheOtherChatsLogAfterReopen() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        var gateOpen = true
        val port = conversationPort(
            first.dao(),
            deleteWhenIdle = { _, delete -> if (gateOpen) { delete(); true } else false },
        )
        val events = repository(first.dao())
        val projects = projectPort(first.dao(), port)
        val project = assertNotNull(projects.create("  Shared work  "))
        assertTrue(projects.saveInstructions(project.id, "Keep the output compact."))
        assertFalse(projects.saveInstructions(project.id, "x".repeat(2_001)))
        val a = port.create("a", project.id)
        val b = port.create("b", project.id)
        val sharedFile = File(folder.root, "workspaces/${project.workspaceId}/notes.txt").apply {
            Files.createDirectories(toPath().parent)
            writeText("project notes")
        }
        val linuxPackageFile = File(folder.root, "package-plans/${project.workspaceId}/root/usr/bin/tool").apply {
            Files.createDirectories(toPath().parent)
            writeText("linux package")
        }
        val tail = "END OF FULL TOOL OUTPUT"
        fun result(taskId: String) = TaskEvent.ToolResult(
            "result-$taskId", taskId, 3L, "call-$taskId", ToolOutcome("界".repeat(90_000) + tail),
        )
        for ((c, t) in listOf(a.id to "ta", b.id to "tb")) {
            events.createTask(t, TaskRequest(Origin.User, c, "x"), 1L, project.workspaceId)
            events.append(c, TaskEvent.ToolCallRequested(
                "request-$t", t, 2L, "",
                listOf(TaskEvent.RequestedToolCall(ToolCall("call-$t", "web_fixture_lookup", "{}"), UiText("card.fixture.lookup"))),
            ))
            events.append(c, result(t))
            events.append(c, TaskEvent.TaskFinished("finished-$t", t, 4L))
        }
        fun blobDirectory(conversationId: String) =
            File(blobRoot, Base64.getUrlEncoder().withoutPadding().encodeToString(conversationId.encodeToByteArray()))
        val blobsA = blobDirectory(a.id)
        val blobsB = blobDirectory(b.id)
        assertEquals(1, blobsA.walkTopDown().filter { it.isFile }.count())
        assertEquals(1, blobsB.walkTopDown().filter { it.isFile }.count())
        // A link inside A's tree must never pull B's files into the deletion.
        Files.createSymbolicLink(File(blobsA, "escape").toPath(), blobsB.toPath())

        // Unfinished work blocks deletion: rows, blobs and workspace stay intact.
        gateOpen = false
        assertFalse(port.delete(a.id))
        assertTrue(blobsA.exists() && blobsB.exists())
        assertEquals(2, first.dao().taskCount())
        assertEquals(3, events.history(a.id).size)

        gateOpen = true
        assertTrue(port.delete(a.id))
        assertFalse(blobsA.exists())
        assertEquals(1, blobsB.walkTopDown().filter { it.isFile }.count())
        assertEquals(listOf(b.id), port.observeAll().first().map { it.id })
        assertEquals(emptyList(), events.history(a.id))
        first.close()

        val second = open(file)
        try {
            val reopened = repository(second.dao())
            assertEquals(emptyList(), reopened.history(a.id))
            val keptResult = reopened.history(b.id).filterIsInstance<TaskEvent.ToolResult>().single()
            assertEquals(result("tb"), keptResult)
            assertTrue(keptResult.outcome.output.endsWith(tail))
            assertFalse(blobsA.exists())
            assertEquals(1, blobsB.walkTopDown().filter { it.isFile }.count())
            val conversations = conversationPort(second.dao())
            assertEquals(b.copy(lastActivityAt = 4L), conversations.latest())
            assertEquals(ConversationWorkspace.Project(project.workspaceId, project.id), conversations.workspace(b.id))
            assertEquals(null, conversations.workspace(a.id))
            assertEquals(
                project.copy(name = "Shared work", instructions = "Keep the output compact."),
                projectPort(second.dao()).observeAll().first().single(),
            )
            assertEquals("project notes", sharedFile.readText())
            assertEquals("linux package", linuxPackageFile.readText())
        } finally {
            second.close()
        }
    }

    @Test
    fun writesForADeletedConversationLeaveNoRowsOrBlobs() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("gone")
        assertTrue(port.delete(c.id))

        assertFailsWith<IllegalStateException> {
            events.createTask("t1", TaskRequest(Origin.User, c.id, "x"), 2L, workspaceId = null)
        }
        events.append(c.id, TaskEvent.UserMessage("e1", "t1", 2L, Origin.User, "x"))
        val call = TaskEvent.RequestedToolCall(ToolCall("call", "web_fixture_lookup", "{}"), UiText("card.fixture.lookup"))
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ToolCallRequested("e2", "t1", 3L, "", listOf(call)))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ToolResult("e3", "t1", 4L, call.call.id, ToolOutcome("not stored")))
        }
        val approval = ToolApproval("approval", call, RiskAssessment.EGRESS, 5L)
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ApprovalRequested("e4", "t1", 4L, approval))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ApprovalResolved("e5", "t1", 4L, approval.id, call.call.id, ApprovalResolution.APPROVED))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ToolCallRejected("e6", "t1", 5L, 1))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ToolExecutionDenied("e7", "t1", 5L, call.call.id))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.LlmRetry("e8", "t1", 5L, 2))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.LlmUsage("e8u", "t1", 5L, 1, "p", "m", 10, 2))
        }
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.BudgetReached("e8b", "t1", 5L, 256))
        }
        // Stale large payloads publish a blob before the insert fails; none may survive as an orphan.
        assertFailsWith<IllegalStateException> {
            events.append(c.id, TaskEvent.ToolResult("e9", "t1", 6L, call.call.id, ToolOutcome("界".repeat(90_000))))
        }
        events.append(c.id, TaskEvent.UserMessage("e10", "t1", 7L, Origin.User, "界".repeat(90_000)))

        assertEquals(0, db.dao().taskCount())
        assertEquals(emptyList(), events.history(c.id))
        assertEquals(emptyList(), blobRoot.walkTopDown().filter { it.isFile }.toList())
        db.close()
    }

    @Test
    fun usageAndTheSentZoneSurviveTheStoreAndKeepTheirNullsAndOrder() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        events.createTask("t", TaskRequest(Origin.User, c.id, "x"), 1L, workspaceId = null)
        val message = TaskEvent.UserMessage("m", "t", 1L, Origin.User, "hello", "Asia/Jakarta")
        val first = TaskEvent.LlmUsage("u1", "t", 2L, 1, "p1", "model-a", 1200, 40, 900, null)
        val second = TaskEvent.LlmUsage("u2", "t", 3L, 2, null, null)
        val end = TaskEvent.TaskFinished("f", "t", 4L)
        for (event in listOf(message, first, second, end)) events.append(c.id, event)

        assertEquals(listOf(message, first, second, end), events.history(c.id))
        assertEquals("Asia/Jakarta", (events.history(c.id).first() as TaskEvent.UserMessage).zoneId)
        assertEquals(emptyList(), events.unfinishedTasks())
        db.close()
    }

    @Test
    fun theLimitNoticeTheContinueOriginAndAReminderSurviveTheStore() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        events.createTask("t", TaskRequest(Origin.Continue("earlier"), c.id, "go"), 1L, workspaceId = null)
        val message = TaskEvent.UserMessage("m", "t", 1L, Origin.Continue("earlier"), "go")
        val result = TaskEvent.ToolResult("r", "t", 2L, "call", ToolOutcome("ok"), reminder = "again")
        val reached = TaskEvent.BudgetReached("b", "t", 3L, 256)
        for (event in listOf(message, result, reached)) events.append(c.id, event)

        assertEquals(listOf(message, result, reached), events.history(c.id))
        // The notice is not terminal: a task that stops after it is still unfinished for recovery.
        assertEquals(listOf("t"), events.unfinishedTasks().map { it.taskId })
        db.close()
    }

    @Test
    fun aCanvasIsFoundByItsIdWithItsOwnChatAndKnowsWhetherItWasAnswered() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        val other = port.create("y")
        for ((task, chat) in listOf("t" to c, "o" to other)) {
            events.createTask(task, TaskRequest(Origin.User, chat.id, "go"), 1L, workspaceId = null)
        }
        val expects = listOf(CanvasField("plan", CanvasFieldType.ENUM, listOf("A", "B")))
        val shown = TaskEvent.CanvasShown("canvas", "t", 2L, "Plans", "<p>" + "x".repeat(24_000) + "</p>", expects)
        events.append(c.id, shown)
        events.append(other.id, TaskEvent.TaskQueued("plain", "o", 2L))

        assertEquals(StoredCanvas(c.id, shown, answered = false), events.canvas("canvas"))
        assertNull(events.canvas("plain"))
        assertNull(events.canvas("missing"))
        assertTrue("t" in events.unfinishedTasks().map { it.taskId })
        assertTrue(runCatching { events.append("gone", shown.copy(id = "canvas2")) }.isFailure)

        // One answer per canvas, and it is still known after the app starts again.
        val answer = TaskRequest(Origin.Canvas("canvas"), c.id, "{}", runKey = CanvasAnswer.runKey("canvas"))
        assertTrue(events.createTask("a", answer, 3L, workspaceId = null))
        assertFalse(events.createTask("a2", answer, 4L, workspaceId = null))
        // Every character is escaped twice in the row, the most an answer can take.
        val largest = "{" + "\\\"".repeat(CanvasAnswer.MAX_BYTES / 2) + "}"
        // The key without its message is no answer; freeing it lets the next try through.
        events.append(c.id, TaskEvent.TaskQueued("q", "a", 3L))
        assertEquals(false, events.canvas("canvas")?.answered)
        events.releaseRunKey(CanvasAnswer.runKey("canvas"))
        assertTrue(events.createTask("a3", answer, 5L, workspaceId = null))
        events.append(c.id, TaskEvent.TaskQueued("q3", "a3", 5L))
        events.append(c.id, TaskEvent.UserMessage("m3", "a3", 5L, Origin.Canvas("canvas"), largest))
        assertEquals(true, repository(db.dao()).canvas("canvas")?.answered)

        port.delete(c.id)
        assertNull(events.canvas("canvas"))
        db.close()
    }

    @Test
    fun aFormIsFoundByItsIdWithItsOwnChatAndKnowsWhetherItWasAnswered() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        val other = port.create("y")
        for ((task, chat) in listOf("t" to c, "o" to other)) {
            events.createTask(task, TaskRequest(Origin.User, chat.id, "go"), 1L, workspaceId = null)
        }
        val components = Json.parseToJsonElement(
            """[{"id":"db","component":"ChoicePicker","label":"Database","options":[{"label":"A","value":"a"}],"value":{"@path":"/db"}}]""",
        ) as JsonArray
        val shown = TaskEvent.FormShown("form", "t", 2L, "Pick", components, JsonObject(mapOf("db" to JsonArray(listOf(JsonPrimitive("a"))))))
        events.append(c.id, shown)
        events.append(other.id, TaskEvent.TaskQueued("plain", "o", 2L))

        assertEquals(StoredForm(c.id, shown, answered = false), events.form("form"))
        assertNull(events.form("plain"))
        assertNull(events.form("missing"))
        assertTrue("t" in events.unfinishedTasks().map { it.taskId })
        assertTrue(runCatching { events.append("gone", shown.copy(id = "form2")) }.isFailure)

        // One answer per form, and it is still known after the app starts again.
        val answer = TaskRequest(Origin.Form("form"), c.id, """{"db":["a"]}""", runKey = FormAnswer.runKey("form"))
        assertTrue(events.createTask("a", answer, 3L, workspaceId = null))
        assertFalse(events.createTask("a2", answer, 4L, workspaceId = null))
        events.append(c.id, TaskEvent.TaskQueued("q", "a", 3L))
        assertEquals(false, events.form("form")?.answered)
        events.releaseRunKey(FormAnswer.runKey("form"))
        assertTrue(events.createTask("a3", answer, 5L, workspaceId = null))
        events.append(c.id, TaskEvent.TaskQueued("q3", "a3", 5L))
        events.append(c.id, TaskEvent.UserMessage("m3", "a3", 5L, Origin.Form("form"), """{"db":["a"]}"""))
        assertEquals(true, repository(db.dao()).form("form")?.answered)

        port.delete(c.id)
        assertNull(events.form("form"))
        db.close()
    }

    @Test
    fun aScheduleReportSurvivesTheStoreIsNotAnEndAndIsNeverDroppedSilently() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        events.createTask("t", TaskRequest(Origin.Scheduled("s"), c.id, "go"), 1L, workspaceId = null)
        val report = TaskEvent.ScheduleReported("r", "t", 2L, ScheduleOutcome.UNCHANGED, "No news")
        events.append(c.id, report)

        assertEquals(listOf<TaskEvent>(report), events.history(c.id))
        assertEquals(listOf("t"), events.unfinishedTasks().map { it.taskId })
        assertTrue(runCatching { events.append("gone", report.copy(id = "r2")) }.isFailure)
        db.close()
    }

    @Test
    fun unfinishedTasksListsEveryTaskWhoseLastEventIsNotTerminal() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("x")
        val other = port.create("y")
        suspend fun create(id: String, conv: String = c.id) =
            events.createTask(id, TaskRequest(Origin.User, conv, "x"), 1L, workspaceId = null)
        suspend fun add(event: TaskEvent, conv: String = c.id) = events.append(conv, event)

        create("none")
        create("queued"); add(TaskEvent.TaskQueued("q1", "queued", 1L))
        create("user"); add(TaskEvent.TaskQueued("q2", "user", 1L)); add(TaskEvent.UserMessage("u2", "user", 2L, Origin.User, "x"))
        create("answered"); add(TaskEvent.UserMessage("u3", "answered", 1L, Origin.User, "x")); add(TaskEvent.AssistantMessage("a3", "answered", 2L, "y"))
        val call = ToolCall("c", "web_fixture_lookup", "{}")
        create("requested")
        add(TaskEvent.ToolCallRequested(
            "requested", "requested", 2L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup"))),
        ))
        create("result")
        add(TaskEvent.ToolResult("result", "result", 2L, call.id, ToolOutcome("x")))
        create("finished"); add(TaskEvent.UserMessage("u4", "finished", 1L, Origin.User, "x")); add(TaskEvent.TaskFinished("f4", "finished", 2L))
        create("failed"); add(TaskEvent.TaskFailed("f5", "failed", 2L, FailureReason.INTERRUPTED))
        create("cancelled"); add(TaskEvent.UserMessage("u6", "cancelled", 1L, Origin.User, "x")); add(TaskEvent.TaskCancelled("c6", "cancelled", 2L))
        create("usage-open"); add(TaskEvent.UserMessage("u9", "usage-open", 1L, Origin.User, "x")); add(TaskEvent.LlmUsage("l9", "usage-open", 2L, 1, "p", "m", 4, 1))
        create("usage-done"); add(TaskEvent.LlmUsage("l10", "usage-done", 2L, 1, null, null)); add(TaskEvent.TaskFinished("f10", "usage-done", 3L))
        create("unknown", other.id); add(TaskEvent.Unknown("k7", "unknown", 2L), other.id)
        create("unreadable", other.id)
        db.dao().insertEvent(TaskEventEntity(id = "bad", taskId = "unreadable", conversationId = other.id, at = 3L, payload = "{not json"))
        create("other-open", other.id); add(TaskEvent.UserMessage("u8", "other-open", 1L, Origin.User, "x"), other.id)

        val unfinished = events.unfinishedTasks()

        assertEquals(
            setOf(
                "none" to c.id, "queued" to c.id, "user" to c.id, "answered" to c.id,
                "requested" to c.id, "result" to c.id, "usage-open" to c.id, "other-open" to other.id,
            ),
            unfinished.map { it.taskId to it.conversationId }.toSet(),
        )
        db.close()
    }

    @Test
    fun deleteWaitsForTheRunnersGateUntilTheConversationIsIdle() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val events = repository(db.dao())
        val release = CompletableDeferred<Unit>()
        val runner = TaskRunner(
            LlmPort { flow { emit(LlmChunk.TextDelta("working")); release.await(); emit(LlmChunk.Done()) } },
            events, backgroundScope,
            resolveWorkspace = conversationPort(db.dao())::workspace,
        )
        runner.pendingConversations.first { it != null }
        val port = conversationPort(
            db.dao(),
            withLifecycle = runner::withConversationLifecycle,
            deleteWhenIdle = runner::deleteWhenIdle,
        )
        val c = port.create("busy")

        runner.submit(TaskRequest(Origin.User, c.id, "x"))
        runner.active.first { it?.conversationId == c.id }
        assertFalse(port.delete(c.id))
        assertEquals(listOf(c.id), port.observeAll().first().map { it.id })
        assertTrue(events.history(c.id).isNotEmpty())

        release.complete(Unit)
        runner.pendingConversations.first { it!!.isEmpty() }
        assertTrue(port.delete(c.id))
        assertEquals(emptyList(), events.history(c.id))
        assertEquals(0, db.dao().taskCount())
        db.close()
    }

    @Test
    fun deletionRefusesASymlinkedBlobRootButUnlinksASymlinkedLeaf() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val port = conversationPort(db.dao())
        val events = repository(db.dao())
        val c = port.create("guarded")
        events.createTask("t", TaskRequest(Origin.User, c.id, "x"), 1L, workspaceId = null)
        events.append(c.id, TaskEvent.TaskFinished("f", "t", 2L))
        val victim = folder.newFolder("victim")
        val kept = File(victim, "kept.txt").apply { writeText("kept") }
        Files.createSymbolicLink(blobRoot.toPath(), victim.toPath())

        assertFailsWith<IllegalStateException> { port.delete(c.id) }
        assertEquals(listOf(c.id), port.observeAll().first().map { it.id })
        assertEquals(1, events.history(c.id).size)
        val store = EventBlobStore(blobRoot)
        assertFailsWith<IllegalStateException> { store.deleteConversation(c.id) }
        assertFailsWith<IllegalStateException> { store.discard(c.id, EventBlobRef(UUID.randomUUID().toString(), 0, "")) }
        assertEquals("kept", kept.readText())

        // With a real root, a symlinked conversation leaf is unlinked without touching its target.
        assertTrue(blobRoot.delete())
        Files.createDirectories(blobRoot.toPath())
        val leaf = File(blobRoot, Base64.getUrlEncoder().withoutPadding().encodeToString(c.id.encodeToByteArray()))
        Files.createSymbolicLink(leaf.toPath(), victim.toPath())
        assertTrue(port.delete(c.id))
        assertFalse(leaf.exists())
        assertEquals("kept", kept.readText())
        assertEquals(emptyList(), events.history(c.id))
        db.close()
    }

    @Test
    fun instructionsRoundTripByWorkspaceWithUnicodeLimitsAndClearing() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val projects = projectPort(first.dao())
        val project = assertNotNull(projects.create("Rules"))
        val other = assertNotNull(projects.create("Other"))
        assertEquals("", projects.instructionsForWorkspace(project.workspaceId))
        assertNull(projects.instructionsForWorkspace("no-such-workspace"))

        // Multiline text is stored verbatim, without trimming, and keyed by the unique workspace.
        val multiline = "  Keep answers short.\nUse metric units.\n\tindented  "
        assertTrue(projects.saveInstructions(project.id, multiline))
        assertEquals(multiline, projects.instructionsForWorkspace(project.workspaceId))
        assertTrue(projects.saveInstructions(other.id, "Other rules"))
        assertEquals("Other rules", projects.instructionsForWorkspace(other.workspaceId))

        // Exactly 2,000 code points, including supplementary ones, persist in full.
        val atLimit = "line\n" + "😀".repeat(ProjectPort.MAX_INSTRUCTION_CODE_POINTS - 5)
        assertEquals(ProjectPort.MAX_INSTRUCTION_CODE_POINTS, atLimit.codePointCount(0, atLimit.length))
        assertTrue(projects.saveInstructions(project.id, atLimit))
        assertEquals(atLimit, projects.instructionsForWorkspace(project.workspaceId))

        // One code point over is rejected without touching the stored value.
        assertFalse(projects.saveInstructions(project.id, atLimit + "𝄞"))
        assertEquals(atLimit, projects.instructionsForWorkspace(project.workspaceId))
        first.close()

        val second = open(file)
        try {
            val reopened = projectPort(second.dao())
            assertEquals(atLimit, reopened.instructionsForWorkspace(project.workspaceId))
            assertEquals(atLimit, reopened.observeAll().first().single { it.id == project.id }.instructions)
            assertEquals("Other rules", reopened.instructionsForWorkspace(other.workspaceId))
            assertTrue(reopened.saveInstructions(project.id, ""))
            assertEquals("", reopened.instructionsForWorkspace(project.workspaceId))
        } finally {
            second.close()
        }
    }

    @Test
    fun theRunnerSendsStoredProjectInstructionsAndRefreshesThemOnlyForNewTasks() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db.dao())
        val conversations = conversationPort(db.dao())
        val events = repository(db.dao())
        val project = assertNotNull(projects.create("Rules"))
        assertTrue(projects.saveInstructions(project.id, "Keep answers short.\nUse metric units."))
        val requests = mutableListOf<LlmRequest>()
        val runner = TaskRunner(
            LlmPort { sent ->
                requests += sent
                flow { emit(LlmChunk.TextDelta("ok")); emit(LlmChunk.Done()) }
            },
            events, backgroundScope,
            resolveWorkspace = conversations::workspace,
            instructionsForWorkspace = projects::instructionsForWorkspace,
        )
        runner.pendingConversations.first { it != null }
        val projectChat = conversations.create("first", project.id)
        val plainChat = conversations.create("ordinary")

        suspend fun turn(conversationId: String, input: String) {
            runner.submit(TaskRequest(Origin.User, conversationId, input))
            runner.pendingConversations.first { it!!.isEmpty() }
        }
        turn(projectChat.id, "hello")
        turn(plainChat.id, "hi")
        assertTrue(projects.saveInstructions(project.id, "Updated rules"))
        turn(projectChat.id, "again")

        assertEquals(
            listOf(LlmMessage(Role.SYSTEM, "Keep answers short.\nUse metric units."), LlmMessage(Role.USER, "hello")),
            requests[0].messages.drop(1),
        )
        assertTrue(requests.all { it.messages.first().content.startsWith("You are Lumy") })
        assertEquals(listOf(LlmMessage(Role.USER, "hi")), requests[1].messages.drop(1))
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "Updated rules"),
                LlmMessage(Role.USER, "hello"), LlmMessage(Role.ASSISTANT, "ok"),
                LlmMessage(Role.USER, "again"),
            ),
            requests[2].messages.drop(1),
        )
        db.close()
    }

    @Test
    fun duplicateRunKeyIsRejectedInSameAndReopenedProcessWhileNullKeysRemainUnlimited() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversations = conversationPort(first.dao())
        val events = repository(first.dao())
        val chat = conversations.create("Scheduled report")

        // Unlimited NULL run_keys still insert cleanly.
        assertTrue(events.createTask("chat-1", TaskRequest(Origin.User, chat.id, "one"), 1L, null))
        assertTrue(events.createTask("chat-2", TaskRequest(Origin.User, chat.id, "two"), 2L, null))
        // Missing conversation is never conflated with a duplicate run_key.
        assertFailsWith<IllegalStateException> {
            events.createTask("ghost", TaskRequest(Origin.Scheduled("s1"), "no-such-chat", "x", runKey = "s1:100"), 3L, null)
        }

        var firstProcessCalls = 0
        val runner1 = TaskRunner(
            LlmPort {
                firstProcessCalls++
                flow { emit(LlmChunk.TextDelta("first answer")); emit(LlmChunk.Done()) }
            },
            events, backgroundScope,
            resolveWorkspace = conversations::workspace,
        )
        runner1.pendingConversations.first { it != null }
        val req = TaskRequest(Origin.Scheduled("s1"), chat.id, "Daily summary")

        val submitted = runner1.submit(req, "s1:1000")
        assertNotNull(submitted)
        runner1.pendingConversations.first { it!!.isEmpty() }
        assertEquals(1, firstProcessCalls)
        val eventsAfterFirst = events.history(chat.id)

        // Same process replay returns null and performs zero duplicate work.
        assertNull(runner1.submit(req, "s1:1000"))
        assertEquals(1, firstProcessCalls)
        assertEquals(eventsAfterFirst, events.history(chat.id))
        assertFalse(runner1.busy.value)
        first.close()

        // Cross-process replay after DB reopen also returns null and performs zero duplicate work.
        val second = open(file)
        try {
            val reopenedEvents = repository(second.dao())
            val reopenedConversations = conversationPort(second.dao())
            var secondProcessCalls = 0
            val runner2 = TaskRunner(
                LlmPort {
                    secondProcessCalls++
                    flow { emit(LlmChunk.TextDelta("duplicate")); emit(LlmChunk.Done()) }
                },
                reopenedEvents, backgroundScope,
                resolveWorkspace = reopenedConversations::workspace,
            )
            runner2.pendingConversations.first { it != null }

            assertNull(runner2.submit(req, "s1:1000"))
            assertEquals(0, secondProcessCalls)
            assertEquals(eventsAfterFirst, reopenedEvents.history(chat.id))
            assertFalse(runner2.busy.value)

            // A distinct runKey on the same schedule succeeds.
            val nextRun = runner2.submit(req, "s1:2000")
            assertNotNull(nextRun)
            runner2.pendingConversations.first { it!!.isEmpty() }
            assertEquals(1, secondProcessCalls)
        } finally {
            second.close()
        }
    }

    @Test
    fun scheduledTasksRoundTripAndUpdateEnabledAcrossReopen() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversations = conversationPort(first.dao())
        val store = RoomScheduledTaskStore(first.dao())
        val chat = conversations.create("Morning briefing")
        val task = ScheduledTask(
            id = "sched-1",
            prompt = "Morning briefing",
            schedule = TaskSchedule.Once(1_800_000_000_000L, "Asia/Jakarta"),
            conversationId = chat.id,
            projectId = null,
            enabled = true,
            nextFireAtMillis = 1_800_000_000_000L,
            createdAt = 1_700_000_000_000L,
        )
        store.insert(task)
        assertEquals(task, store.get(task.id))
        assertEquals(listOf(task), store.observeAll().first())
        first.close()

        val second = open(file)
        try {
            val reopened = RoomScheduledTaskStore(second.dao())
            assertEquals(task, reopened.get(task.id))
            assertTrue(reopened.updateEnabled(task.id, enabled = false, nextFireAtMillis = null))
            assertEquals(
                task.copy(enabled = false, nextFireAtMillis = null),
                reopened.get(task.id),
            )
            assertTrue(reopened.delete(task.id))
            assertNull(reopened.get(task.id))
        } finally {
            second.close()
        }
    }

    @Test
    fun scheduledTasksDailyAndWeeklyRoundTripListEnabledAndUpdateScheduleAcrossReopen() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversations = conversationPort(first.dao())
        val store = RoomScheduledTaskStore(first.dao())
        val dailyChat = conversations.create("Daily digest")
        val weeklyChat = conversations.create("Weekly review")
        val disabledChat = conversations.create("Disabled once")

        val daily = ScheduledTask(
            id = "sched-daily",
            prompt = "Daily digest",
            schedule = TaskSchedule.Daily(hour = 8, minute = 30, zoneId = "Asia/Jakarta"),
            conversationId = dailyChat.id,
            projectId = null,
            enabled = true,
            nextFireAtMillis = 1_800_000_000_000L,
            createdAt = 1_700_000_000_000L,
        )
        val weekly = ScheduledTask(
            id = "sched-weekly",
            prompt = "Weekly review",
            schedule = TaskSchedule.Weekly(
                days = setOf(ScheduleDayOfWeek.MONDAY, ScheduleDayOfWeek.THURSDAY),
                hour = 19,
                minute = 0,
                zoneId = "America/New_York",
            ),
            conversationId = weeklyChat.id,
            projectId = null,
            enabled = true,
            nextFireAtMillis = 1_800_100_000_000L,
            createdAt = 1_700_000_001_000L,
        )
        val disabled = ScheduledTask(
            id = "sched-disabled",
            prompt = "Disabled once",
            schedule = TaskSchedule.Once(1_799_000_000_000L, "UTC"),
            conversationId = disabledChat.id,
            projectId = null,
            enabled = false,
            nextFireAtMillis = null,
            createdAt = 1_700_000_002_000L,
        )
        store.insert(weekly)
        store.insert(daily)
        store.insert(disabled)

        assertEquals(listOf(daily, weekly), store.listEnabled())

        val shiftedDaily = TaskSchedule.Daily(hour = 8, minute = 30, zoneId = "Asia/Tokyo")
        assertTrue(store.updateSchedule(daily.id, shiftedDaily, nextFireAtMillis = 1_799_992_800_000L))
        assertFalse(store.updateSchedule("missing-id", shiftedDaily, nextFireAtMillis = 1_799_992_800_000L))
        first.close()

        val second = open(file)
        try {
            val reopened = RoomScheduledTaskStore(second.dao())
            assertEquals(
                daily.copy(schedule = shiftedDaily, nextFireAtMillis = 1_799_992_800_000L),
                reopened.get(daily.id),
            )
            assertEquals(weekly, reopened.get(weekly.id))
            assertEquals(
                listOf(daily.copy(schedule = shiftedDaily, nextFireAtMillis = 1_799_992_800_000L), weekly),
                reopened.listEnabled(),
            )
        } finally {
            second.close()
        }
    }

    @Test
    fun deletingAConversationReferencedByAScheduledTaskIsBlockedWithoutTouchingBlobsOrRowsUntilScheduleIsRemoved() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val conversations = conversationPort(db.dao())
            val events = repository(db.dao())
            val store = RoomScheduledTaskStore(db.dao())
            val chat = conversations.create("Scheduled briefing")
            val message = TaskEvent.UserMessage("e1", "t1", 10L, Origin.Scheduled("sched-guard"), "Scheduled briefing")
            assertTrue(events.createTask("t1", TaskRequest(Origin.Scheduled("sched-guard"), chat.id, "Scheduled briefing"), 10L, null))
            events.append(chat.id, message)
            // Seed a sentinel file under the conversation's blob directory to verify blobs are untouched when blocked.
            val blobDir = File(
                blobRoot,
                Base64.getUrlEncoder().withoutPadding().encodeToString(chat.id.encodeToByteArray()),
            ).apply { mkdirs() }
            val sentinelBlob = File(blobDir, "sentinel-blob").apply { writeText("preserved") }
            store.insert(
                ScheduledTask(
                    id = "sched-guard",
                    prompt = "Scheduled briefing",
                    schedule = TaskSchedule.Once(1_800_000_000_000L, "UTC"),
                    conversationId = chat.id,
                    projectId = null,
                    enabled = true,
                    nextFireAtMillis = 1_800_000_000_000L,
                    createdAt = 10L,
                ),
            )

            assertFalse(conversations.delete(chat.id))
            assertEquals(listOf(chat.id), conversations.observeAll().first().map { it.id })
            assertEquals(listOf(message), events.history(chat.id))
            assertTrue(sentinelBlob.exists())
            assertEquals("preserved", sentinelBlob.readText())

            // Remove the schedule and sentinel file (on Windows, EventBlobStore directory fsync cannot run on NTFS),
            // then verify deletion succeeds once the schedule reference is gone.
            assertTrue(store.delete("sched-guard"))
            assertTrue(sentinelBlob.delete())
            assertTrue(blobDir.delete())
            assertTrue(conversations.delete(chat.id))
            assertEquals(emptyList(), conversations.observeAll().first())
            assertEquals(emptyList(), events.history(chat.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun scheduledTasksProjectTargetResolvesWorkspaceAndUpdateDetailsKeepsProjectImmutable() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversations = conversationPort(first.dao())
        val projects = projectPort(first.dao(), conversations)
        val events = repository(first.dao())
        val store = RoomScheduledTaskStore(first.dao())

        val projectA = assertNotNull(projects.create("Project A"))
        assertTrue(projects.saveInstructions(projectA.id, "Check project notes first."))
        val projectChat = conversations.create("Read notes", projectA.id)
        val plainChat = conversations.create("General reminder", null)
        assertEquals(ConversationWorkspace.Project(projectA.workspaceId, projectA.id), conversations.workspace(projectChat.id))
        assertEquals(ConversationWorkspace.Plain, conversations.workspace(plainChat.id))

        val projectSchedule = ScheduledTask(
            id = "sched-project",
            prompt = "Read notes",
            schedule = TaskSchedule.Once(1_800_000_000_000L, "UTC"),
            conversationId = projectChat.id,
            projectId = projectA.id,
            enabled = true,
            nextFireAtMillis = 1_800_000_000_000L,
            createdAt = 100L,
        )
        store.insert(projectSchedule)

        // Running the project schedule resolves Project A's workspace and instructions via AD-27.
        val capturedRequests = mutableListOf<LlmRequest>()
        val runner = TaskRunner(
            LlmPort { req ->
                capturedRequests += req
                flow { emit(LlmChunk.TextDelta("done")); emit(LlmChunk.Done()) }
            },
            events,
            backgroundScope,
            resolveWorkspace = conversations::workspace,
            instructionsForWorkspace = projects::instructionsForWorkspace,
        )
        runner.pendingConversations.first { it != null }
        val submittedTaskId = runner.submit(
            TaskRequest(Origin.Scheduled(projectSchedule.id), projectChat.id, projectSchedule.prompt),
            runKey = "${projectSchedule.id}:1800000000000",
        )
        assertNotNull(submittedTaskId)
        runner.pendingConversations.first { it!!.isEmpty() }
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "Check project notes first."),
                LlmMessage(Role.USER, "Read notes"),
            ),
            capturedRequests.single().messages.drop(1),
        )
        assertTrue(capturedRequests.single().messages.first().content.startsWith("You are Lumy"))

        // updateDetails updates prompt, schedule, enabled, and nextFireAtMillis without altering projectId/conversationId.
        val updatedSchedule = TaskSchedule.Daily(hour = 10, minute = 15, zoneId = "UTC")
        assertTrue(
            store.updateDetails(
                id = projectSchedule.id,
                prompt = "Read updated notes",
                schedule = updatedSchedule,
                enabled = false,
                nextFireAtMillis = null,
                allowShell = true,
            ),
        )
        assertFalse(
            store.updateDetails(
                id = "missing-schedule",
                prompt = "Nope",
                schedule = updatedSchedule,
                enabled = false,
                nextFireAtMillis = null,
                allowShell = true,
            ),
        )
        assertFalse(store.updateAllowShell("missing-schedule", true))
        // Missing or deleting projects reject member chat creation (ProjectUnavailable boundary).
        assertFailsWith<IllegalStateException> { conversations.create("Ghost", "no-such-project") }
        val deletingProject = assertNotNull(projects.create("Deleting Project"))
        first.dao().markProjectDeleting(deletingProject.id)
        assertFailsWith<IllegalStateException> { conversations.create("Deleting", deletingProject.id) }
        first.close()

        val second = open(file)
        try {
            val reopenedStore = RoomScheduledTaskStore(second.dao())
            val reopenedConversations = conversationPort(second.dao())
            val cleanedSchedules = mutableListOf<String>()
            val reopenedProjects = projectPort(
                second.dao(),
                reopenedConversations,
                deleteProjectSchedules = { projectId ->
                    val tasks = reopenedStore.listForProject(projectId)
                    for (t in tasks) {
                        reopenedStore.updateEnabled(t.id, enabled = false, nextFireAtMillis = null)
                        cleanedSchedules += t.id
                    }
                    for (t in tasks) {
                        reopenedStore.delete(t.id)
                    }
                },
            )
            val persisted = assertNotNull(reopenedStore.get(projectSchedule.id))
            assertEquals(
                projectSchedule.copy(
                    prompt = "Read updated notes",
                    schedule = updatedSchedule,
                    enabled = false,
                    nextFireAtMillis = null,
                    allowShell = true,
                ),
                persisted,
            )
            // The shell permission changes alone, and nothing else of the row with it (AD-34).
            assertTrue(reopenedStore.updateAllowShell(projectSchedule.id, false))
            assertEquals(persisted.copy(allowShell = false), reopenedStore.get(projectSchedule.id))
            assertTrue(reopenedStore.delete(projectSchedule.id))
            reopenedStore.insert(persisted)
            assertEquals(persisted, reopenedStore.get(projectSchedule.id))
            assertEquals(projectA.id, persisted.projectId)
            assertEquals(projectChat.id, persisted.conversationId)

            // Single-chat delete stays blocked while a schedule references that conversation,
            // while ProjectPort.delete cancels/deletes project schedules and removes the project + result chat.
            assertFalse(reopenedConversations.delete(projectChat.id))
            assertNotNull(reopenedConversations.workspace(projectChat.id))
            assertTrue(reopenedConversations.delete(plainChat.id))
            assertTrue(reopenedProjects.delete(projectA.id))
            assertEquals(listOf(projectSchedule.id), cleanedSchedules)
            assertNull(reopenedStore.get(projectSchedule.id))
            assertNull(reopenedConversations.workspace(projectChat.id))
            assertTrue(reopenedProjects.observeAll().first().none { it.id == projectA.id })
        } finally {
            second.close()
        }
    }

    @Test
    fun scheduledTasksProjectDeleteCancelsProjectASchedulesAndPreservesProjectB() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val dao = db.dao()
            val conversations = conversationPort(dao)
            val store = RoomScheduledTaskStore(dao)
            val events = repository(dao)
            val cancelledAlarms = mutableListOf<String>()
            val deletedWorkspaces = mutableListOf<String>()
            val projects = projectPort(
                dao,
                conversations,
                deleteWorkspace = { deletedWorkspaces += it },
                deleteProjectSchedules = { projectId ->
                    val tasks = store.listForProject(projectId)
                    for (t in tasks) {
                        store.updateEnabled(t.id, enabled = false, nextFireAtMillis = null)
                        cancelledAlarms += t.id
                    }
                    for (t in tasks) {
                        store.delete(t.id)
                    }
                },
            )

            val projectA = assertNotNull(projects.create("Project A"))
            val projectB = assertNotNull(projects.create("Project B"))
            val chatA1 = conversations.create("A once", projectA.id)
            val chatA2 = conversations.create("A daily", projectA.id)
            val chatB1 = conversations.create("B daily", projectB.id)

            val schedA1 = ScheduledTask(
                id = "sched-a-once",
                prompt = "A once",
                schedule = TaskSchedule.Once(1_800_000_000_000L, "UTC"),
                conversationId = chatA1.id,
                projectId = projectA.id,
                enabled = true,
                nextFireAtMillis = 1_800_000_000_000L,
                createdAt = 10L,
            )
            val schedA2 = ScheduledTask(
                id = "sched-a-daily",
                prompt = "A daily",
                schedule = TaskSchedule.Daily(9, 0, "UTC"),
                conversationId = chatA2.id,
                projectId = projectA.id,
                enabled = true,
                nextFireAtMillis = 1_800_010_000_000L,
                createdAt = 20L,
            )
            val schedB1 = ScheduledTask(
                id = "sched-b-daily",
                prompt = "B daily",
                schedule = TaskSchedule.Daily(10, 0, "UTC"),
                conversationId = chatB1.id,
                projectId = projectB.id,
                enabled = true,
                nextFireAtMillis = 1_800_020_000_000L,
                createdAt = 30L,
            )
            store.insert(schedA1)
            store.insert(schedA2)
            store.insert(schedB1)
            assertTrue(events.createTask("ta1", TaskRequest(Origin.Scheduled(schedA1.id), chatA1.id, "A once"), 10L, projectA.workspaceId))
            events.append(chatA1.id, TaskEvent.UserMessage("ea1", "ta1", 10L, Origin.Scheduled(schedA1.id), "A once"))
            assertTrue(events.createTask("tb1", TaskRequest(Origin.Scheduled(schedB1.id), chatB1.id, "B daily"), 30L, projectB.workspaceId))
            events.append(chatB1.id, TaskEvent.UserMessage("eb1", "tb1", 30L, Origin.Scheduled(schedB1.id), "B daily"))

            assertTrue(projects.delete(projectA.id))

            assertEquals(listOf(schedA1.id, schedA2.id), cancelledAlarms)
            assertEquals(listOf(projectA.workspaceId), deletedWorkspaces)
            assertNull(store.get(schedA1.id))
            assertNull(store.get(schedA2.id))
            assertEquals(listOf(schedB1), store.observeAll().first())
            assertEquals(emptyList(), events.history(chatA1.id))
            assertEquals(listOf(chatB1.id), conversations.observeAll().first().map { it.id })
            assertEquals(1, events.history(chatB1.id).size)
            assertEquals(listOf(projectB), projects.observeAll().first())
            // Single-chat delete of Project B's result chat remains blocked while its schedule exists.
            assertFalse(conversations.delete(chatB1.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun scheduledTasksProjectDeleteBlockedWhenScheduledRunIsActiveOrAwaitingApproval() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val dao = db.dao()
            val events = repository(dao)
            val store = RoomScheduledTaskStore(dao)
            val scopePort = conversationPort(dao)
            val gate = CompletableDeferred<Unit>()
            val tool = object : Tool {
                override val name = "web_fixture_egress"
                override val description = "Fixture egress"
                override val inputSchema = JsonObject(emptyMap())
                override fun assess(args: JsonObject) = RiskAssessment.EGRESS
                override fun describe(args: JsonObject) = UiText("card.fixture.egress")
                override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome("approved")
            }
            var requestCount = 0
            val runner = TaskRunner(
                LlmPort { sent ->
                    requestCount++
                    if (sent.messages.last().role == Role.TOOL) {
                        flow { emit(LlmChunk.TextDelta("done")); emit(LlmChunk.Done()) }
                    } else {
                        flow {
                            gate.await()
                            emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                            emit(LlmChunk.Done())
                        }
                    }
                },
                events,
                backgroundScope,
                tools = ToolRegistry(listOf(ToolProvider { listOf(tool) })),
                resolveWorkspace = scopePort::workspace,
                isScheduledRunActive = { scheduleId ->
                    val task = store.get(scheduleId)
                    task != null && task.enabled && (task.projectId?.let { dao.isProjectActive(it) } ?: true)
                },
            )
            runner.pendingConversations.first { it != null }
            val chats = conversationPort(
                dao,
                withLifecycle = runner::withConversationLifecycle,
                deleteWhenIdle = runner::deleteWhenIdle,
            )
            val cleanedProjects = mutableListOf<String>()
            val projects = projectPort(
                dao,
                chats,
                withLifecycle = runner::withConversationLifecycle,
                deleteProjectSchedules = { projectId ->
                    cleanedProjects += projectId
                    val tasks = store.listForProject(projectId)
                    for (t in tasks) store.updateEnabled(t.id, enabled = false, nextFireAtMillis = null)
                    for (t in tasks) store.delete(t.id)
                },
            )
            val projectA = assertNotNull(projects.create("Project A"))
            val resultChat = chats.create("Scheduled work", projectA.id)
            val schedule = ScheduledTask(
                id = "sched-busy",
                prompt = "Scheduled work",
                schedule = TaskSchedule.Daily(9, 0, "UTC"),
                conversationId = resultChat.id,
                projectId = projectA.id,
                enabled = true,
                nextFireAtMillis = 1_800_000_000_000L,
                createdAt = 10L,
            )
            store.insert(schedule)

            // Active scheduled run blocks project deletion without setting DELETING or touching schedule.
            assertNotNull(runner.submit(TaskRequest(Origin.Scheduled(schedule.id), resultChat.id, schedule.prompt), "${schedule.id}:1"))
            runner.active.first { it?.conversationId == resultChat.id }
            assertFalse(projects.delete(projectA.id))
            assertFalse(projects.observeAll().first().single().deleting)
            assertEquals(emptyList(), cleanedProjects)
            assertEquals(schedule, store.get(schedule.id))

            // Awaiting approval also blocks project deletion without setting DELETING or touching schedule.
            gate.complete(Unit)
            runner.pendingApprovals.first { it.isNotEmpty() }
            assertFalse(projects.delete(projectA.id))
            assertFalse(projects.observeAll().first().single().deleting)
            assertEquals(emptyList(), cleanedProjects)
            assertEquals(schedule, store.get(schedule.id))

            // Once approval resolves and run finishes, project deletion succeeds and cleans up schedule.
            val approval = runner.pendingApprovals.value.values.single().event.approval
            assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
            runner.pendingConversations.first { it!!.isEmpty() }

            assertTrue(projects.delete(projectA.id))
            assertEquals(listOf(projectA.id), cleanedProjects)
            assertNull(store.get(schedule.id))
            assertEquals(emptyList(), projects.observeAll().first())
            assertTrue(requestCount >= 2)
        } finally {
            db.close()
        }
    }

    @Test
    fun scheduledTasksProjectDeleteFailureInScheduleCleanupRetriesAcrossReopen() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val chats1 = conversationPort(first.dao())
        val store1 = RoomScheduledTaskStore(first.dao())
        val events1 = repository(first.dao())
        val workspacesDeleted1 = mutableListOf<String>()
        val projects1 = projectPort(
            first.dao(),
            chats1,
            deleteWorkspace = { workspacesDeleted1 += it },
            deleteProjectSchedules = { projectId ->
                val tasks = store1.listForProject(projectId)
                // Disable first schedule, then fail before cancelling/deleting the rest.
                store1.updateEnabled(tasks.first().id, enabled = false, nextFireAtMillis = null)
                error("Alarm cancel failed mid-cleanup")
            },
        )
        val projectA = assertNotNull(projects1.create("Project A"))
        val projectB = assertNotNull(projects1.create("Project B"))
        val chatA1 = chats1.create("A1", projectA.id)
        val chatA2 = chats1.create("A2", projectA.id)
        val chatB1 = chats1.create("B1", projectB.id)
        val schedA1 = ScheduledTask(
            id = "sched-a1",
            prompt = "A1",
            schedule = TaskSchedule.Once(1_800_000_000_000L, "UTC"),
            conversationId = chatA1.id,
            projectId = projectA.id,
            enabled = true,
            nextFireAtMillis = 1_800_000_000_000L,
            createdAt = 10L,
        )
        val schedA2 = ScheduledTask(
            id = "sched-a2",
            prompt = "A2",
            schedule = TaskSchedule.Daily(9, 0, "UTC"),
            conversationId = chatA2.id,
            projectId = projectA.id,
            enabled = true,
            nextFireAtMillis = 1_800_010_000_000L,
            createdAt = 20L,
        )
        val schedB1 = ScheduledTask(
            id = "sched-b1",
            prompt = "B1",
            schedule = TaskSchedule.Daily(10, 0, "UTC"),
            conversationId = chatB1.id,
            projectId = projectB.id,
            enabled = true,
            nextFireAtMillis = 1_800_020_000_000L,
            createdAt = 30L,
        )
        store1.insert(schedA1)
        store1.insert(schedA2)
        store1.insert(schedB1)
        assertTrue(events1.createTask("ta1", TaskRequest(Origin.Scheduled(schedA1.id), chatA1.id, "A1"), 10L, projectA.workspaceId))
        events1.append(chatA1.id, TaskEvent.UserMessage("ea1", "ta1", 10L, Origin.Scheduled(schedA1.id), "A1"))

        // First attempt fails during schedule cleanup: DELETING = 1 persists, conversations/workspace/project stay intact.
        assertFailsWith<IllegalStateException> { projects1.delete(projectA.id) }
        assertTrue(projects1.observeAll().first().single { it.id == projectA.id }.deleting)
        assertFalse(first.dao().isProjectActive(projectA.id))
        // UI observeAll() hides schedules of DELETING project immediately, while listForProject sees all remaining rows.
        assertEquals(listOf(schedB1), store1.observeAll().first())
        assertEquals(
            listOf(schedA1.copy(enabled = false, nextFireAtMillis = null), schedA2),
            store1.listForProject(projectA.id),
        )
        assertEquals(1, events1.history(chatA1.id).size)
        assertEquals(emptyList(), workspacesDeleted1)
        first.close()

        // Reopen DB and verify stale alarm admission is rejected while retry completes cleanup.
        val second = open(file)
        try {
            val dao2 = second.dao()
            val chats2 = conversationPort(dao2)
            val store2 = RoomScheduledTaskStore(dao2)
            val events2 = repository(dao2)
            var llmCalls = 0
            val runner2 = TaskRunner(
                LlmPort {
                    llmCalls++
                    flow { emit(LlmChunk.TextDelta("should not run")); emit(LlmChunk.Done()) }
                },
                events2,
                backgroundScope,
                resolveWorkspace = chats2::workspace,
                isScheduledRunActive = { scheduleId ->
                    val task = store2.get(scheduleId)
                    task != null && task.enabled && (task.projectId?.let { dao2.isProjectActive(it) } ?: true)
                },
            )
            runner2.pendingConversations.first { it != null }
            // Stale alarm firing for still-enabled schedA2 on DELETING Project A creates zero task/event.
            assertNull(runner2.submit(TaskRequest(Origin.Scheduled(schedA2.id), chatA2.id, "A2"), "${schedA2.id}:999"))
            assertEquals(0, llmCalls)
            assertEquals(emptyList(), events2.history(chatA2.id))

            val retriedCancelled = mutableListOf<String>()
            val retriedWorkspaces = mutableListOf<String>()
            val projects2 = projectPort(
                dao2,
                chats2,
                deleteWorkspace = { retriedWorkspaces += it },
                deleteProjectSchedules = { projectId ->
                    val tasks = store2.listForProject(projectId)
                    for (t in tasks) {
                        store2.updateEnabled(t.id, enabled = false, nextFireAtMillis = null)
                        retriedCancelled += t.id
                    }
                    for (t in tasks) {
                        store2.delete(t.id)
                    }
                },
            )

            assertTrue(projects2.delete(projectA.id))
            assertEquals(listOf(schedA1.id, schedA2.id), retriedCancelled)
            assertEquals(listOf(projectA.workspaceId), retriedWorkspaces)
            assertEquals(emptyList(), store2.listForProject(projectA.id))
            assertEquals(listOf(schedB1), store2.observeAll().first())
            assertEquals(emptyList(), events2.history(chatA1.id))
            assertEquals(listOf(chatB1.id), chats2.observeAll().first().map { it.id })
            assertEquals(listOf(projectB), projects2.observeAll().first())
            assertFalse(chats2.delete(chatB1.id))
        } finally {
            second.close()
        }
    }

    @Test
    fun unfinishedTasksDecodesPersistedOriginsAndNotifiesScheduledRecoveryAcrossRestart() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val conversations = conversationPort(first.dao())
        val events = repository(first.dao())
        val scheduledChat = conversations.create("Morning summary")
        val userChat = conversations.create("User chat")
        val corruptChat = conversations.create("Corrupt origin chat")

        val scheduledOrigin = Origin.Scheduled("sched-recover-1")
        assertTrue(
            events.createTask(
                "task-sched-flight",
                TaskRequest(scheduledOrigin, scheduledChat.id, "summarize"),
                1L,
                workspaceId = null,
            ),
        )
        events.append(scheduledChat.id, TaskEvent.UserMessage("u1", "task-sched-flight", 2L, scheduledOrigin, "summarize"))

        val awaitingCall = TaskEvent.RequestedToolCall(
            ToolCall("call-1", "shell_replace_file", "{}"),
            UiText("shell_replace_file"),
        )
        val awaitingOrigin = Origin.Scheduled("sched-recover-2")
        assertTrue(
            events.createTask(
                "task-sched-approval",
                TaskRequest(awaitingOrigin, scheduledChat.id, "replace file"),
                3L,
                workspaceId = null,
            ),
        )
        events.append(
            scheduledChat.id,
            TaskEvent.ApprovalRequested(
                "apr-ev-1",
                "task-sched-approval",
                4L,
                ToolApproval("apr-1", awaitingCall, RiskAssessment.DESTRUCTIVE, 43_200_004L),
            ),
        )

        assertTrue(
            events.createTask(
                "task-user",
                TaskRequest(Origin.User, userChat.id, "hi"),
                5L,
                workspaceId = null,
            ),
        )
        events.append(userChat.id, TaskEvent.TaskQueued("q-user", "task-user", 5L))

        // Seed a task row with unreadable origin JSON to confirm safe fallback to Origin.User.
        assertTrue(
            first.dao().insertTaskIfConversationExists(
                id = "task-corrupt-origin",
                conversationId = corruptChat.id,
                workspaceId = null,
                origin = "{not-valid-origin",
                createdAt = 6L,
                runKey = null,
            ) != -1L,
        )
        first.close()

        val second = open(file)
        try {
            val reopened = repository(second.dao())
            val unfinished = reopened.unfinishedTasks().associateBy { it.taskId }
            assertEquals(
                mapOf(
                    "task-sched-flight" to UnfinishedTask("task-sched-flight", scheduledChat.id, scheduledOrigin),
                    "task-sched-approval" to UnfinishedTask("task-sched-approval", scheduledChat.id, awaitingOrigin),
                    "task-user" to UnfinishedTask("task-user", userChat.id, Origin.User),
                    "task-corrupt-origin" to UnfinishedTask("task-corrupt-origin", corruptChat.id, Origin.User),
                ),
                unfinished,
            )

            val recoveredCompletions = mutableListOf<CompletedTask>()
            val runner = TaskRunner(
                LlmPort { emptyFlow() },
                reopened,
                backgroundScope,
                resolveWorkspace = conversationPort(second.dao())::workspace,
                onTaskCompleted = { recoveredCompletions += it },
            )
            runner.pendingConversations.first { it != null }

            assertTrue(reopened.unfinishedTasks().isEmpty())
            val byTask = recoveredCompletions.associateBy { it.taskId }
            assertEquals(
                CompletedTask("task-sched-flight", scheduledChat.id, scheduledOrigin, null, FailureReason.INTERRUPTED),
                byTask["task-sched-flight"],
            )
            // Its card expired long ago (AD-22): that is decided from the log alone, so it no longer ends as interrupted.
            assertEquals(
                CompletedTask("task-sched-approval", scheduledChat.id, awaitingOrigin, null, FailureReason.APPROVAL_EXPIRED),
                byTask["task-sched-approval"],
            )
            assertEquals(
                CompletedTask("task-user", userChat.id, Origin.User, null, FailureReason.INTERRUPTED),
                byTask["task-user"],
            )
            assertEquals(
                CompletedTask("task-corrupt-origin", corruptChat.id, Origin.User, null, FailureReason.INTERRUPTED),
                byTask["task-corrupt-origin"],
            )
        } finally {
            second.close()
        }
    }

    private fun openDurable(file: File): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(file.path) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .withDurableCommits()
            .build()

    // AD-22: a committed approval answer must be on disk before the call it allows runs.
    @Test
    fun commitsAreFullySyncedAndADatabaseOpenedInWalModeOpensWithItsDataIntact() = runTest {
        val file = folder.newFile("lumynoid.db")
        val wal = open(file)
        val chat = conversationPort(wal.dao()).create("Kept")
        repository(wal.dao()).append(chat.id, TaskEvent.TaskQueued("q", "t", 1L))
        wal.close()

        val durable = openDurable(file)
        try {
            // The connection that writes: a read of the pragma through the same connection pool as the DAO's writes.
            val synchronous = durable.useWriterConnection { connection ->
                connection.usePrepared("PRAGMA synchronous") { it.step(); it.getLong(0) }
            }
            assertEquals(2L, synchronous)
            assertEquals(listOf("Kept"), conversationPort(durable.dao()).observeAll().first().map { it.title })
        } finally {
            durable.close()
        }
    }

    @Test
    fun theTaskRowKeepsItsLimitAndKindAndWorkspaceAndModelAcrossARestart() = runTest {
        val model = ModelRef("p1", "m1")
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val chat = conversationPort(first.dao()).create("Chat")
        val events = repository(first.dao())
        assertTrue(events.createTask("conversation", TaskRequest(Origin.User, chat.id, "a"), 1L, "ws-1", 256, TaskKind.CONVERSATION, model))
        assertTrue(events.createTask("install", TaskRequest(Origin.User, chat.id, ""), 2L, null, 0, TaskKind.SKILL_INSTALL))
        // A task row of the version before: nothing stored.
        assertTrue(events.createTask("old", TaskRequest(Origin.User, chat.id, "c"), 3L, null))
        first.close()

        val second = open(file)
        try {
            assertEquals(
                mapOf(
                    "conversation" to UnfinishedTask("conversation", chat.id, Origin.User, "ws-1", 256, TaskKind.CONVERSATION, model),
                    "install" to UnfinishedTask("install", chat.id, Origin.User, null, 0, TaskKind.SKILL_INSTALL),
                    "old" to UnfinishedTask("old", chat.id, Origin.User, null, null, null),
                ),
                repository(second.dao()).unfinishedTasks().associateBy { it.taskId },
            )
        } finally {
            second.close()
        }
    }

    // AD-22 on a real file: the card comes back after the database is closed and opened again, the call runs once, and a third
    // start finds nothing to restore.
    @Test
    fun aWaitingApprovalSurvivesARestartOfTheDatabaseAndTheCallRunsOnce() = runTest {
        val file = folder.newFile("lumynoid.db")
        val ran = mutableListOf<String>()
        val shell = object : Tool {
            override val name = "shell_exec"
            override val description = "Run a command"
            override val inputSchema = buildJsonObject { put("type", "object") }
            override val workspaceNeed = WorkspaceNeed.ANY
            override fun assess(args: JsonObject) = RiskAssessment.DESTRUCTIVE
            override fun describe(args: JsonObject) =
                UiText("card.shell", mapOf("command" to JsonPrimitive(args["command"]?.jsonPrimitive?.content.orEmpty())))
            override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
                ran += args["command"]?.jsonPrimitive?.content.orEmpty()
                return ToolOutcome("ran", succeeded = true)
            }
        }
        val llm = LlmPort { sent ->
            if (sent.messages.any { it.role == Role.TOOL }) {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, "shell_exec", """{"command":"ls"}"""), LlmChunk.Done())
            }
        }
        fun runner(db: LumynoidDatabase, scope: CoroutineScope) = TaskRunner(
            llm, repository(db.dao()), scope,
            tools = ToolRegistry(listOf(ToolProvider { listOf(shell) })),
            resolveWorkspace = conversationPort(db.dao())::workspace,
        )

        val first = open(file)
        val chat = conversationPort(first.dao()).create("Chat")
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val firstRunner = runner(first, firstScope)
        val taskId = firstRunner.submit(TaskRequest(Origin.User, chat.id, "list it"))
        val card = firstRunner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        firstScope.coroutineContext.job.cancelAndJoin()
        first.close()

        val second = open(file)
        val secondScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        try {
            val secondRunner = runner(second, secondScope)
            secondRunner.awaitRecovery()
            assertEquals(card.event, secondRunner.pendingApprovals.value.values.single().event)
            assertEquals(setOf(chat.id), secondRunner.pendingConversations.value)
            assertTrue(ran.isEmpty())
            assertTrue(secondRunner.resolve(card.event.approval.id, ApprovalDecision.APPROVE))
            secondRunner.pendingConversations.first { it != null && it.isEmpty() }
            assertEquals(listOf("ls"), ran)
        } finally {
            secondScope.coroutineContext.job.cancelAndJoin()
            second.close()
        }

        val third = open(file)
        val thirdScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        try {
            val thirdRunner = runner(third, thirdScope)
            thirdRunner.awaitRecovery()
            assertTrue(thirdRunner.pendingApprovals.value.isEmpty())
            assertEquals(emptySet(), thirdRunner.pendingConversations.value)
            val log = repository(third.dao()).history(chat.id).filter { it.taskId == taskId }
            assertEquals(1, log.filterIsInstance<TaskEvent.ToolResult>().size)
            assertEquals(1, log.filterIsInstance<TaskEvent.ApprovalResolved>().size)
            assertIs<TaskEvent.TaskFinished>(log.last())
            assertEquals(listOf("ls"), ran)
        } finally {
            thirdScope.coroutineContext.job.cancelAndJoin()
            third.close()
        }
    }

    @Test
    fun scheduledTasksPropagateVerifiedProjectIdIntoToolContextAndHideScheduleToolsOnScheduledRun() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val conversations = conversationPort(db.dao())
            val projects = projectPort(db.dao(), conversations)
            val events = repository(db.dao())

            val projectA = assertNotNull(projects.create("Project A"))
            assertTrue(projects.saveInstructions(projectA.id, "Use Project A conventions."))
            val projectChat = conversations.create("Project chat", projectA.id)
            val plainChat = conversations.create("Plain chat", null)

            assertEquals(ConversationWorkspace.Project(projectA.workspaceId, projectA.id), conversations.workspace(projectChat.id))
            assertEquals(ConversationWorkspace.Plain, conversations.workspace(plainChat.id))

            val capturedContexts = mutableListOf<ToolContext>()
            val scheduleProbeTool = object : Tool {
                override val name = "schedule_list"
                override val description = "List schedules"
                override val inputSchema = buildJsonObject { put("type", "object") }
                override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
                override fun describe(args: JsonObject) = UiText("card.schedule.list")
                override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
                    capturedContexts += context
                    return ToolOutcome("[]", succeeded = true)
                }
            }
            val workspaceProbeTool = object : Tool {
                override val name = "shell_read_file"
                // As in :userland since 6.17: a plain chat's scratch workspace meets this need too.
                override val workspaceNeed = WorkspaceNeed.ANY
                override val description = "Read file"
                override val inputSchema = buildJsonObject { put("type", "object") }
                override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
                override fun describe(args: JsonObject) = UiText("shell_read_file")
                override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
                    capturedContexts += context
                    return ToolOutcome("ok", succeeded = true)
                }
            }

            val capturedRequests = mutableListOf<LlmRequest>()
            var turn = 0
            val runner = TaskRunner(
                LlmPort { req ->
                    capturedRequests += req
                    val current = turn++
                    flow {
                        when (current) {
                            0, 2 -> {
                                emit(LlmChunk.ToolCallDelta(0, nameFragment = "schedule_list", argumentsFragment = "{}"))
                                emit(LlmChunk.Done())
                            }
                            4 -> {
                                emit(LlmChunk.ToolCallDelta(0, nameFragment = "shell_read_file", argumentsFragment = "{}"))
                                emit(LlmChunk.Done())
                            }
                            else -> {
                                emit(LlmChunk.TextDelta("done"))
                                emit(LlmChunk.Done())
                            }
                        }
                    }
                },
                events,
                backgroundScope,
                tools = ToolRegistry(listOf(ToolProvider { listOf(scheduleProbeTool, workspaceProbeTool) })),
                resolveWorkspace = conversations::workspace,
                instructionsForWorkspace = projects::instructionsForWorkspace,
            )
            runner.pendingConversations.first { it != null }

            // User turn in Project A chat propagates verified projectId & workspaceId to ToolContext.
            val projTask = runner.submit(TaskRequest(Origin.User, projectChat.id, "list project schedules"))
            runner.pendingConversations.first { it!!.isEmpty() }
            assertEquals(
                ToolContext(projTask, projectChat.id, WorkspaceScope.Project(projectA.workspaceId, projectA.id)),
                capturedContexts[0],
            )
            assertEquals(setOf("schedule_list", "shell_read_file"), capturedRequests[0].tools.map { it.name }.toSet())

            // User turn in plain chat works in its own scratch: null projectId & null workspaceId, and the workspace tool too.
            val plainTask = runner.submit(TaskRequest(Origin.User, plainChat.id, "list plain schedules"))
            runner.pendingConversations.first { it!!.isEmpty() }
            assertEquals(
                ToolContext(plainTask, plainChat.id, WorkspaceScope.ChatScratch(plainChat.id)),
                capturedContexts[1],
            )
            assertNull(capturedContexts[1].projectId)
            assertNull(capturedContexts[1].workspaceId)
            assertEquals(setOf("schedule_list", "shell_read_file"), capturedRequests[2].tools.map { it.name }.toSet())

            // Scheduled turn in Project A chat resolves Project A's workspace/instructions and excludes schedule_*.
            val scheduledTask = runner.submit(
                TaskRequest(Origin.Scheduled("sched-a"), projectChat.id, "scheduled project check"),
                runKey = "sched-a:1800000000000",
            )
            assertNotNull(scheduledTask)
            runner.pendingConversations.first { it!!.isEmpty() }
            assertEquals(setOf("schedule_report", "shell_read_file"), capturedRequests[4].tools.map { it.name }.toSet())
            assertEquals(
                ToolContext(scheduledTask, projectChat.id, WorkspaceScope.Project(projectA.workspaceId, projectA.id)),
                capturedContexts[2],
            )
            // The app's base prompt comes first, then the project's instructions.
            assertEquals("Use Project A conventions.", capturedRequests[4].messages[1].content)
        } finally {
            db.close()
        }
    }

    @Test
    fun scheduledTasksProjectDeleteRefusesWithoutScheduleCleanupCallbackInsteadOfWedgingDeleting() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        try {
            val dao = db.dao()
            val conversations = conversationPort(dao)
            val store = RoomScheduledTaskStore(dao)
            val projectsWithoutScheduler = projectPort(dao, conversations, deleteProjectSchedules = null)
            val projectA = assertNotNull(projectsWithoutScheduler.create("Project A"))
            val chatA = conversations.create("Scheduled chat", projectA.id)
            store.insert(
                ScheduledTask(
                    id = "sched-unwired",
                    prompt = "Run report",
                    schedule = TaskSchedule.Daily(9, 0, "UTC"),
                    conversationId = chatA.id,
                    projectId = projectA.id,
                    enabled = true,
                    nextFireAtMillis = 1_800_000_000_000L,
                    createdAt = 10L,
                ),
            )

            assertFalse(projectsWithoutScheduler.delete(projectA.id))
            assertTrue(dao.isProjectActive(projectA.id))
            assertFalse(projectsWithoutScheduler.observeAll().first().single().deleting)
            assertNotNull(store.get("sched-unwired"))
            assertNotNull(conversations.workspace(chatA.id))
        } finally {
            db.close()
        }
    }
}
