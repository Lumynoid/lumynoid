package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HOURS_12 = 12 * 60 * 60 * 1_000L
private const val CONVERSATION = "conv-1"

private class RestartRow(
    val conversationId: String,
    val origin: Origin,
    val workspaceId: String?,
    val maxLlmCalls: Int?,
    val kind: TaskKind?,
    val model: ModelRef? = null,
)

/** A log that keeps what a phone keeps: JSON events and the task rows, across any number of runners (AD-4, AD-19). */
private class RestartLog : EventRepository {
    val rows = linkedMapOf<String, RestartRow>()
    private val log = MutableStateFlow<List<Pair<String, String>>>(emptyList())

    /** A dead process writes nothing: what its coroutines do while they are cancelled never reaches the log. */
    var frozen = false

    /** False writes rows like the ones of the version before the limit and kind were stored. */
    var storesRowDetails = true

    val size get() = log.value.size

    override suspend fun createTask(
        taskId: String,
        request: TaskRequest,
        at: Long,
        workspaceId: String?,
        maxLlmCalls: Int?,
        kind: TaskKind?,
        model: ModelRef?,
    ): Boolean {
        rows[taskId] = RestartRow(
            request.conversationId, request.origin, workspaceId,
            maxLlmCalls.takeIf { storesRowDetails }, kind.takeIf { storesRowDetails }, model,
        )
        return true
    }

    override suspend fun append(conversationId: String, event: TaskEvent) {
        check(rows[event.taskId]?.conversationId == conversationId) { "No task row for ${event.taskId}" }
        if (frozen) return
        log.value += conversationId to TaskEventJson.encode(event)
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> = log.map { read(it, conversationId) }

    override suspend fun history(conversationId: String): List<TaskEvent> = read(log.value, conversationId)

    override suspend fun unfinishedTasks(): List<UnfinishedTask> = rows.mapNotNull { (taskId, row) ->
        val last = of(taskId).lastOrNull()
        if (last != null && !last.needsRecovery) {
            null
        } else {
            UnfinishedTask(taskId, row.conversationId, row.origin, row.workspaceId, row.maxLlmCalls, row.kind, row.model)
        }
    }

    fun of(taskId: String): List<TaskEvent> = read(log.value, rows.getValue(taskId).conversationId).filter { it.taskId == taskId }

    inline fun <reified T : TaskEvent> all(taskId: String): List<T> = of(taskId).filterIsInstance<T>()

    /** A task of an earlier run, with the events it left. */
    fun seed(
        taskId: String,
        vararg events: TaskEvent,
        conversationId: String = CONVERSATION,
        origin: Origin = Origin.User,
        workspaceId: String? = "ws-1",
        maxLlmCalls: Int? = 8,
        kind: TaskKind? = TaskKind.CONVERSATION,
    ) {
        rows[taskId] = RestartRow(conversationId, origin, workspaceId, maxLlmCalls, kind)
        log.value += events.map { conversationId to TaskEventJson.encode(it) }
    }

    private fun read(all: List<Pair<String, String>>, conversationId: String) =
        all.mapNotNull { (id, json) -> if (id == conversationId) TaskEventJson.decode(json) else null }
}

/** A tool whose card shows its command, so a changed command is a changed card. */
private class RestartExec(
    override val name: String,
    private val ran: MutableList<String>,
    var risk: RiskAssessment = RiskAssessment.DESTRUCTIVE,
    var cardKey: String = "card.exec",
    var changedAtRun: Boolean = false,
    var gate: CompletableDeferred<Unit>? = null,
) : Tool {
    override val description = "Run a command"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.ANY
    override fun assess(args: JsonObject) = risk
    override fun describe(args: JsonObject) =
        UiText(cardKey, mapOf("command" to JsonPrimitive(args["command"]?.jsonPrimitive?.content.orEmpty())))

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        if (changedAtRun) throw FallbackDestinationChangedException()
        val command = args["command"]?.jsonPrimitive?.content.orEmpty()
        ran += "$name:$command"
        gate?.await()
        return ToolOutcome("ran $command", succeeded = true)
    }
}

private class RestartSearchStep(
    val endpoint: String,
    private val succeeded: Boolean,
    private val ran: MutableList<String>,
) : SearchAttemptTool {
    override val name = "web_search"
    override val description = "Fixture web search"
    override val inputSchema = JsonObject(emptyMap())
    override fun assess(args: JsonObject) = RiskAssessment.EGRESS
    override fun describe(args: JsonObject) = UiText(
        "card.search", mapOf("destination" to JsonPrimitive(endpoint), "query" to args.getValue("query").jsonPrimitive),
    )
    override suspend fun execute(args: JsonObject, context: ToolContext) = executeApproved(args) {}
    override suspend fun executeApproved(args: JsonObject, requireApproval: () -> Unit): ToolOutcome {
        requireApproval()
        ran += endpoint
        return ToolOutcome(if (succeeded) "final results" else "technical failure", target = endpoint, succeeded = succeeded)
    }
}

private class RestartSearchRoute(primary: SearchAttemptTool, private vararg val backups: SearchAttemptTool) :
    SearchAttemptTool by primary, FallbackTool {
    override fun fallbackAttempt(slot: Int): SearchAttemptTool? = backups.getOrNull(slot)
}

private class RestartPeek(private val ran: MutableList<String>) : Tool {
    override val name = "web_peek"
    override val description = "Look something up"
    override val inputSchema = JsonObject(emptyMap())
    override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
    override fun describe(args: JsonObject) = UiText("card.peek")
    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        ran += "peek"
        return ToolOutcome("peeked", succeeded = true)
    }
}

/**
 * One phone: a log that outlives every runner, a model that follows a script, and a [start] that kills the previous process
 * and builds a fresh runner, as a force stop or a restart does (AD-22).
 */
private class RestartPhone(private val test: TestScope) {
    val log = RestartLog()
    val ran = mutableListOf<String>()
    val requests = mutableListOf<LlmRequest>()
    val completed = mutableListOf<CompletedTask>()
    var tools: List<Tool> = listOf(RestartPeek(ran), RestartExec("shell_exec", ran))
    var script: List<List<Pair<String, String>>> = emptyList()
    var wall = 1_000_000_000L
    var limit = 8
    var rules: ProjectRulePort? = null
    var attachments: AttachmentPort? = null
    var blobs: AttachmentBlobPort? = null
    var memory: ProjectMemoryPort? = null
    val schedules = FakeSchedules()

    /** From this many requests on, the model's reply is a malformed tool call. */
    var malformedFrom = Int.MAX_VALUE
    val limitsSeen = mutableListOf<Map<ModelRef, Int>>()

    /** The model picked per chat, and the model each request was for. */
    val picks = mutableMapOf<String, ModelRef>()
    val targets = mutableListOf<ModelRef?>()
    val workspaces = mutableMapOf<String, ConversationWorkspace>(CONVERSATION to ConversationWorkspace.Project("ws-1", "proj-1"))
    private var job: Job? = null
    private var starts = 0

    fun kill() {
        log.frozen = true
        job?.cancel()
        job = null
        test.testScheduler.runCurrent()
    }

    fun start(): TaskRunner {
        kill()
        log.frozen = false
        val own = Job()
        job = own
        val prefix = "r${++starts}"
        var next = 0
        return TaskRunner(
            object : LlmPort {
                override fun stream(request: LlmRequest): Flow<LlmChunk> {
                    requests += request
                    return reply(request)
                }

                override fun stream(request: ContextRequest): Flow<LlmChunk> {
                    limitsSeen += request.taskLimits
                    targets += request.target
                    return request.fit()?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
                }
            },
            log,
            CoroutineScope(StandardTestDispatcher(test.testScheduler) + own),
            clock = Clock { wall + test.testScheduler.currentTime },
            ids = IdGenerator { "$prefix-${next++}" },
            tools = ToolRegistry(listOf(ToolProvider { tools })),
            elapsedMillis = { test.testScheduler.currentTime },
            maxLlmCalls = { limit },
            resolveWorkspace = { workspaces[it] },
            onTaskCompleted = { completed += it },
            projectRules = rules,
            attachmentPort = attachments,
            attachmentBlobs = blobs,
            projectMemory = memory,
            storedSchedule = schedules::get,
            conversationModel = { picks[it] },
        )
    }

    private fun reply(sent: LlmRequest): Flow<LlmChunk> {
        val rounds = sent.messages.count { it.role == Role.ASSISTANT && it.toolCalls.isNotEmpty() }
        if (requests.size > malformedFrom) return flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
        if (sent.requireCompleteText || sent.toolChoice == ToolChoice.NONE || rounds >= script.size) {
            return flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        }
        val chunks = script[rounds].mapIndexed { index, (name, args) -> LlmChunk.ToolCallDelta(index, name, args) }
        return flowOf(*chunks.toTypedArray(), LlmChunk.Done())
    }

    /** The command lines the tools ran, in order. */
    fun commands() = ran.filter { it.startsWith("shell_exec:") }.map { it.removePrefix("shell_exec:") }

    companion object {
        fun exec(command: String) = "shell_exec" to """{"command":"$command"}"""
        val peek = "web_peek" to """{"q":"one"}"""
    }
}

private fun TaskRunner.card(): PendingApproval = pendingApprovals.value.values.single()

@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalRestoreTest {
    private val request = TaskRequest(Origin.User, CONVERSATION, "hello")

    private fun events(
        taskId: String,
        vararg more: TaskEvent,
        calls: List<ToolCall> = listOf(ToolCall("c1", "shell_exec", """{"command":"ls"}""")),
        asked: Int = 0,
        expiresAt: Long = 1_000_000_000L + HOURS_12,
        withRequest: Boolean = true,
        origin: Origin = Origin.User,
        files: List<Attachment> = emptyList(),
    ): Array<TaskEvent> {
        val requested = calls.map {
            TaskEvent.RequestedToolCall(it, UiText("card.exec", mapOf("command" to JsonPrimitive("ls"))))
        }
        val approval = ToolApproval("ap-$taskId", requested[asked], RiskAssessment.DESTRUCTIVE, expiresAt)
        return buildList {
            add(TaskEvent.TaskQueued("q-$taskId", taskId, 1L))
            add(TaskEvent.UserMessage("u-$taskId", taskId, 2L, origin, "hello", attachments = files))
            if (withRequest) add(TaskEvent.ToolCallRequested("tr-$taskId", taskId, 3L, "", requested))
            addAll(more)
            add(TaskEvent.ApprovalRequested("ar-$taskId", taskId, 4L, approval))
        }.toTypedArray()
    }

    private fun TestScope.interruptedWithoutAnyWork(phone: RestartPhone, taskId: String) {
        assertEquals(
            FailureReason.INTERRUPTED,
            assertIs<TaskEvent.TaskFailed>(phone.log.of(taskId).last()).reason,
        )
        assertTrue(phone.requests.isEmpty())
        assertTrue(phone.ran.isEmpty())
    }

    // A message's files were placed when it was accepted; a restart reads them from the stored message and moves nothing (AD-22, AD-33).
    @Test
    fun aRestoredApprovalPlacesNothingAndLaterRequestsStillNameTheFiles() = runTest {
        val port = object : AttachmentPort {
            var calls = 0
            override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): AttachmentPlacement {
                calls++
                return AttachmentPlacement.Placed(emptyList())
            }

            override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) { calls++ }
        }
        val phone = RestartPhone(this).apply { attachments = port }
        phone.log.seed("t1", *events("t1", files = listOf(Attachment("attachments/data.csv", "text/csv", 10))))
        val runner = phone.start()
        runCurrent()
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(0, port.calls)
        val user = phone.requests.last().messages.last { it.role == Role.USER }.content
        assertTrue("- attachments/data.csv (text/csv, 10 bytes)" in user, user)
    }

    // The picture is read from its stored copy when the card is rebuilt, so the model sees it in the next request (AD-22, AD-33).
    @Test
    fun aRestoredApprovalStillCarriesThePicturesOfItsMessage() = runTest {
        val image = AttachmentImage("blob-1", "sha-1", 3, 56, 28)
        val store = object : AttachmentBlobPort {
            val reads = mutableListOf<String>()
            override suspend fun put(conversationId: String, image: StagedImage): AttachmentImage = error("nothing is stored on a restart")
            override suspend fun read(conversationId: String, image: AttachmentImage): ByteArray? {
                reads += image.blobId
                return byteArrayOf(1, 2, 3)
            }
            override suspend fun discard(conversationId: String, image: AttachmentImage) = error("nothing is discarded on a restart")
        }
        val phone = RestartPhone(this).apply { blobs = store }
        phone.log.seed("t1", *events("t1", files = listOf(Attachment("attachments/photo.jpg", "image/jpeg", 1_000, image))))
        val runner = phone.start()
        runCurrent()
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        val user = phone.requests.last().messages.last { it.role == Role.USER }
        assertEquals(listOf(listOf<Byte>(1, 2, 3)), user.images.map { it.data.toList() })
        assertTrue("- attachments/photo.jpg (image/jpeg, 1000 bytes)" in user.content, user.content)
        assertEquals(listOf("blob-1"), store.reads.distinct())
    }

    // A pick made while the card waits applies from the next message, also when the app restarts in between (AD-22).
    @Test
    fun aRestoredApprovalGoesOnWithTheModelItsMessageWasSentWith() = runTest {
        for (admitted in listOf(ModelRef("p1", "m1"), null)) {
            val changed = ModelRef("p2", "m2")
            val phone = RestartPhone(this).apply { script = listOf(listOf(RestartPhone.exec("ls"))) }
            if (admitted != null) phone.picks[CONVERSATION] = admitted
            phone.start().submit(request)
            runCurrent()

            phone.picks[CONVERSATION] = changed
            val runner = phone.start()
            runCurrent()
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
            runCurrent()
            assertEquals(listOf(admitted, admitted), phone.targets)

            runner.submit(request)
            runCurrent()
            assertEquals(changed, phone.targets.last())
            phone.kill()
        }
    }

    // The same card, the same choices; the call runs once, then the rest of its reply, then the model goes on (AD-22).
    @Test
    fun aRestoredCardIsAnsweredLikeALiveOneAndTheRequestToTheModelIsTheSame() = runTest {
        val script = listOf(listOf(RestartPhone.peek, RestartPhone.exec("ls"), RestartPhone.exec("pwd")))
        val live = RestartPhone(this).apply { this.script = script }
        val liveRunner = live.start()
        liveRunner.submit(request)
        runCurrent()
        repeat(2) {
            assertTrue(liveRunner.resolve(liveRunner.card().event.approval.id, ApprovalDecision.APPROVE))
            runCurrent()
        }

        val phone = RestartPhone(this).apply { this.script = script }
        val taskId = phone.start().submit(request)
        runCurrent()
        val before = phone.requests.size
        val firstCard = phone.log.all<TaskEvent.ApprovalRequested>(taskId).single()
        phone.kill()

        val second = phone.start()
        assertNull(second.pendingConversations.value)
        runCurrent()
        // The same event, the same choices, the same conversation; nothing was written and nothing was sent.
        val restored = second.card()
        assertEquals(firstCard, restored.event)
        assertEquals(firstCard.offered, restored.event.offered)
        assertEquals(setOf(CONVERSATION), second.pendingConversations.value)
        assertEquals(listOf(firstCard.id), second.pendingApprovals.value.keys.toList())
        assertEquals(1, phone.log.all<TaskEvent.ApprovalRequested>(taskId).size)
        assertEquals(before, phone.requests.size)
        assertTrue(phone.commands().isEmpty())
        assertFalse(second.busy.value)

        assertTrue(second.resolve(firstCard.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("ls"), phone.commands())
        // The next card of the reply asks again; the phone dies once more, and the card comes back again.
        val secondCard = second.card().event
        assertTrue(secondCard.id != firstCard.id)
        phone.kill()
        val third = phone.start()
        runCurrent()
        assertEquals(secondCard, third.card().event)
        assertTrue(third.resolve(secondCard.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(listOf("ls", "pwd"), phone.commands())
        assertEquals(listOf("peek"), phone.ran.filter { it == "peek" })
        assertEquals(3, phone.log.all<TaskEvent.ToolResult>(taskId).size)
        assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
        assertEquals(live.requests.last().messages, phone.requests.last().messages)
        assertEquals(live.requests.size, phone.requests.size)

        // A fourth start has nothing left to restore and writes nothing.
        val size = phone.log.size
        val fourth = phone.start()
        runCurrent()
        assertTrue(fourth.pendingApprovals.value.isEmpty())
        assertEquals(emptySet(), fourth.pendingConversations.value)
        assertEquals(size, phone.log.size)
    }

    @Test
    fun aRestoredCardReadsTheNotesAgainSoAnUpdateAfterItUsesTheFileAsItIsNow() = runTest {
        val notes = FakeProjectMemory().apply { put("proj-1", MemoryFile.MEMORY, "v0") }
        val update = "memory_update" to """{"file":"MEMORY.md","content":"new"}"""
        val phone = RestartPhone(this).apply {
            script = listOf(listOf(RestartPhone.exec("ls"), update))
            memory = notes
        }
        val taskId = phone.start().submit(request)
        runCurrent()
        // The process dies at the card; while it is dead a program changes the note.
        phone.kill()
        notes.put("proj-1", MemoryFile.MEMORY, "v1")
        val sentBefore = phone.requests.size

        val runner = phone.start()
        runCurrent()
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        val result = phone.log.all<TaskEvent.ToolResult>(taskId).last { it.outcome.effect != null }
        assertEquals(MemoryChange("MEMORY.md", "v1", "new"), result.outcome.effect)
        assertEquals("new", notes.text("proj-1", MemoryFile.MEMORY))
        // The request after the restart carries the file as it is now, not as the first run read it.
        val after = phone.requests.drop(sentBefore)
        assertTrue(after.isNotEmpty())
        assertTrue(after.all { request -> request.messages.any { it.content.endsWith("v1") } })
        assertTrue(after.none { request -> request.messages.any { it.content.endsWith("v0") } })
        assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
    }

    @Test
    fun declineBlockAlwaysAllowAndCancelOfARestoredCardGiveTheLiveResults() = runTest {
        val script = listOf(listOf(RestartPhone.exec("ls"), RestartPhone.exec("pwd")))
        suspend fun restored(prepare: (RestartPhone) -> Unit = {}): Triple<RestartPhone, TaskRunner, String> {
            val phone = RestartPhone(this).apply { this.script = script; rules = FakeRules() }
            val taskId = phone.start().submit(request)
            runCurrent()
            phone.kill()
            prepare(phone)
            val runner = phone.start()
            runCurrent()
            return Triple(phone, runner, taskId)
        }

        // Decline: the model gets the usual reply, no command runs.
        restored().let { (phone, runner, taskId) ->
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.DENY))
            runCurrent()
            assertTrue(phone.ran.isEmpty())
            assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
            val results = phone.requests.last().messages.filter { it.role == Role.TOOL }.map { it.content }
            assertEquals(
                listOf(
                    "The user declined this action. It was not executed.",
                    "This action was skipped after the user declined an earlier action in this batch. It was not executed.",
                ),
                results,
            )
            assertTrue(phone.completed.single().approvalDeclined)
        }

        // Block: this call alone is refused, the rule is stored, and the task goes on with the next call's card.
        restored().let { (phone, runner, taskId) ->
            val rules = phone.rules as FakeRules
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.BLOCK_FOR_PROJECT))
            runCurrent()
            assertEquals(ProjectRuleEffect.BLOCK, rules.effect("proj-1", "shell"))
            assertTrue(phone.ran.isEmpty())
            val results = phone.log.all<TaskEvent.ToolResult>(taskId)
            // The block stops both calls: the second finds the project's block.
            assertEquals(listOf(false, false), results.map { it.outcome.succeeded })
            assertTrue(results.all { "blocked" in it.outcome.output })
            assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
        }

        // Always allow: the call runs, the rule is stored, and the rest of the reply runs under it without a card.
        restored().let { (phone, runner, taskId) ->
            val rules = phone.rules as FakeRules
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE_FOR_PROJECT))
            runCurrent()
            assertEquals(ProjectRuleEffect.ALLOW, rules.effect("proj-1", "shell"))
            assertEquals(listOf("ls", "pwd"), phone.commands())
            val results = phone.log.all<TaskEvent.ToolResult>(taskId)
            assertEquals(listOf(null, PermissionSource.PROJECT_RULE), results.map { it.source })
            assertTrue(runner.pendingApprovals.value.isEmpty())
            assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
        }

        // Allow in this chat, in a plain chat.
        run {
            val phone = RestartPhone(this).apply {
                this.script = script
                workspaces[CONVERSATION] = ConversationWorkspace.Plain
            }
            val taskId = phone.start().submit(request)
            runCurrent()
            phone.kill()
            val runner = phone.start()
            runCurrent()
            assertTrue(ApprovalDecision.APPROVE_FOR_CONVERSATION in runner.card().event.offered)
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION))
            runCurrent()
            assertEquals(listOf("ls", "pwd"), phone.commands())
            assertEquals(setOf(CONVERSATION), runner.conversationGrants.value)
            assertEquals(
                listOf(null, PermissionSource.CONVERSATION),
                phone.log.all<TaskEvent.ToolResult>(taskId).map { it.source },
            )
        }

        // Cancel.
        restored().let { (phone, runner, taskId) ->
            runner.cancel(taskId)
            runCurrent()
            assertEquals(
                ApprovalResolution.CANCELLED,
                phone.log.all<TaskEvent.ApprovalResolved>(taskId).single().decision,
            )
            assertIs<TaskEvent.TaskCancelled>(phone.log.of(taskId).last())
            assertTrue(phone.ran.isEmpty())
            assertTrue(runner.pendingApprovals.value.isEmpty())
            assertEquals(emptySet(), runner.pendingConversations.value)
        }
    }

    @Test
    fun anExpiredCardEndsTheTaskAndAScheduledRunNotifies() = runTest {
        val phone = RestartPhone(this)
        phone.log.seed("t-user", *events("t-user", expiresAt = phone.wall - 1))
        val origin = Origin.Scheduled("s1")
        phone.log.seed("t-sched", *events("t-sched", expiresAt = phone.wall, origin = origin), origin = origin)
        phone.log.seed("t-live", *events("t-live", expiresAt = phone.wall + 1), conversationId = "conv-2")
        phone.workspaces["conv-2"] = ConversationWorkspace.Project("ws-1", "proj-1")

        val runner = phone.start()
        runCurrent()

        for (task in listOf("t-user", "t-sched")) {
            val last = phone.log.of(task).takeLast(2)
            assertEquals(ApprovalResolution.EXPIRED, assertIs<TaskEvent.ApprovalResolved>(last[0]).decision)
            assertEquals("ap-$task", (last[0] as TaskEvent.ApprovalResolved).approvalId)
            assertEquals("c1", (last[0] as TaskEvent.ApprovalResolved).callId)
            assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(last[1]).reason)
        }
        assertEquals(
            listOf(
                CompletedTask("t-user", CONVERSATION, Origin.User, null, FailureReason.APPROVAL_EXPIRED),
                CompletedTask("t-sched", CONVERSATION, origin, null, FailureReason.APPROVAL_EXPIRED),
            ),
            phone.completed,
        )
        // The one card with a millisecond left is restored, and expires on its own.
        assertEquals(listOf("ar-t-live"), runner.pendingApprovals.value.keys.toList())
        advanceTimeBy(2)
        runCurrent()
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(phone.log.of("t-live").last()).reason)
        assertTrue(phone.requests.isEmpty())
    }

    @Test
    fun theRemainingTimeIsTheWallClockDifferenceButNeverMoreThanTwelveHours() = runTest {
        val phone = RestartPhone(this).apply { script = listOf(listOf(RestartPhone.exec("ls"))) }
        val taskId = phone.start().submit(request)
        runCurrent()
        phone.kill()
        // The phone clock was set back by a day and a half: the card says 42 hours, and 12 are left.
        phone.wall -= 30 * 60 * 60 * 1_000L
        val runner = phone.start()
        runCurrent()
        val card = runner.card()
        assertEquals(HOURS_12, card.elapsedDeadline - testScheduler.currentTime)
        advanceTimeBy(HOURS_12 - 1)
        runCurrent()
        assertEquals(1, runner.pendingApprovals.value.size)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(phone.log.of(taskId).last()).reason)
        assertFalse(runner.resolve(card.event.approval.id, ApprovalDecision.APPROVE))
        assertTrue(phone.ran.isEmpty())
    }

    @Test
    fun aCardThatHadSomeTimeUsedLeavesTheRestOnly() = runTest {
        val phone = RestartPhone(this).apply { script = listOf(listOf(RestartPhone.exec("ls"))) }
        val taskId = phone.start().submit(request)
        runCurrent()
        phone.kill()
        phone.wall += 5 * 60 * 60 * 1_000L
        val runner = phone.start()
        runCurrent()
        assertEquals(7 * 60 * 60 * 1_000L, runner.card().elapsedDeadline - testScheduler.currentTime)
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("ls"), phone.commands())
        assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
    }

    @Test
    fun tasksThatWereNotWaitingAreInterruptedAndNothingRuns() = runTest {
        val phone = RestartPhone(this)
        val call = ToolCall("c1", "shell_exec", """{"command":"ls"}""")
        phone.log.seed("queued", TaskEvent.TaskQueued("q1", "queued", 1L), TaskEvent.UserMessage("u1", "queued", 1L, Origin.User, "hi"))
        phone.log.seed("none")
        phone.log.seed(
            "running", TaskEvent.TaskQueued("q2", "running", 1L), TaskEvent.UserMessage("u2", "running", 1L, Origin.User, "hi"),
            TaskEvent.LlmUsage("l2", "running", 2L, 1),
        )
        // Approved, and the call may have run: the result is not in the log.
        phone.log.seed(
            "approved", *events("approved"),
            TaskEvent.ApprovalResolved("res", "approved", 5L, "ap-approved", call.id, ApprovalResolution.APPROVED),
        )
        // Declined: the model's reply was not written yet.
        phone.log.seed(
            "declined", *events("declined"),
            TaskEvent.ApprovalResolved("res2", "declined", 5L, "ap-declined", call.id, ApprovalResolution.DENIED),
        )
        phone.log.seed(
            "resulted", *events("resulted"),
            TaskEvent.ApprovalResolved("res3", "resulted", 5L, "ap-resulted", call.id, ApprovalResolution.APPROVED),
            TaskEvent.ToolResult("tr3", "resulted", 6L, call.id, ToolOutcome("ran")),
        )

        val runner = phone.start()
        runCurrent()

        for (task in listOf("queued", "none", "running", "approved", "declined", "resulted")) {
            assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(phone.log.of(task).last()).reason, task)
        }
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertTrue(phone.requests.isEmpty())
        assertTrue(phone.ran.isEmpty())
    }

    // A call that was approved and is running when the phone dies is never run again.
    @Test
    fun anApprovedCallThatWasRunningIsNotRunAgainAfterTheKill() = runTest {
        val phone = RestartPhone(this).apply {
            script = listOf(listOf(RestartPhone.exec("rm-everything")))
            tools = listOf(RestartExec("shell_exec", ran, gate = CompletableDeferred()))
        }
        val first = phone.start()
        val taskId = first.submit(request)
        runCurrent()
        assertTrue(first.resolve(first.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("shell_exec:rm-everything"), phone.ran)
        phone.kill()

        val second = phone.start()
        runCurrent()

        assertTrue(second.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(phone.log.of(taskId).last()).reason)
        assertEquals(listOf("shell_exec:rm-everything"), phone.ran)
        assertEquals(1, phone.requests.size)
    }

    @Test
    fun theCallLimitAndTheCallsUsedAreTheStoredOnesNotTheSettingOfToday() = runTest {
        val phone = RestartPhone(this).apply {
            // Two read-only rounds, then a card on the third request; the model would call tools forever.
            script = listOf(
                listOf("web_peek" to """{"q":"1"}"""),
                listOf("web_peek" to """{"q":"2"}"""),
                listOf(RestartPhone.exec("ls")),
                listOf("web_peek" to """{"q":"4"}"""),
                listOf("web_peek" to """{"q":"5"}"""),
                listOf("web_peek" to """{"q":"6"}"""),
            )
            limit = 5
        }
        val taskId = phone.start().submit(request)
        runCurrent()
        assertEquals(3, phone.requests.size)
        phone.kill()
        phone.limit = 100
        val runner = phone.start()
        runCurrent()
        assertEquals(3, phone.requests.size)

        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        // Calls 4 and 5 use the limit of 5; the last reply is the best answer without tools.
        assertEquals(listOf(1, 2, 3, 4, 5, 6), phone.log.all<TaskEvent.LlmUsage>(taskId).map { it.callNumber })
        assertEquals(5, phone.log.all<TaskEvent.BudgetReached>(taskId).single().limit)
        assertEquals(ToolChoice.NONE, phone.requests.last().toolChoice)
        assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
    }

    @Test
    fun theRepairAndTheLearnedSizesAndTheRepeatCountsComeBackFromTheLog() = runTest {
        val phone = RestartPhone(this)
        val call = ToolCall("c1", "shell_exec", """{"command":"ls"}""")
        val repeated = (1..2).map { ToolCall("p$it", "web_peek", """{"q":"1"}""") }
        val peeked = repeated.map { TaskEvent.RequestedToolCall(it, UiText("card.peek")) }
        phone.log.seed(
            "t",
            TaskEvent.TaskQueued("q", "t", 1L),
            TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hello"),
            TaskEvent.LlmRetry("retry", "t", 2L, 2),
            TaskEvent.ContextLimitAdjusted("adj", "t", 2L, "p", "m", 5_000, saved = true),
            TaskEvent.ToolCallRequested("tr1", "t", 3L, "", listOf(peeked[0])),
            TaskEvent.ToolResult("res1", "t", 3L, "p1", ToolOutcome("one")),
            TaskEvent.ToolCallRequested("tr2", "t", 4L, "", listOf(peeked[1])),
            TaskEvent.ToolResult("res2", "t", 4L, "p2", ToolOutcome("two")),
            TaskEvent.LlmUsage("use1", "t", 4L, 1),
            TaskEvent.LlmUsage("use2", "t", 4L, 2),
            TaskEvent.LlmUsage("use3", "t", 4L, 3),
            *events("t", calls = listOf(call)).drop(2).toTypedArray(),
        )
        phone.script = listOf(
            listOf("web_peek" to """{"q":"1"}"""), listOf("web_peek" to """{"q":"1"}"""), listOf(RestartPhone.exec("ls")),
            listOf("web_peek" to """{"q":"1"}"""),
        )

        val runner = phone.start()
        runCurrent()
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        // The two earlier rounds, the card's round, and then the third exact call of this task: it carries the reminder.
        val results = phone.log.all<TaskEvent.ToolResult>("t")
        assertEquals(listOf("res1", "res2"), results.take(2).map { it.id })
        val last = results.last()
        assertEquals("peeked", last.outcome.output)
        assertEquals(true, last.reminder?.contains("3 times"))
        assertEquals(listOf(1, 2, 3, 4, 5), phone.log.all<TaskEvent.LlmUsage>("t").map { it.callNumber })
        // The size a refusal showed is passed to the next request of the task, and only to it.
        assertEquals(setOf(mapOf(ModelRef("p", "m") to 5_000)), phone.limitsSeen.toSet())
    }

    @Test
    fun aRepairAlreadyMadeIsNotMadeAgainAfterARestart() = runTest {
        val phone = RestartPhone(this)
        phone.log.seed(
            "t",
            TaskEvent.TaskQueued("q", "t", 1L),
            TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hello"),
            TaskEvent.LlmRetry("retry", "t", 2L, 2),
            *events("t").drop(2).toTypedArray(),
        )
        phone.malformedFrom = 0
        val runner = phone.start()
        runCurrent()
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(listOf("ls"), phone.commands())
        assertEquals(1, phone.log.all<TaskEvent.LlmRetry>("t").size)
        assertEquals(FailureReason.MALFORMED_TOOL_CALL, assertIs<TaskEvent.TaskFailed>(phone.log.of("t").last()).reason)
    }

    @Test
    fun aCardOfAChangedActionGetsAnErrorResultInsteadOfFailingTheTask() = runTest {
        for (change in listOf("tool gone", "denied", "described differently", "changed at run", "now read only")) {
            val phone = RestartPhone(this).apply {
                script = listOf(listOf("shell_exec" to """{"command":"ls"}""", "web_other" to "{}"))
            }
            val other = RestartExec("web_other", phone.ran, cardKey = "card.other")
            phone.tools = listOf(RestartExec("shell_exec", phone.ran), other)
            val taskId = phone.start().submit(request)
            runCurrent()
            phone.kill()
            val exec = RestartExec("shell_exec", phone.ran)
            when (change) {
                "tool gone" -> phone.tools = listOf(other)
                "denied" -> phone.tools = listOf(exec.also { it.risk = RiskAssessment.DENIED }, other)
                "described differently" -> phone.tools = listOf(exec.also { it.cardKey = "card.exec.v2" }, other)
                "changed at run" -> phone.tools = listOf(exec.also { it.changedAtRun = true }, other)
                "now read only" -> phone.tools = listOf(exec.also { it.risk = RiskAssessment.READ_ONLY }, other)
            }
            val runner = phone.start()
            runCurrent()
            assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE), change)
            runCurrent()

            // The restored call has an error result for the model, the task goes on, and the next call asks for its own card.
            val results = phone.log.all<TaskEvent.ToolResult>(taskId)
            assertEquals(1, results.size, change)
            assertEquals(false, results.single().outcome.succeeded, change)
            assertTrue(results.single().modelCallId != null, change)
            assertTrue(phone.commands().isEmpty(), change)
            val next = runner.card()
            assertEquals("web_other", next.event.approval.call.call.name, change)
            assertFalse(phone.ran.any { it.startsWith("web_other") }, change)
            assertTrue(runner.resolve(next.event.approval.id, ApprovalDecision.APPROVE))
            runCurrent()
            assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last(), change)
            assertEquals(2, phone.requests.size, change)
            assertEquals(2, phone.requests.last().messages.count { it.role == Role.TOOL }, change)
            if (change == "tool gone") {
                assertTrue("no tool named" in phone.requests.last().messages.first { it.role == Role.TOOL }.content)
            }
            if (change == "denied") {
                assertTrue("was not allowed here" in phone.requests.last().messages.first { it.role == Role.TOOL }.content)
            }
            if (change in listOf("described differently", "changed at run", "now read only")) {
                assertTrue("changed after it was allowed" in phone.requests.last().messages.first { it.role == Role.TOOL }.content)
            }
        }
    }

    @Test
    fun aRestoredSearchThatFailsGoesToTheModelAndTriesNoBackupWhileALaterSearchHasBackupsAsUsual() = runTest {
        fun phone() = RestartPhone(this).also { phone ->
            val ran = phone.ran
            phone.script = listOf(
                listOf("web_search" to """{"query":"q1"}""", "web_search" to """{"query":"q2"}"""),
            )
            phone.tools = listOf(
                RestartSearchRoute(
                    RestartSearchStep("https://primary.example", false, ran),
                    RestartSearchStep("https://first.example", false, ran),
                    RestartSearchStep("https://second.example", true, ran),
                ),
            )
        }

        // The first search's own card comes back, fails, and no backup is tried; the second search asks for its backup after it fails.
        val one = phone()
        val taskOne = one.start().submit(request)
        runCurrent()
        one.kill()
        val restored = one.start()
        runCurrent()
        assertEquals("https://primary.example", restored.card().event.approval.call.description.args.getValue("destination").content)
        assertTrue(restored.resolve(restored.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        val q2 = restored.card().event.approval.call
        assertEquals("q2", q2.description.args.getValue("query").content)
        assertEquals("https://primary.example", q2.description.args.getValue("destination").content)
        assertTrue(restored.resolve(restored.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals("https://first.example", restored.card().event.approval.call.description.args.getValue("destination").content)
        val results = one.log.all<TaskEvent.ToolResult>(taskOne)
        // q1: one result for the model, the failed one. q2: its failed primary has none for the model yet.
        assertEquals(listOf("technical failure", "technical failure"), results.map { it.outcome.output })
        assertEquals(listOf(true, false), results.map { it.modelCallId != null })

        // A backup's card comes back too: the backup whose description it carries runs, fails, and tries no more.
        val two = phone()
        two.script = listOf(listOf("web_search" to """{"query":"q1"}"""))
        val live = two.start()
        val taskTwo = live.submit(request)
        runCurrent()
        // The primary search is answered and fails in this process: its backup's card is the one the phone dies with.
        assertTrue(live.resolve(live.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals("https://first.example", live.card().event.approval.call.description.args.getValue("destination").content)
        val backupCard = live.card().event
        two.kill()
        val backupRunner = two.start()
        runCurrent()
        assertEquals(backupCard, backupRunner.card().event)
        assertTrue(backupRunner.resolve(backupCard.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertTrue(backupRunner.pendingApprovals.value.isEmpty())
        assertEquals(listOf("https://primary.example", "https://first.example"), two.ran)
        val original = two.log.all<TaskEvent.ToolCallRequested>(taskTwo).first().calls.single().call.id
        val last = two.log.all<TaskEvent.ToolResult>(taskTwo).last()
        assertEquals(backupCard.approval.call.call.id, last.callId)
        assertEquals(original, last.modelCallId)
        assertEquals("technical failure", two.requests.last().messages.last { it.role == Role.TOOL }.content)
        assertIs<TaskEvent.TaskFinished>(two.log.of(taskTwo).last())
    }

    @Test
    fun aRestoredBackupThatIsNoLongerOfferedGetsAnErrorResult() = runTest {
        val ran = mutableListOf<String>()
        val phone = RestartPhone(this).apply {
            script = listOf(listOf("web_search" to """{"query":"q1"}"""))
            tools = listOf(
                RestartSearchRoute(
                    RestartSearchStep("https://primary.example", false, ran),
                    RestartSearchStep("https://first.example", true, ran),
                ),
            )
        }
        val first = phone.start()
        val taskId = first.submit(request)
        runCurrent()
        assertTrue(first.resolve(first.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        phone.kill()
        // The backup of the card was taken out of the settings.
        phone.tools = listOf(
            RestartSearchRoute(RestartSearchStep("https://primary.example", false, ran), RestartSearchStep("https://other.example", true, ran)),
        )
        val runner = phone.start()
        runCurrent()
        assertEquals("https://first.example", runner.card().event.approval.call.description.args.getValue("destination").content)
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(listOf("https://primary.example"), ran)
        assertTrue("changed after it was allowed" in phone.requests.last().messages.last { it.role == Role.TOOL }.content)
        assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
    }

    @Test
    fun aTaskThatCannotBeRebuiltIsInterruptedAndNeverStopsTheOthers() = runTest {
        val phone = RestartPhone(this)
        phone.workspaces["gone"] = ConversationWorkspace.Plain
        phone.workspaces.remove("missing")
        phone.workspaces["moved"] = ConversationWorkspace.Project("ws-other", "proj-1")
        phone.workspaces["conv-ok"] = ConversationWorkspace.Project("ws-1", "proj-1")
        phone.log.seed("unknown", *events("unknown", TaskEvent.Unknown("k", "unknown", 3L)), conversationId = "conv-u")
        phone.workspaces["conv-u"] = ConversationWorkspace.Project("ws-1", "proj-1")
        phone.log.seed("missing", *events("missing"), conversationId = "missing")
        phone.log.seed("plain", *events("plain"), conversationId = "gone")
        phone.log.seed("moved", *events("moved"), conversationId = "moved")
        phone.log.seed("no-limit", *events("no-limit"), conversationId = "conv-n", maxLlmCalls = null)
        phone.log.seed("no-kind", *events("no-kind"), conversationId = "conv-k", kind = null)
        phone.workspaces["conv-n"] = ConversationWorkspace.Project("ws-1", "proj-1")
        phone.workspaces["conv-k"] = ConversationWorkspace.Project("ws-1", "proj-1")
        // The card is for a call that already has its result: not the next open one.
        phone.log.seed(
            "stale", *events("stale", TaskEvent.ToolResult("tr-s", "stale", 3L, "c1", ToolOutcome("ran")), asked = 0),
            conversationId = "conv-s",
        )
        phone.workspaces["conv-s"] = ConversationWorkspace.Project("ws-1", "proj-1")
        // The card is for a call this round never had.
        val stranger = ToolCall("zz", "shell_exec", """{"command":"ls"}""")
        phone.log.seed(
            "stranger",
            *events("stranger", calls = listOf(ToolCall("c1", "shell_exec", """{"command":"ls"}"""), stranger), asked = 1)
                .toMutableList().also { list ->
                    val at = list.indexOfFirst { it is TaskEvent.ToolCallRequested }
                    val request = list[at] as TaskEvent.ToolCallRequested
                    list[at] = request.copy(calls = request.calls.take(1))
                }.toTypedArray(),
            conversationId = "conv-x",
        )
        phone.workspaces["conv-x"] = ConversationWorkspace.Project("ws-1", "proj-1")
        // The card's own arguments are not those of the round.
        phone.log.seed(
            "other-args",
            TaskEvent.TaskQueued("q", "other-args", 1L),
            TaskEvent.UserMessage("u", "other-args", 1L, Origin.User, "hello"),
            TaskEvent.ToolCallRequested(
                "tr", "other-args", 2L, "",
                listOf(TaskEvent.RequestedToolCall(ToolCall("c1", "shell_exec", """{"command":"ls"}"""), UiText("card.exec"))),
            ),
            TaskEvent.ApprovalRequested(
                "ar", "other-args", 3L,
                ToolApproval(
                    "ap", TaskEvent.RequestedToolCall(ToolCall("c1", "shell_exec", """{"command":"rm"}"""), UiText("card.exec")),
                    RiskAssessment.DESTRUCTIVE, phone.wall + HOURS_12,
                ),
            ),
            conversationId = "conv-o",
        )
        phone.workspaces["conv-o"] = ConversationWorkspace.Project("ws-1", "proj-1")
        // A good one among them.
        phone.log.seed("good", *events("good"), conversationId = "conv-ok")

        val runner = phone.start()
        runCurrent()

        for (task in listOf("unknown", "missing", "plain", "moved", "no-limit", "no-kind", "stale", "stranger", "other-args")) {
            assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(phone.log.of(task).last()).reason, task)
        }
        assertEquals(listOf("ar-good"), runner.pendingApprovals.value.keys.toList())
        assertEquals(setOf("conv-ok"), runner.pendingConversations.value)
        assertTrue(phone.requests.isEmpty())
        assertTrue(phone.ran.isEmpty())
    }

    @Test
    fun aRestoredTaskBlocksDeletionAndNoTaskIsAdmittedBeforeRecoveryIsDone() = runTest {
        val phone = RestartPhone(this).apply { script = listOf(listOf(RestartPhone.exec("ls"))) }
        val taskId = phone.start().submit(request)
        runCurrent()
        phone.kill()
        phone.script = emptyList()

        val runner = phone.start()
        val submitted = CompletableDeferred<String>()
        backgroundScope.launch { submitted.complete(runner.submit(request.copy(input = "new"))) }
        // Until recovery is done there is no answer about which conversations are busy, and no task is admitted.
        assertNull(runner.pendingConversations.value)
        assertFalse(submitted.isCompleted)
        runCurrent()

        assertEquals(setOf(CONVERSATION), runner.pendingConversations.value)
        assertTrue(submitted.isCompleted)
        var deleted = false
        assertFalse(runner.deleteWhenIdle(CONVERSATION) { deleted = true })
        assertFalse(deleted)
        // A waiting task does not hold the slot: the new task ran its model turn behind it.
        assertTrue(phone.requests.any { it.messages.any { message -> message.content.startsWith("new") } })

        runner.cancel(taskId)
        runCurrent()
        assertTrue(phone.log.of(taskId).last() is TaskEvent.TaskCancelled)
    }

    // A row whose origin cannot be decoded reads as a user task; its message says what it was, and the two must agree.
    @Test
    fun aTaskWhoseRowOriginDiffersFromItsMessageIsInterruptedButAMatchingScheduledOneIsRestored() = runTest {
        val phone = RestartPhone(this)
        val scheduled = Origin.Scheduled("s1")
        phone.log.seed("damaged", *events("damaged", origin = scheduled), origin = Origin.User)
        phone.log.seed("scheduled", *events("scheduled", origin = scheduled), conversationId = "conv-2", origin = scheduled)
        phone.workspaces["conv-2"] = ConversationWorkspace.Project("ws-1", "proj-1")

        val runner = phone.start()
        runCurrent()

        assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(phone.log.of("damaged").last()).reason)
        assertEquals(listOf("ar-scheduled"), runner.pendingApprovals.value.keys.toList())
        assertEquals(scheduled, runner.card().origin)
    }

    // The run keeps the shell permission it was admitted with; a card that waits is only ever answered by the user (AD-22, AD-34).
    @Test
    fun aScheduledRunAdmittedWithoutTheShellPermissionGetsTheSameCardBackAndStaysWithoutIt() = runTest {
        val phone = RestartPhone(this).apply {
            script = listOf(listOf(RestartPhone.exec("ls"), RestartPhone.exec("pwd")))
            schedules.put("s1", allowShell = false, CONVERSATION)
        }
        val taskId = phone.start().submit(TaskRequest(Origin.Scheduled("s1"), CONVERSATION, "run"), "s1:1")!!
        runCurrent()
        val card = phone.log.all<TaskEvent.ApprovalRequested>(taskId).single()
        phone.kill()
        phone.schedules.allow("s1", true)

        val runner = phone.start()
        runCurrent()
        assertEquals(card, runner.card().event)
        assertEquals(Origin.Scheduled("s1"), runner.card().origin)
        assertTrue(phone.commands().isEmpty())
        assertTrue(runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
        assertFalse(runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("ls"), phone.commands())
        assertEquals(2, phone.log.all<TaskEvent.ApprovalRequested>(taskId).size)
        assertTrue(runner.resolve(runner.card().event.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("ls", "pwd"), phone.commands())
        assertEquals(listOf(null, null), phone.log.all<TaskEvent.ToolResult>(taskId).map { it.source })
    }

    @Test
    fun aScheduledRunAdmittedWithTheShellPermissionKeepsItAcrossARestartButABlockStillWins() = runTest {
        for (block in listOf(false, true)) {
            val rules = FakeRules()
            val phone = RestartPhone(this).apply {
                script = listOf(listOf(RestartPhone.exec("ls")), listOf(RestartPhone.exec("pwd")))
                schedules.put("s1", allowShell = true, CONVERSATION)
                this.rules = rules
            }
            // The rule cannot be read for the first command, so a run with the permission asks here.
            rules.failReads = true
            val taskId = phone.start().submit(TaskRequest(Origin.Scheduled("s1"), CONVERSATION, "run"), "s1:1")!!
            runCurrent()
            val card = phone.log.all<TaskEvent.ApprovalRequested>(taskId).single()
            phone.kill()
            rules.failReads = false
            if (block) rules.put("proj-1", "shell", ProjectRuleEffect.BLOCK)

            val runner = phone.start()
            runCurrent()
            // The permission that is on does not answer the card that waits.
            assertEquals(card, runner.card().event)
            assertEquals(Origin.Scheduled("s1", allowShell = true), runner.card().origin)
            assertTrue(phone.commands().isEmpty())
            assertTrue(runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
            runCurrent()

            assertEquals(1, phone.log.all<TaskEvent.ApprovalRequested>(taskId).size)
            assertEquals(if (block) emptyList() else listOf("ls", "pwd"), phone.commands())
            assertEquals(
                if (block) listOf(null, null) else listOf(null, PermissionSource.SCHEDULE),
                phone.log.all<TaskEvent.ToolResult>(taskId).map { it.source },
            )
            assertIs<TaskEvent.TaskFinished>(phone.log.of(taskId).last())
        }
    }

    @Test
    fun aRestoredCommandThatChangedOrExpiredNeverRunsUnderThePermissionOfItsSchedule() = runTest {
        val origin = Origin.Scheduled("s1", allowShell = true)
        val changed = RestartPhone(this)
        changed.schedules.put("s1", allowShell = true, CONVERSATION, prompt = "hello")
        changed.tools = listOf(RestartExec("shell_exec", changed.ran, cardKey = "card.other"))
        changed.log.seed("t", *events("t", origin = origin), origin = origin)
        val changedRunner = changed.start()
        runCurrent()
        for (card in changedRunner.pendingApprovals.value.values.toList()) {
            changedRunner.resolve(card.event.approval.id, ApprovalDecision.APPROVE)
        }
        runCurrent()
        assertTrue(changed.ran.isEmpty())

        val expired = RestartPhone(this)
        expired.schedules.put("s1", allowShell = true, CONVERSATION, prompt = "hello")
        expired.log.seed("t", *events("t", origin = origin, expiresAt = expired.wall), origin = origin)
        expired.start()
        runCurrent()
        assertTrue(expired.ran.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(expired.log.of("t").last()).reason)
    }

    @Test
    fun aStartThatWasWrittenBeforeTheUpdateStillInterruptsTheCard() = runTest {
        val phone = RestartPhone(this).apply {
            script = listOf(listOf(RestartPhone.exec("ls")))
            log.storesRowDetails = false
        }
        val taskId = phone.start().submit(request)
        runCurrent()
        phone.kill()

        val runner = phone.start()
        runCurrent()

        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.INTERRUPTED, assertIs<TaskEvent.TaskFailed>(phone.log.of(taskId).last()).reason)
        assertTrue(phone.ran.isEmpty())
    }
}
