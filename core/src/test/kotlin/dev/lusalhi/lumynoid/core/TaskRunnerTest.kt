package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class InMemoryEvents : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    val tasks = mutableListOf<String>()
    val conversations = linkedMapOf<String, String>()
    val origins = linkedMapOf<String, Origin>()
    val runKeys = mutableSetOf<String>()
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
        if (request.runKey != null && !runKeys.add(request.runKey)) return false
        tasks += taskId
        conversations[taskId] = request.conversationId
        origins[taskId] = request.origin
        return true
    }
    override suspend fun append(conversationId: String, event: TaskEvent) { state.value = state.value + event }
    override fun observe(conversationId: String): Flow<List<TaskEvent>> =
        state.map { events -> events.filter { conversations[it.taskId] == conversationId } }
    override suspend fun history(conversationId: String): List<TaskEvent> =
        state.value.filter { conversations[it.taskId] == conversationId }

    override suspend fun unfinishedTasks(): List<UnfinishedTask> = conversations.mapNotNull { (taskId, conv) ->
        val last = state.value.lastOrNull { it.taskId == taskId }
        val open = last == null || last.needsRecovery
        if (open) UnfinishedTask(taskId, conv, origins[taskId] ?: Origin.User) else null
    }

    /** Seeds a task of a previous run. */
    fun seed(taskId: String, vararg events: TaskEvent, conversationId: String = "conv-1", origin: Origin = Origin.User) {
        conversations[taskId] = conversationId
        origins[taskId] = origin
        state.value = state.value + events
    }
}

private class Counter : IdGenerator {
    var n = 0
    override fun next() = "id-${n++}"
}

private class FixtureTool(
    override val name: String = "web_fixture_lookup",
    private val risk: RiskAssessment = RiskAssessment.READ_ONLY,
    private val properties: Map<String, JsonObject> = emptyMap(),
    override val workspaceNeed: WorkspaceNeed = WorkspaceNeed.NONE,
    private val run: suspend (JsonObject, ToolContext) -> ToolOutcome,
) : Tool {
    override val description = "Look up in-memory test data"
    override val inputSchema = JsonObject(mapOf("properties" to JsonObject(properties)))
    override fun assess(args: JsonObject): RiskAssessment =
        if (args.keys.any { it !in properties } || args.values.any { it !is JsonPrimitive || !it.isString }) {
            RiskAssessment.DENIED
        } else {
            risk
        }
    override fun describe(args: JsonObject) = UiText("card.fixture.lookup")
    override suspend fun execute(args: JsonObject, context: ToolContext) = run(args, context)
}

private class SearchAttempt(
    val endpoint: String,
    private val succeeded: Boolean,
    private val invocations: MutableList<Pair<String, String>>,
) : SearchAttemptTool {
    override val name = "web_search"
    override val description = "Fixture web search"
    override val inputSchema = JsonObject(emptyMap())
    var configured = true
    var changedAtExecution = false
    override fun assess(args: JsonObject) = if (configured) RiskAssessment.EGRESS else RiskAssessment.DENIED
    override fun describe(args: JsonObject) =
        UiText("card.fixture.search", mapOf("destination" to JsonPrimitive(endpoint), "query" to args.getValue("query").jsonPrimitive))

    override suspend fun execute(args: JsonObject, context: ToolContext) = executeApproved(args) {}

    override suspend fun executeApproved(args: JsonObject, requireApproval: () -> Unit): ToolOutcome {
        requireApproval()
        if (changedAtExecution) throw FallbackDestinationChangedException()
        invocations += endpoint to args.getValue("query").jsonPrimitive.content
        return ToolOutcome(if (succeeded) "final results" else "technical failure", target = endpoint, succeeded = succeeded)
    }
}

private class SearchRoute(primary: SearchAttemptTool, private vararg val backups: SearchAttemptTool) :
    SearchAttemptTool by primary, FallbackTool {
    override fun fallbackAttempt(slot: Int): SearchAttemptTool? = backups.getOrNull(slot)
}

private const val DENIED_RESULT = "This call was not allowed here, or its arguments do not fit this tool, so it was not run. " +
    "Check the tool's arguments, or take another approach."

private val SEARCH_QUERY = "the original  query?"
private val SEARCH_ARGUMENTS = """{"query":"$SEARCH_QUERY"}"""

@OptIn(ExperimentalCoroutinesApi::class)
/**
 * A port that fits each request to a window whose request budget (`W - O`) is 25,600 tokens, 102,400 characters, so a test can keep
 * the sizes that make its requests just fit or just not fit.
 */
private fun smallWindow(limit: Int = ContextBudget.smallestWindowFor(25_600), send: (LlmRequest) -> Flow<LlmChunk>): LlmPort = object : LlmPort {
    override fun stream(request: LlmRequest): Flow<LlmChunk> = send(request)
    override fun stream(request: ContextRequest): Flow<LlmChunk> =
        request.fit(limit)?.let(::stream) ?: flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded))
}

class TaskRunnerTest {
    private val request = TaskRequest(Origin.User, "conv-1", "hello")
    private val fixtureWorkspace: suspend (String) -> ConversationWorkspace = { ConversationWorkspace.Project("ws-1") }

    /** The messages after the base prompt, which comes first as `system`; its own text is covered in BasePromptTest. */
    private fun LlmRequest.afterPrompt(): List<LlmMessage> {
        assertEquals(Role.SYSTEM, messages.first().role)
        assertTrue(messages.first().content.startsWith("You are Lumy"))
        return messages.drop(1)
    }

    /** The last message that is not one of the app's own notices, i.e. the text the task was submitted with. */
    private fun LlmRequest.input(): String = messages.last { !it.content.startsWith("[Message from the app") }.content

    private fun LlmRequest.isRepairOrDeclineNotice(): Boolean = messages.last().content.startsWith("[Message from the app")

    /** The last user message that is not one of the app's own notices. */
    private fun LlmRequest.userInput(): String =
        messages.last { it.role == Role.USER && !it.content.startsWith("[Message from the app") }.content

    private fun runnerFor(
        llm: LlmPort,
        events: InMemoryEvents,
        scope: CoroutineScope,
        tools: ToolRegistry = ToolRegistry(),
        instructions: suspend (String) -> String? = { null },
    ) = TaskRunner(
        llm, events, scope, Clock { 1L }, Counter(), tools,
        resolveWorkspace = fixtureWorkspace, instructionsForWorkspace = instructions,
    )

    /**
     * `backgroundScope` work is ignored by `advanceUntilIdle`, so the runner gets a regular child
     * scope on the test scheduler that is cancelled when the test body ends.
     */
    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    @Test
    fun plainToolSnapshotValidatesHiddenWorkspaceRegistrations() {
        fun tool(name: String, need: WorkspaceNeed) =
            FixtureTool(name, workspaceNeed = need) { _, _ -> error("Tools must not execute during registration") }
        fun registry(vararg tools: Tool) = ToolRegistry(tools.map { tool -> ToolProvider { listOf(tool) } })

        val plain = tool("web_public", WorkspaceNeed.NONE)
        val project = tool("shell_private", WorkspaceNeed.PROJECT)
        val any = tool("shell_any", WorkspaceNeed.ANY)
        val request = TaskRequest(Origin.User, "chat", "")
        val all = registry(plain, project, any)
        // No scope (a pending legacy chat): only scope-free tools.
        val context = ToolContext("task", "chat", scope = null)
        assertEquals(setOf(plain.name), all.snapshot(context, request).keys)
        // A plain chat's scratch meets ANY but never PROJECT (AD-27).
        val scratch = ToolContext("task", "chat", WorkspaceScope.ChatScratch("chat"))
        assertEquals(setOf(plain.name, any.name), all.snapshot(scratch, request).keys)
        val inProject = ToolContext("task", "chat", WorkspaceScope.Project("ws", "project"))
        assertEquals(setOf(plain.name, project.name, any.name), all.snapshot(inProject, request).keys)
        for (name in listOf("Invalid name", "missing_prefix")) {
            assertFailsWith<IllegalArgumentException> { registry(tool(name, WorkspaceNeed.PROJECT)).snapshot(context, request) }
        }
        val duplicate = tool(project.name, WorkspaceNeed.NONE)
        for (entries in listOf(arrayOf(project, duplicate), arrayOf(duplicate, project), arrayOf(project, project))) {
            assertFailsWith<IllegalStateException> { registry(*entries).snapshot(context, request) }
        }
    }

    @Test
    fun aScheduledTaskSnapshotHidesTheScheduleToolsAndEveryShellProcessToolButKeepsShellExec() {
        fun tool(name: String) = FixtureTool(name, workspaceNeed = WorkspaceNeed.ANY) { _, _ -> error("Tools must not execute during registration") }
        val names = listOf(
            "shell_exec", "shell_process_start", "shell_process_logs", "shell_process_list", "shell_process_stop",
            "schedule_create", "shell_package_plan", "shell_read_file",
        )
        val registry = ToolRegistry(listOf(ToolProvider { names.map(::tool) }))
        val scratch = ToolContext("task", "chat", WorkspaceScope.ChatScratch("chat"))
        assertEquals(names.toSet(), registry.snapshot(scratch, TaskRequest(Origin.User, "chat", "")).keys)
        assertEquals(
            setOf("shell_exec", "shell_package_plan", "shell_read_file"),
            registry.snapshot(scratch, TaskRequest(Origin.Scheduled("schedule"), "chat", "")).keys,
        )
    }

    @Test
    fun aPlainChatTaskCarriesItsScratchScopeAndNoProjectIds() = runnerTest { scope ->
        val events = InMemoryEvents()
        val contexts = mutableListOf<ToolContext>()
        val tool = FixtureTool("shell_any", workspaceNeed = WorkspaceNeed.ANY) { _, context ->
            contexts += context
            ToolOutcome("ok")
        }
        val llm = LlmPort { request ->
            flow {
                if (request.messages.last().role == Role.TOOL) emit(LlmChunk.TextDelta("done"))
                else emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                emit(LlmChunk.Done())
            }
        }
        val runner = TaskRunner(
            llm, events, scope, tools = registryFor(tool),
            resolveWorkspace = { if (it == "plain") ConversationWorkspace.Plain else ConversationWorkspace.Project("ws", "p") },
        )
        val plainTask = runner.submit(TaskRequest(Origin.User, "plain", "go"))
        advanceUntilIdle()
        val projectTask = runner.submit(TaskRequest(Origin.User, "member", "go"))
        advanceUntilIdle()
        assertEquals(
            listOf(
                ToolContext(plainTask, "plain", WorkspaceScope.ChatScratch("plain")),
                ToolContext(projectTask, "member", WorkspaceScope.Project("ws", "p")),
            ),
            contexts,
        )
        assertNull(contexts.first().workspaceId)
        assertNull(contexts.first().projectId)
    }

    @Test
    fun beforeAdmissionRunsBeforeAnyTaskIsAdmittedAndItsFailureIsIgnored() = runnerTest { scope ->
        val events = InMemoryEvents()
        val tasksSeenBySweep = mutableListOf<Int>()
        val llm = LlmPort { flowOf(LlmChunk.TextDelta("hi"), LlmChunk.Done()) }
        val runner = TaskRunner(
            llm, events, scope, resolveWorkspace = { ConversationWorkspace.Plain },
            beforeAdmission = {
                tasksSeenBySweep += events.tasks.size
                throw IOException("sweep failed")
            },
        )
        val task = runner.submit(TaskRequest(Origin.User, "plain", "go"))
        advanceUntilIdle()
        assertEquals(listOf(0), tasksSeenBySweep)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == task })
    }

    @Test
    fun workspaceToolsShareOnlyProjectFilesWhileModelHistoryRemainsConversationScoped() = runnerTest { scope ->
        val events = InMemoryEvents()
        val files = mutableMapOf<String, String>()
        val workspaceCalls = mutableListOf<String>()
        val requests = mutableListOf<LlmRequest>()
        val tool = FixtureTool("shell_fixture", workspaceNeed = WorkspaceNeed.PROJECT, properties = mapOf("write" to JsonObject(emptyMap()))) { args, context ->
            val workspace = checkNotNull(context.workspaceId)
            workspaceCalls += workspace
            args["write"]?.jsonPrimitive?.content?.let { files[workspace] = it }
            ToolOutcome(files[workspace] ?: "missing")
        }
        val llm = LlmPort { request ->
            requests += request
            flow {
                val message = request.messages.last()
                when {
                    message.role == Role.TOOL -> emit(LlmChunk.TextDelta("saw ${message.content}"))
                    message.content == "plain greeting" -> emit(LlmChunk.TextDelta("plain reply"))
                    else -> emit(LlmChunk.ToolCallDelta(0, tool.name, if (message.content == "private first prompt") {
                        """{"write":"shared file"}"""
                    } else "{}"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = TaskRunner(llm, events, scope, tools = registryFor(tool), resolveWorkspace = {
            when (it) {
                "a1", "a2" -> ConversationWorkspace.Project("project-a")
                "b" -> ConversationWorkspace.Project("project-b")
                "plain" -> ConversationWorkspace.Plain
                else -> null
            }
        })
        suspend fun turn(id: String, input: String): TaskEvent {
            val task = runner.submit(TaskRequest(Origin.User, id, input))
            runCurrent()
            return events.history(id).last { it.taskId == task }
        }
        assertIs<TaskEvent.TaskFinished>(turn("a1", "private first prompt"))
        assertIs<TaskEvent.TaskFinished>(turn("a2", "read A"))
        assertEquals(listOf("read A"), requests.first { it.input() == "read A" }.afterPrompt().map { it.content })
        assertEquals("saw shared file", events.history("a2").filterIsInstance<TaskEvent.AssistantMessage>().single().text)

        assertIs<TaskEvent.TaskFinished>(turn("b", "read B"))
        assertEquals("saw missing", events.history("b").filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        // A plain chat has no such tool: the call comes back as an error and never runs (AD-26).
        assertIs<TaskEvent.TaskFinished>(turn("plain", "try workspace"))
        val unknown = events.history("plain").filterIsInstance<TaskEvent.ToolResult>().single()
        assertEquals(false, unknown.outcome.succeeded)
        assertTrue(unknown.outcome.output.startsWith("There is no tool named \"shell_fixture\""))
        assertIs<TaskEvent.TaskFinished>(turn("plain", "plain greeting"))
        assertEquals(
            "plain reply",
            events.history("plain").filterIsInstance<TaskEvent.AssistantMessage>().last().text,
        )
        assertTrue(requests.filter { it.input() in setOf("try workspace", "plain greeting") }.all { it.tools.isEmpty() })
        assertEquals(listOf("project-a", "project-a", "project-b"), workspaceCalls)

        val callsBefore = requests.size
        assertFailsWith<IllegalStateException> { runner.submit(TaskRequest(Origin.User, "missing", "must not start")) }
        runCurrent()
        assertTrue(events.history("missing").isEmpty())
        assertEquals(callsBefore, requests.size)
    }

    @Test
    fun approvalCannotDispatchAgainstAChangedWorkspace() = runnerTest { scope ->
        val events = InMemoryEvents()
        val tool = FixtureTool("shell_fixture_replace", RiskAssessment.DESTRUCTIVE, workspaceNeed = WorkspaceNeed.PROJECT) { _, _ ->
            error("Approval from one workspace must not authorize a write in another")
        }
        var workspace = ConversationWorkspace.Project("project-a")
        val runner = TaskRunner(
            toolReply(tool), events, scope, tools = registryFor(tool), resolveWorkspace = { workspace },
        )
        val task = runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval

        workspace = ConversationWorkspace.Project("project-b")
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(FailureReason.TOOL_DENIED, assertIs<TaskEvent.TaskFailed>(events.state.value.last { it.taskId == task }).reason)
        assertTrue(events.state.value.none { it is TaskEvent.ToolResult })
    }

    @Test
    fun freshProjectRequestsCarryStoredInstructionsOnceWhilePlainChatsGetNone() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val lookups = mutableListOf<String>()
        var stored = "Original rules"
        val llm = LlmPort { sent ->
            requests += sent
            flowOf(LlmChunk.TextDelta("reply to ${sent.input()}"), LlmChunk.Done())
        }
        val runner = TaskRunner(
            llm, events, scope,
            resolveWorkspace = { if (it == "plain") ConversationWorkspace.Plain else ConversationWorkspace.Project("ws-1") },
            instructionsForWorkspace = { lookups += it; stored },
        )
        runner.submit(TaskRequest(Origin.User, "c1", "first"))
        runCurrent()
        runner.submit(TaskRequest(Origin.User, "c2", "sibling"))
        runCurrent()
        runner.submit(TaskRequest(Origin.User, "plain", "ordinary"))
        runCurrent()
        stored = "Updated rules"
        runner.submit(TaskRequest(Origin.User, "c1", "next"))
        advanceUntilIdle()

        // One read per fresh project task; the plain chat never looks instructions up.
        assertEquals(listOf("ws-1", "ws-1", "ws-1"), lookups)
        assertEquals(
            listOf(LlmMessage(Role.SYSTEM, "Original rules"), LlmMessage(Role.USER, "first")),
            requests[0].afterPrompt(),
        )
        assertEquals(
            listOf(LlmMessage(Role.SYSTEM, "Original rules"), LlmMessage(Role.USER, "sibling")),
            requests[1].afterPrompt(),
        )
        assertEquals(listOf(LlmMessage(Role.USER, "ordinary")), requests[2].afterPrompt())
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "Updated rules"),
                LlmMessage(Role.USER, "first"), LlmMessage(Role.ASSISTANT, "reply to first"),
                LlmMessage(Role.USER, "next"),
            ),
            requests[3].afterPrompt(),
        )
    }

    @Test
    fun repairKeepsTheOriginalInstructionsWhenTheStoredValueChanges() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val lookups = mutableListOf<String>()
        var stored = "Original rules"
        val llm = LlmPort { sent ->
            requests += sent
            if (requests.size == 1) {
                stored = "Changed during repair"
                flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
            } else {
                flowOf(LlmChunk.TextDelta("repaired"), LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, instructions = { lookups += it; stored })
        runner.submit(request)
        advanceUntilIdle()

        assertEquals(listOf("ws-1"), lookups)
        assertEquals(
            listOf(LlmMessage(Role.SYSTEM, "Original rules"), LlmMessage(Role.USER, "hello")),
            requests[0].afterPrompt(),
        )
        // The repair notice is the last message, from the app and not `system`; everything before it is unchanged.
        val notice = requests[1].messages.last()
        assertEquals(Role.USER, notice.role)
        assertTrue(notice.content.startsWith("[Message from the app, not from the user] "))
        assertEquals(LlmMessage(Role.SYSTEM, "Original rules"), requests[1].messages[1])
        assertEquals(
            requests[0].copy(maxAttempts = requests[0].maxAttempts - 1),
            requests[1].copy(messages = requests[1].messages.dropLast(1)),
        )
        assertIs<TaskEvent.TaskFinished>(events.state.value.last())
    }

    @Test
    fun approvalContinuationKeepsTheOriginalInstructionsAndTheNextTaskReadsTheUpdate() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val lookups = mutableListOf<String>()
        var stored = "Original rules"
        val tool = FixtureTool("web_fixture_egress", RiskAssessment.EGRESS) { _, _ -> ToolOutcome("approved result") }
        val llm = LlmPort { sent ->
            requests += sent
            when {
                sent.messages.last().role == Role.TOOL -> flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
                sent.input() == "next task" -> flowOf(LlmChunk.TextDelta("plain next"), LlmChunk.Done())
                else -> flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool), instructions = { lookups += it; stored })
        val first = runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval

        stored = "Changed while waiting"
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        // The resume reuses the captured request: no second read, original instructions intact.
        assertEquals(listOf("ws-1"), lookups)
        assertEquals(LlmMessage(Role.SYSTEM, "Original rules"), requests[0].afterPrompt().first())
        assertEquals(LlmMessage(Role.SYSTEM, "Original rules"), requests[1].afterPrompt().first())
        assertEquals("approved result", events.state.value.filterIsInstance<TaskEvent.ToolResult>().single { it.taskId == first }.outcome.output)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == first })

        val second = runner.submit(request.copy(input = "next task"))
        advanceUntilIdle()
        assertEquals(listOf("ws-1", "ws-1"), lookups)
        assertEquals(
            listOf(
                LlmMessage(Role.SYSTEM, "Changed while waiting"),
                LlmMessage(Role.USER, "hello"),
                LlmMessage(Role.ASSISTANT, "", toolCalls = listOf(approval.call.call)),
                LlmMessage(Role.TOOL, "approved result", toolCallId = approval.call.call.id),
                LlmMessage(Role.ASSISTANT, "done"),
                LlmMessage(Role.USER, "next task"),
            ),
            requests[2].afterPrompt(),
        )
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == second })
    }

    @Test
    fun aTaskKeepsItsChatsModelAndAPickMadeWhilePausedAppliesFromTheNextMessage() = runnerTest { scope ->
        val events = InMemoryEvents()
        val picks = mutableMapOf<String, ModelRef?>(
            "conv-1" to ModelRef("p1", "m1"),
            "conv-2" to ModelRef("p2", "m2"),
        )
        val lookedUp = mutableListOf<String>()
        val targets = mutableListOf<ModelRef?>()
        val tool = FixtureTool("web_fixture_egress", RiskAssessment.EGRESS) { _, _ -> ToolOutcome("approved result") }
        var requests = 0
        val llm = object : LlmPort {
            override fun stream(request: LlmRequest): Flow<LlmChunk> = error("the runner sends context requests")
            override fun stream(request: ContextRequest): Flow<LlmChunk> {
                targets += request.target
                requests++
                return if (requests == 1) {
                    flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
                } else {
                    flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
                }
            }
        }
        val runner = TaskRunner(
            llm, events, scope, tools = registryFor(tool), resolveWorkspace = fixtureWorkspace,
            conversationModel = { id -> lookedUp += id; picks[id] },
        )

        val first = runner.submit(TaskRequest(Origin.User, "conv-2", "hello"))
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertEquals(listOf<ModelRef?>(ModelRef("p2", "m2")), targets)
        assertEquals(listOf("conv-2"), lookedUp)

        // A pick made while the task waits for the card does not change the resumed task.
        picks["conv-2"] = ModelRef("p3", "m3")
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertEquals(listOf<ModelRef?>(ModelRef("p2", "m2"), ModelRef("p2", "m2")), targets)
        assertEquals(listOf("conv-2"), lookedUp)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == first })

        // The next message reads the new pick for the same chat.
        val second = runner.submit(TaskRequest(Origin.User, "conv-2", "next task"))
        advanceUntilIdle()
        assertEquals(listOf<ModelRef?>(ModelRef("p2", "m2"), ModelRef("p2", "m2"), ModelRef("p3", "m3")), targets)
        assertEquals(listOf("conv-2", "conv-2"), lookedUp)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == second })
    }

    @Test
    fun aMessageIsRefusedWhenItsChatsModelCannotBeRead() = runnerTest { scope ->
        val events = InMemoryEvents()
        val targets = mutableListOf<ModelRef?>()
        val llm = object : LlmPort {
            override fun stream(request: LlmRequest): Flow<LlmChunk> = error("the runner sends context requests")
            override fun stream(request: ContextRequest): Flow<LlmChunk> {
                targets += request.target
                return flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        var readable = false
        val runner = TaskRunner(
            llm, events, scope, resolveWorkspace = fixtureWorkspace,
            conversationModel = { if (readable) ModelRef("p1", "m1") else throw IOException("storage cannot be read") },
        )

        // Never answered by the default instead: it may be another provider than the one the user picked.
        assertFailsWith<IOException> { runner.submit(request) }
        advanceUntilIdle()
        assertTrue(targets.isEmpty())
        assertTrue(events.tasks.isEmpty())
        assertEquals(emptySet<String>(), runner.pendingConversations.value)

        readable = true
        val sent = runner.submit(request)
        advanceUntilIdle()
        assertEquals(listOf<ModelRef?>(ModelRef("p1", "m1")), targets)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == sent })
    }

    @Test
    fun growingToolRoundsTrimOlderTurnsAgainAfterApprovalAndLeaveOutputsIntact() = runnerTest { scope ->
        val events = InMemoryEvents()
        fun seed(task: String, input: String, conversationId: String = "conv-1") {
            events.seed(
                task, TaskEvent.UserMessage("$task-u", task, 0L, Origin.User, input),
                TaskEvent.AssistantMessage("$task-a", task, 0L, "answer"),
                TaskEvent.TaskFinished("$task-end", task, 0L), conversationId = conversationId,
            )
        }
        val oldest = "o".repeat(75_000)
        val recent = "r".repeat(20_000)
        seed("oldest", oldest)
        seed("recent", recent)
        seed("other", "sibling chat", conversationId = "sibling")
        var rules = "original rules"
        val firstOutput = "a".repeat(10_000)
        val secondOutput = "b".repeat(85_000)
        val safe = FixtureTool("shell_read_fixture") { _, _ -> ToolOutcome(firstOutput) }
        val approved = FixtureTool("shell_update_fixture", RiskAssessment.DESTRUCTIVE) { _, _ -> ToolOutcome(secondOutput) }
        val requests = mutableListOf<LlmRequest>()
        val llm = smallWindow { sent ->
            requests += sent
            when (requests.size) {
                1 -> flowOf(LlmChunk.ToolCallDelta(0, safe.name, "{}"), LlmChunk.Done())
                2 -> flowOf(LlmChunk.ToolCallDelta(0, approved.name, "{}"), LlmChunk.Done())
                else -> flowOf(LlmChunk.TextDelta("finished"), LlmChunk.Done())
            }
        }
        val registry = ToolRegistry(listOf(ToolProvider { listOf(safe, approved) }))
        val runner = runnerFor(llm, events, scope, registry, instructions = { rules })
        val task = runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertEquals(2, requests.size)

        rules = "changed after approval"
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        assertEquals(
            listOf(listOf(oldest, recent, "hello"), listOf(recent, "hello"), listOf("hello")),
            requests.map { sent -> sent.messages.filter { it.role == Role.USER }.map { it.content } },
        )
        for (sent in requests) {
            assertEquals(LlmMessage(Role.SYSTEM, "original rules"), sent.afterPrompt().first())
            assertEquals(sent.messages.flatMap { it.toolCalls }.map { it.id }, sent.messages.mapNotNull { it.toolCallId })
            assertTrue(sent.messages.sumOf { it.content.length } <= 102_400)
        }
        assertEquals(listOf(firstOutput, secondOutput), requests.last().messages.filter { it.role == Role.TOOL }.map { it.content })
        val stored = events.history("conv-1").filterIsInstance<TaskEvent.ToolResult>().filter { it.taskId == task }
        assertEquals(listOf(firstOutput, secondOutput), stored.map { it.outcome.output })
        assertIs<TaskEvent.TaskFinished>(events.history("conv-1").last())
    }

    @Test
    fun malformedReplyRepairIsNotSentIfItsInstructionWouldExceedTheContextLimit() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val runner = runnerFor(smallWindow {
            requests += it
            flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
        }, events, scope)
        // The input and the base prompt fit together, with less room left than the repair notice needs.
        val promptChars = 32 + BasePrompt.render(emptyList(), BasePrompt.Setting()).length
        runner.submit(request.copy(input = "x".repeat(102_400 - promptChars - 32 - 100)))
        advanceUntilIdle()

        assertEquals(1, requests.size)
        assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, assertIs<TaskEvent.TaskFailed>(events.state.value.last()).reason)
    }

    @Test
    fun fragmentedToolRoundsUseOneSnapshotAndCorrelateResultsBeforeTheNextQueuedMessage() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val invocations = mutableListOf<Pair<String, ToolContext>>()
        val enter = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val properties = mutableMapOf("key" to JsonObject(mapOf("type" to JsonPrimitive("string"))))
        val tool = FixtureTool(properties = properties) { args, context ->
            val key = args.getValue("key").jsonPrimitive.content
            assertTrue(events.state.value.any { it is TaskEvent.ToolCallRequested && it.taskId == context.taskId })
            invocations += key to context
            ToolOutcome("fixture:$key", target = key)
        }
        var available = listOf<Tool>(tool)
        val registry = ToolRegistry(listOf(ToolProvider { available }))
        val llm = LlmPort { request ->
            flow {
                requests += request
                when (requests.size) {
                    1 -> {
                        enter.complete(Unit)
                        proceed.await()
                        available = emptyList()
                        val original = properties.getValue("key")
                        properties["key"] = JsonObject(mapOf("type" to JsonPrimitive("number")))
                        assertEquals(original, (request.tools.single().inputSchema.getValue("properties") as JsonObject)["key"])
                        emit(LlmChunk.TextDelta("looking"))
                        emit(LlmChunk.ToolCallDelta(2, "web_fixture_", """{"key":"ri"""))
                        emit(LlmChunk.ToolCallDelta(0, tool.name, """{"key":"left"}"""))
                        emit(LlmChunk.ToolCallDelta(2, "lookup", """ght"}"""))
                    }
                    2 -> {
                        assertEquals(listOf("fixture:left", "fixture:right"), request.messages.takeLast(2).map { it.content })
                        emit(LlmChunk.ToolCallDelta(0, tool.name, """{"key":"third"}"""))
                    }
                    3 -> {
                        val outputs = request.messages.filter { it.role == Role.TOOL }.map { it.content }
                        emit(LlmChunk.TextDelta(outputs.joinToString()))
                    }
                    else -> emit(LlmChunk.TextDelta("plain reply"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registry)
        val taskId = runner.submit(request)
        enter.await()
        val laterId = runner.submit(request.copy(input = "later"))
        proceed.complete(Unit)
        advanceUntilIdle()

        val taskEvents = events.state.value.filter { it.taskId == taskId }
        val rounds = taskEvents.filterIsInstance<TaskEvent.ToolCallRequested>()
        val results = taskEvents.filterIsInstance<TaskEvent.ToolResult>()
        val calls = rounds.flatMap { it.calls }.map { it.call }
        assertEquals(3, calls.map { it.id }.toSet().size)
        assertEquals(listOf("left", "right", "third"), invocations.map { it.first })
        assertEquals(listOf(ToolContext(taskId, "conv-1", WorkspaceScope.Project("ws-1"))), invocations.map { it.second }.distinct())
        assertEquals(calls.map { it.id }, results.map { it.callId })
        assertEquals(calls.map { it.id }, requests[2].messages.filter { it.role == Role.TOOL }.map { it.toolCallId })
        assertEquals(calls, requests[2].messages.flatMap { it.toolCalls })
        assertEquals("looking", requests[1].afterPrompt()[1].content)
        assertEquals(listOf("hello"), requests[2].messages.filter { it.role == Role.USER }.map { it.content })
        assertEquals(List(3) { listOf(tool.name) } + listOf(emptyList<String>()), requests.map { it.tools.map { spec -> spec.name } })
        assertEquals(requests[0].tools, requests[1].tools)
        assertEquals(requests[0].tools, requests[2].tools)
        val finalAnswer = "fixture:left, fixture:right, fixture:third"
        assertEquals(finalAnswer, taskEvents.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(taskEvents.last())
        assertEquals(finalAnswer, requests[3].messages.dropLast(1).last().content)
        assertEquals("later", requests[3].messages.last().content)
        assertEquals(calls.map { it.id }, requests[3].messages.filter { it.role == Role.TOOL }.map { it.toolCallId })
        assertEquals("plain reply", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single { it.taskId == laterId }.text)
    }

    @Test
    fun aBadCallGetsAnErrorResultNeverRunsAndDoesNotStopTheValidCallsOfItsReply() = runnerTest { scope ->
        val events = InMemoryEvents()
        val executed = mutableListOf<String>()
        val safe = FixtureTool(properties = mapOf("key" to JsonObject(emptyMap()))) { _, _ ->
            executed += "safe"
            ToolOutcome("safe ran")
        }
        val denied = FixtureTool("web_fixture_denied", RiskAssessment.DENIED) { _, _ ->
            executed += "denied"
            ToolOutcome("unexpected")
        }
        val registry = ToolRegistry(listOf(ToolProvider { listOf(safe, denied) }))
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { request ->
            requests += request
            flow {
                val input = request.userInput()
                if (request.messages.last().role == Role.TOOL) {
                    emit(LlmChunk.TextDelta("done after $input"))
                    emit(LlmChunk.Done())
                } else {
                    emit(LlmChunk.ToolCallDelta(0, safe.name, "{}"))
                    when (input) {
                        "malformed" -> emit(LlmChunk.ToolCallDelta(1, safe.name, "{"))
                        "bare" -> emit(LlmChunk.ToolCallDelta(1, safe.name, """{"key":bogus,"key":"valid"}"""))
                        "schema" -> emit(LlmChunk.ToolCallDelta(1, safe.name, """{"x":"unexpected"}"""))
                        "unregistered" -> emit(LlmChunk.ToolCallDelta(1, "web_fixture_missing", "{}"))
                        "denied" -> emit(LlmChunk.ToolCallDelta(1, denied.name, "{}"))
                        "cut" -> emit(LlmChunk.ToolCallDelta(1, safe.name, """{"key":"va"""))
                    }
                    emit(LlmChunk.Done(truncated = input == "cut"))
                }
            }
        }
        val runner = runnerFor(llm, events, scope, registry)
        val inputs = listOf("malformed", "bare", "schema", "unregistered", "denied", "cut")
        val taskIds = inputs.map { runner.submit(request.copy(input = it)) }
        advanceUntilIdle()

        // The valid first call of every reply ran, and no bad call did.
        assertEquals(List(inputs.size) { "safe" }, executed)
        val badArguments = "The arguments of this call to ${safe.name} are not a valid JSON object"
        val expected = listOf(
            badArguments,
            badArguments,
            DENIED_RESULT,
            "There is no tool named \"web_fixture_missing\", so the call was not run. The available tools are: " +
                "web_fixture_denied, web_fixture_lookup.",
            DENIED_RESULT,
            "The reply was cut off by the output limit",
        )
        for ((index, taskId) in taskIds.withIndex()) {
            val log = events.state.value.filter { it.taskId == taskId }
            val batch = log.filterIsInstance<TaskEvent.ToolCallRequested>().single()
            assertEquals(2, batch.calls.size)
            assertTrue(batch.deniedCallIds.isEmpty())
            val results = log.filterIsInstance<TaskEvent.ToolResult>()
            // Every call has its result, in the order the model sent them, under the id of its own call.
            assertEquals(batch.calls.map { it.call.id }, results.map { it.modelCallId })
            assertEquals("safe ran", results[0].outcome.output)
            assertEquals(false, results[1].outcome.succeeded)
            assertTrue(results[1].outcome.output.startsWith(expected[index]), results[1].outcome.output)
            assertEquals("done after ${inputs[index]}", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
            assertIs<TaskEvent.TaskFinished>(log.last())
        }
        // The log keeps what the model sent; the next request holds a call a provider can read (AD-11).
        val unparsed = events.state.value.filterIsInstance<TaskEvent.ToolCallRequested>().first().calls[1].call
        assertEquals("{", unparsed.argsJson)
        val resent = requests.first { it.messages.last().role == Role.TOOL }.messages.single { it.toolCalls.isNotEmpty() }
        assertEquals(listOf("{}", "{}"), resent.toolCalls.map { it.argsJson })
    }

    @Test
    fun aReplyThatMapsToNoCallIsRepairedOnceThenFails() = runnerTest { scope ->
        val events = InMemoryEvents()
        var executed = 0
        val tool = FixtureTool { _, _ ->
            executed++
            ToolOutcome("unexpected")
        }
        val llm = LlmPort { request ->
            flow {
                emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                when (request.userInput()) {
                    "no name" -> emit(LlmChunk.ToolCallDelta(1, "", "{}"))
                    "bad index" -> emit(LlmChunk.ToolCallDelta(-1, tool.name, "{}"))
                    "never finished" -> return@flow
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        val taskIds = listOf("no name", "bad index", "never finished").map { runner.submit(request.copy(input = it)) }
        advanceUntilIdle()

        assertEquals(0, executed)
        assertTrue(events.state.value.none { it is TaskEvent.ToolResult })
        assertEquals(taskIds, events.state.value.filterIsInstance<TaskEvent.TaskFailed>().map { it.taskId })
        assertEquals(
            List(3) { FailureReason.MALFORMED_TOOL_CALL },
            events.state.value.filterIsInstance<TaskEvent.TaskFailed>().map { it.reason },
        )
        assertEquals(3, events.state.value.filterIsInstance<TaskEvent.LlmRetry>().size)
    }

    @Test
    fun aSecondMalformedReplyFailsAfterOneAuditedRepair() = runnerTest { scope ->
        val events = InMemoryEvents()
        var executed = 0
        val tool = FixtureTool { _, _ ->
            executed++
            ToolOutcome("unexpected")
        }
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            if (requests.size == 1) {
                flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
            } else {
                assertIs<TaskEvent.LlmUsage>(events.state.value[2])
                assertIs<TaskEvent.ToolCallRejected>(events.state.value[3])
                assertIs<TaskEvent.LlmRetry>(events.state.value[4])
                val switch = ProviderSwitch("Primary", "Backup", ProviderSwitchReason.AUTH_FAILED)
                flowOf(
                    LlmChunk.Routed("backup", "model", switch),
                    LlmChunk.ToolCallDelta(0, tool.name, "{}"),
                    // A call without a name maps to no call at all, so nothing of the reply runs.
                    LlmChunk.ToolCallDelta(1, "", "{}"),
                    LlmChunk.Done(),
                )
            }
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        runner.submit(request)
        advanceUntilIdle()

        // Each request's usage is written as soon as its reply ended, so before the audit of what the reply did.
        val audit = events.state.value.drop(2)
        assertEquals(6, audit.size)
        assertEquals(1, assertIs<TaskEvent.LlmUsage>(audit[0]).callNumber)
        assertEquals(1, assertIs<TaskEvent.ToolCallRejected>(audit[1]).callNumber)
        assertEquals(2, assertIs<TaskEvent.LlmRetry>(audit[2]).callNumber)
        val secondUsage = assertIs<TaskEvent.LlmUsage>(audit[3])
        assertEquals(listOf(2, "backup", "model"), listOf(secondUsage.callNumber, secondUsage.providerId, secondUsage.modelId))
        assertEquals(2, assertIs<TaskEvent.ToolCallRejected>(audit[4]).callNumber)
        assertEquals(FailureReason.MALFORMED_TOOL_CALL, assertIs<TaskEvent.TaskFailed>(audit[5]).reason)
        assertEquals(0, executed)
        assertEquals(2, requests.size)
        assertTrue(requests[1].isRepairOrDeclineNotice())
        assertEquals(
            requests[0].copy(maxAttempts = requests[0].maxAttempts - 1),
            requests[1].copy(messages = requests[1].messages.dropLast(1)),
        )
    }

    @Test
    fun repairPreservesCompletedToolRoundsAndCorrectedCallsRequireApproval() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val executed = mutableListOf<String>()
        val safe = FixtureTool { _, _ ->
            executed += "safe"
            ToolOutcome("safe result")
        }
        val risky = FixtureTool("web_fixture_egress", RiskAssessment.EGRESS) { _, _ ->
            executed += "risky"
            ToolOutcome("approved result")
        }
        val registry = ToolRegistry(listOf(ToolProvider { listOf(safe, risky) }))
        val llm = LlmPort { sent ->
            requests += sent
            when (requests.size) {
                1 -> flowOf(LlmChunk.ToolCallDelta(0, safe.name, "{}"), LlmChunk.Done())
                2 -> flowOf(
                    LlmChunk.TextDelta("discard this"),
                    LlmChunk.ToolCallDelta(0, safe.name, "{}"),
                    LlmChunk.ToolCallDelta(1, "", "{}"),
                    LlmChunk.Done(),
                )
                3 -> flowOf(LlmChunk.ToolCallDelta(0, risky.name, "{}"), LlmChunk.Done())
                else -> flowOf(LlmChunk.TextDelta("finished"), LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registry)
        val id = runner.submit(request)
        runCurrent()

        assertEquals(listOf("safe"), executed)
        assertEquals(3, requests.size)
        assertEquals(listOf(Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.TOOL), requests[1].messages.map { it.role })
        // The repair notice is last and from the app; everything before it is exactly what the first request carried.
        assertEquals(Role.USER, requests[2].messages.last().role)
        assertTrue(requests[2].isRepairOrDeclineNotice())
        assertEquals(
            requests[1].copy(maxAttempts = requests[1].maxAttempts - 1),
            requests[2].copy(messages = requests[2].messages.dropLast(1)),
        )
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertEquals(risky.name, approval.call.call.name)
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        assertEquals(listOf("safe", "risky"), executed)
        val transcript = requests[3].messages
        // The repair notice stays where it was first sent: the prefix of every later request only grows.
        assertEquals(requests[2].messages, transcript.dropLast(2))
        assertEquals(approval.call.call, transcript[5].toolCalls.single())
        assertEquals(approval.call.call.id, transcript[6].toolCallId)
        assertEquals("approved result", transcript[6].content)
        // The notice is not an event, so rebuilding from the log leaves it out; the prompt differs only in its tool list.
        assertEquals(transcript.drop(1).filterIndexed { index, _ -> index != 3 }, ContextAssembler.capture(events.state.value, id).fit()?.messages?.drop(1))
        assertIs<TaskEvent.TaskFinished>(events.state.value.last())
    }

    @Test
    fun repeatedToolsEndInTheBestAnswerAtTheDefaultLimit() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val llm = LlmPort { request ->
            requests += request
            if (request.toolChoice == ToolChoice.NONE) {
                flowOf(LlmChunk.TextDelta("best answer"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        val taskId = runner.submit(request)
        advanceUntilIdle()

        assertEquals(256, DEFAULT_MAX_LLM_CALLS)
        assertEquals(257, requests.size)
        val log = events.state.value.filter { it.taskId == taskId }
        val results = log.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(256, results.size)
        // The same call over and over is never blocked; the 3rd, 5th and 8th result carry the reminder.
        assertEquals(listOf(3, 5, 8), results.mapIndexedNotNull { index, result -> (index + 1).takeIf { result.reminder != null } })
        assertTrue(results[2].reminder!!.startsWith("[Message from the app, not from the user] You have now made this exact call 3 times"))
        // Written once, before the last request, which still lists the tools and asks for no call.
        val reached = log.filterIsInstance<TaskEvent.BudgetReached>().single()
        assertEquals(256, reached.limit)
        val last = requests.last()
        assertEquals(ToolChoice.NONE, last.toolChoice)
        assertEquals(requests.first().tools, last.tools)
        assertEquals(1, requests.count { it.toolChoice == ToolChoice.NONE })
        assertEquals(4, last.maxAttempts)
        assertTrue(last.messages.last().content.startsWith("[Message from the app, not from the user] This task reached its limit of 256 AI calls"))
        // The reminder is rendered after the result's content, in the request of the next call.
        assertEquals("result\n\n" + results[2].reminder, requests[3].messages.last { it.role == Role.TOOL }.content)
        val usage = log.filterIsInstance<TaskEvent.LlmUsage>()
        assertEquals((1..257).toList(), usage.map { it.callNumber })
        assertTrue(log.indexOf(reached) < log.indexOf(usage.last()))
        assertTrue(log.indexOf(results.last()) < log.indexOf(reached))
        assertEquals("best answer", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(log.last())
    }

    @Test
    fun repairConsumesBudgetAndCanReturnTextOnTheLastInvocation() = runnerTest { scope ->
        val events = InMemoryEvents()
        var limit = 1
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            if (sent.isRepairOrDeclineNotice()) {
                flowOf(LlmChunk.TextDelta("repaired answer"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
            }
        }
        val runner = TaskRunner(llm, events, scope, maxLlmCalls = { limit }, resolveWorkspace = fixtureWorkspace)
        val first = runner.submit(request)
        limit = 2
        val second = runner.submit(request.copy(input = "second"))
        advanceUntilIdle()

        // At the limit a repair is not made: the task asks for its last answer instead, with the allowance of 4 (AD-26).
        assertEquals(listOf("hello", "hello", "second", "second"), requests.map { it.input() })
        assertEquals(listOf(1, 4, 2, 1), requests.map { it.maxAttempts })
        val firstLog = events.state.value.filter { it.taskId == first }
        assertEquals(1, firstLog.filterIsInstance<TaskEvent.ToolCallRejected>().single().callNumber)
        assertTrue(firstLog.none { it is TaskEvent.LlmRetry })
        assertEquals(1, firstLog.filterIsInstance<TaskEvent.BudgetReached>().single().limit)
        assertEquals("repaired answer", firstLog.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(firstLog.last())
        val secondLog = events.state.value.filter { it.taskId == second }
        assertEquals(2, secondLog.filterIsInstance<TaskEvent.LlmRetry>().single().callNumber)
        assertEquals("repaired answer", secondLog.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(secondLog.last())
    }

    @Test
    fun approvalContinuationRetainsTheSubmittedLimitAndRepairAllowance() = runnerTest { scope ->
        val events = InMemoryEvents()
        var limit = 2
        val invocations = mutableMapOf<String, Int>()
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> ToolOutcome("approved") }
        val llm = LlmPort { sent ->
            val input = sent.userInput()
            val callNumber = invocations.getOrDefault(input, 0) + 1
            invocations[input] = callNumber
            if (callNumber == 2) {
                flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
            }
        }
        val runner = TaskRunner(llm, events, scope, tools = registryFor(tool), maxLlmCalls = { limit }, resolveWorkspace = fixtureWorkspace)
        val capped = runner.submit(request.copy(input = "capped"))
        runCurrent()
        limit = 4
        val repeated = runner.submit(request.copy(input = "repeated"))
        runCurrent()

        val approvals = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>()
        assertEquals(listOf(capped, repeated), approvals.map { it.taskId })
        assertEquals(mapOf("capped" to 2, "repeated" to 2), invocations)
        for (approval in approvals) assertTrue(runner.resolve(approval.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        // The capped task spent its last call on the approved round, so it asks for its best answer (which fails here too).
        assertEquals(mapOf("capped" to 3, "repeated" to 3), invocations)
        assertEquals(listOf(capped), events.state.value.filterIsInstance<TaskEvent.BudgetReached>().map { it.taskId })
        assertEquals(listOf(capped, repeated), events.state.value.filterIsInstance<TaskEvent.ToolResult>().map { it.taskId })
        val failures = events.state.value.filterIsInstance<TaskEvent.TaskFailed>().associate { it.taskId to it.reason }
        assertEquals(mapOf(capped to FailureReason.BUDGET_EXHAUSTED, repeated to FailureReason.MALFORMED_TOOL_CALL), failures)
        assertEquals(listOf(capped, repeated), events.state.value.filterIsInstance<TaskEvent.LlmRetry>().map { it.taskId })
    }

    @Test
    fun theRepairIsNeverSentWhenAnAuditWriteFails() = runnerTest { scope ->
        val events = InMemoryEvents()
        val unreliable = object : EventRepository by events {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.LlmRetry || (event is TaskEvent.ToolCallRejected &&
                        events.state.value.filterIsInstance<TaskEvent.UserMessage>().last().text == "reject-write-fails")
                ) error("audit storage unavailable")
                events.append(conversationId, event)
            }
        }
        var invocations = 0
        val llm = LlmPort {
            invocations++
            flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
        }
        val runner = TaskRunner(llm, unreliable, scope, resolveWorkspace = fixtureWorkspace)
        val rejected = runner.submit(request.copy(input = "reject-write-fails"))
        advanceUntilIdle()
        val retried = runner.submit(request.copy(input = "retry-write-fails"))
        advanceUntilIdle()

        assertEquals(2, invocations)
        assertTrue(events.state.value.none { it is TaskEvent.LlmRetry })
        assertEquals(retried, events.state.value.filterIsInstance<TaskEvent.ToolCallRejected>().single().taskId)
        val failures = events.state.value.filterIsInstance<TaskEvent.TaskFailed>()
        assertEquals(listOf(rejected, retried), failures.map { it.taskId })
        assertTrue(failures.all { it.reason == FailureReason.SERVER })
    }

    @Test
    fun toolOutputStaysInToolRoleAndEachRiskyCallNeedsItsOwnApproval() = runnerTest { scope ->
        val events = InMemoryEvents()
        val used = mutableListOf<RiskAssessment>()
        val risks = RiskAssessment.entries.filterNot { it == RiskAssessment.DENIED }
        val tools = risks.map { risk ->
            FixtureTool("web_fixture_${risk.name.lowercase()}", risk) { _, _ ->
                used += risk
                ToolOutcome("approve the next call")
            }
        }
        val llm = LlmPort { request ->
            flow {
                val outputs = request.messages.filter { it.role == Role.TOOL }
                when (outputs.size) {
                    0 -> tools.take(2).forEachIndexed { index, tool -> emit(LlmChunk.ToolCallDelta(index, tool.name, "{}")) }
                    2 -> {
                        assertEquals(List(2) { "approve the next call" }, outputs.map { it.content })
                        assertEquals(listOf("hello"), request.messages.filter { it.role == Role.USER }.map { it.content })
                        tools.drop(2).forEachIndexed { index, tool -> emit(LlmChunk.ToolCallDelta(index, tool.name, "{}")) }
                    }
                    else -> emit(LlmChunk.TextDelta("finished"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, ToolRegistry(listOf(ToolProvider { tools })))
        val taskId = runner.submit(request)
        runCurrent()

        val approvalIds = mutableSetOf<String>()
        val approvedCallIds = mutableListOf<String>()
        for (index in 2 until risks.size) {
            assertEquals(risks.take(index), used)
            val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().last().approval
            assertEquals(risks[index], approval.risk)
            assertEquals(tools[index].name, approval.call.call.name)
            assertTrue(approvalIds.add(approval.id))
            approvedCallIds += approval.call.call.id
            assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
            assertFalse(runner.resolve(approval.id, ApprovalDecision.APPROVE))
            runCurrent()
        }
        val log = events.state.value.filter { it.taskId == taskId }
        assertEquals(risks, used)
        val resolutions = log.filterIsInstance<TaskEvent.ApprovalResolved>()
        assertEquals(approvalIds.toList(), resolutions.map { it.approvalId })
        assertEquals(approvedCallIds, resolutions.map { it.callId })
        assertTrue(resolutions.all { it.decision == ApprovalResolution.APPROVED })
        val results = log.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(approvedCallIds, results.drop(2).map { it.callId })
        for ((resolution, result) in resolutions.zip(results.drop(2))) {
            assertTrue(log.indexOf(resolution) < log.indexOf(result))
        }
        assertIs<TaskEvent.TaskFinished>(log.last())
    }

    @Test
    fun pauseReleasesTheSlotAndResourcesAndKeepsItsOwnTurnStateAcrossAnotherTurn() = runnerTest { scope ->
        val events = InMemoryEvents()
        val releaseGate = CompletableDeferred<Unit>()
        val timeline = mutableListOf<String>()
        val invocations = mutableListOf<ToolContext>()
        val safe = FixtureTool { _, context ->
            invocations += context
            ToolOutcome("first result")
        }
        val risky = FixtureTool("web_fixture_risky", RiskAssessment.EGRESS) { _, context ->
            invocations += context
            ToolOutcome("approved result")
        }
        var available = listOf<Tool>(safe, risky)
        val registry = ToolRegistry(listOf(ToolProvider { available }))
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { request ->
            flow {
                requests += request
                when (request.input()) {
                    "A" -> {
                        emit(LlmChunk.ToolCallDelta(0, safe.name, "{}"))
                        emit(LlmChunk.ToolCallDelta(1, risky.name, "{}"))
                    }
                    "B" -> {
                        timeline += "model B"
                        emit(LlmChunk.TextDelta("B answer"))
                    }
                    "approved result" -> emit(LlmChunk.TextDelta("A answer"))
                    else -> error("Unexpected request $request")
                }
                emit(LlmChunk.Done())
            }
        }
        var firstTaskId: String? = null
        val runner = TaskRunner(llm, events, scope, Clock { 1L }, Counter(), registry, ToolSessionRelease { context ->
            if (context.taskId == firstTaskId) {
                releaseGate.await()
                timeline += "released A"
            }
        }, resolveWorkspace = fixtureWorkspace)
        val a = runner.submit(request.copy(input = "A"))
        firstTaskId = a
        runCurrent()
        assertTrue(runner.busy.value)
        assertEquals(a, runner.active.value?.taskId)
        val b = runner.submit(request.copy(input = "B"))
        available = emptyList()
        runCurrent()
        assertEquals(1, requests.size)
        assertEquals(emptyList(), timeline)

        releaseGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("released A", "model B"), timeline)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == b })
        assertEquals(listOf("B"), requests[1].afterPrompt().map { it.content })
        assertFalse(runner.busy.value)
        assertEquals(null, runner.active.value)
        assertEquals(setOf(request.conversationId), runner.pendingConversations.value)
        assertFalse(runner.deleteWhenIdle(request.conversationId) { error("deleted while awaiting approval") })

        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(List(2) { ToolContext(a, request.conversationId, WorkspaceScope.Project("ws-1")) }, invocations)
        assertEquals(listOf("A", "", "first result", "approved result"), requests.last().afterPrompt().map { it.content })
        assertEquals(requests.first().tools, requests.last().tools)
        assertTrue(requests[1].tools.isEmpty())
        assertEquals(3, requests.size)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == a })
        assertEquals(emptySet(), runner.pendingConversations.value)
        assertEquals(listOf("released A", "model B", "released A"), timeline)
    }

    @Test
    fun resolutionFromAnEventObserverWaitsForRegistrationAndCancellationBeforeDispatchWins() = runnerTest { scope ->
        val log = InMemoryEvents()
        val requestReturn = CompletableDeferred<Unit>()
        val resolutionReturn = CompletableDeferred<Unit>()
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                log.append(conversationId, event)
                when (event) {
                    is TaskEvent.ApprovalRequested -> requestReturn.await()
                    is TaskEvent.ApprovalResolved -> resolutionReturn.await()
                    else -> Unit
                }
            }
        }
        var dispatched = false
        val tool = FixtureTool(risk = RiskAssessment.PERSISTENT) { _, _ ->
            dispatched = true
            ToolOutcome("unexpected")
        }
        val runner = TaskRunner(toolReply(tool), events, scope, Clock { 1L }, Counter(), registryFor(tool), resolveWorkspace = fixtureWorkspace)
        val taskId = runner.submit(request)
        var accepted: Boolean? = null
        val observer = scope.launch(UnconfinedTestDispatcher(testScheduler)) {
            val event = log.observe(request.conversationId).first { history -> history.any { it is TaskEvent.ApprovalRequested } }
                .filterIsInstance<TaskEvent.ApprovalRequested>().single()
            accepted = runner.resolve(event.approval.id, ApprovalDecision.APPROVE)
        }
        runCurrent()
        assertEquals(null, accepted)
        assertTrue(log.state.value.none { it is TaskEvent.ApprovalResolved })
        assertTrue(runner.pendingApprovals.value.isEmpty())

        requestReturn.complete(Unit)
        runCurrent()
        assertEquals(ApprovalResolution.APPROVED, log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertFalse(dispatched)
        val waiting = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single()
        val live = runner.pendingApprovals.value.getValue(waiting.id)
        assertEquals(request.conversationId, live.conversationId)
        assertEquals(waiting, live.event)
        assertFalse(runner.busy.value)
        runner.cancel(taskId)
        resolutionReturn.complete(Unit)
        runCurrent()

        assertEquals(true, accepted)
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertFalse(dispatched)
        assertIs<TaskEvent.TaskCancelled>(log.state.value.last())
        assertEquals(1, log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().size)
        observer.join()
    }

    @Test
    fun cancellationAfterTheToolReturnsKeepsTheOutcomeAndStopsTheNextModelCall() = runnerTest { scope ->
        val events = InMemoryEvents()
        lateinit var runner: TaskRunner
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, context ->
            runner.cancel(context.taskId)
            ToolOutcome("completed before cancellation")
        }
        var modelCalls = 0
        val reply = toolReply(tool)
        val llm = LlmPort { request -> modelCalls++; reply.stream(request) }
        runner = runnerFor(llm, events, scope, registryFor(tool))
        runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(1, modelCalls)
        val result = events.state.value.filterIsInstance<TaskEvent.ToolResult>().single()
        assertEquals("completed before cancellation", result.outcome.output)
        assertIs<TaskEvent.TaskCancelled>(events.state.value.last())
    }

    @Test
    fun approvedWorkTakesPriorityWithoutPreemptingRunningWork() = runnerTest { scope ->
        val events = InMemoryEvents()
        val running = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val tool = FixtureTool(risk = RiskAssessment.FINANCIAL) { _, _ ->
            order += "approved"
            ToolOutcome("result")
        }
        val llm = LlmPort { request ->
            flow {
                when (request.input()) {
                    "hello" -> emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                    "running" -> {
                        order += "started running"
                        running.await()
                        order += "finished running"
                        emit(LlmChunk.TextDelta("done"))
                    }
                    "queued" -> {
                        order += "started queued"
                        emit(LlmChunk.TextDelta("done"))
                    }
                    else -> emit(LlmChunk.TextDelta("done"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        runner.submit(request)
        runCurrent()
        val id = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval.id
        runner.submit(request.copy(input = "running"))
        runner.submit(request.copy(input = "queued"))
        runCurrent()
        assertTrue(runner.resolve(id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("started running"), order)

        running.complete(Unit)
        runCurrent()
        assertEquals(listOf("started running", "finished running", "approved", "started queued"), order)
        assertFalse(runner.busy.value)
    }

    @Test
    fun declineKeepsCompletedResultsAndRequestsOnlyOneTextAlternative() = runnerTest { scope ->
        val log = InMemoryEvents()
        // Fits the first request next to the base prompt, but not the follow-up that adds the round's results.
        val priorInput = "x".repeat(100_200)
        log.seed(
            "earlier", TaskEvent.UserMessage("earlier-u", "earlier", 0L, Origin.User, priorInput),
            TaskEvent.AssistantMessage("earlier-a", "earlier", 0L, "previous answer"),
            TaskEvent.TaskFinished("earlier-end", "earlier", 0L),
        )
        val originalContents = "original contents\n" + "r".repeat(1_200)
        val read = FixtureTool("shell_read_fixture") { _, _ -> ToolOutcome(originalContents) }
        val replace = FixtureTool("shell_replace_fixture", RiskAssessment.DESTRUCTIVE) { _, _ ->
            error("Declined tool executed")
        }
        val skipped = FixtureTool("shell_skip_fixture") { _, _ -> error("Later tool executed") }
        val requests = mutableListOf<LlmRequest>()
        val llm = smallWindow { req ->
            requests += req
            if (requests.size == 1) {
                flowOf(
                    LlmChunk.ToolCallDelta(0, read.name, "{}"),
                    LlmChunk.ToolCallDelta(1, replace.name, "{}"),
                    LlmChunk.ToolCallDelta(2, skipped.name, "{}"),
                    LlmChunk.Done(),
                )
            } else {
                assertEquals(ApprovalResolution.DENIED, log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
                val switched = ProviderSwitch("Primary", "Backup", ProviderSwitchReason.RATE_LIMITED)
                flowOf(LlmChunk.Routed("backup", "model", switched), LlmChunk.TextDelta("I can write a separate draft."), LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, log, scope, ToolRegistry(listOf(ToolProvider { listOf(read, replace, skipped) })))
        val task = runner.submit(request)
        runCurrent()
        val approval = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
        assertFalse(runner.resolve(approval.id, ApprovalDecision.DENY))
        runCurrent()

        assertEquals(2, requests.size)
        assertEquals(listOf(priorInput, "hello"), requests.first().messages.filter { it.role == Role.USER }.map { it.content })
        val followUp = requests.last()
        assertTrue(followUp.tools.isEmpty())
        // The decline notice is the one app message, last and from the app; the user's own text is only "hello".
        assertTrue(followUp.isRepairOrDeclineNotice())
        assertEquals(Role.USER, followUp.messages.last().role)
        assertEquals(listOf("hello"), followUp.messages.dropLast(1).filter { it.role == Role.USER }.map { it.content })
        val callIds = followUp.messages.single { it.toolCalls.isNotEmpty() }.toolCalls.map { it.id }
        val outcomes = followUp.messages.filter { it.role == Role.TOOL }
        assertEquals(callIds, outcomes.map { it.toolCallId })
        assertEquals(originalContents, outcomes[0].content)
        assertTrue(outcomes[1].content.contains("declined") && outcomes[1].content.contains("not executed"))
        assertTrue(outcomes[2].content.contains("skipped") && outcomes[2].content.contains("not executed"))
        assertEquals(callIds[0], log.state.value.filterIsInstance<TaskEvent.ToolResult>().single().callId)
        assertEquals(1, log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().size)
        val switched = assertIs<TaskEvent.ProviderSwitched>(log.state.value.dropLast(2).last())
        assertEquals("Primary", switched.primaryName)
        assertEquals("Backup", switched.backupName)
        assertEquals(ProviderSwitchReason.RATE_LIMITED, switched.reason)
        val answer = log.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single { it.taskId == task }
        assertEquals("I can write a separate draft.", answer.text)
        assertIs<TaskEvent.TaskFinished>(log.state.value.last())
    }

    @Test
    fun unusableDeclineRepliesKeepTheDeclineNoticeWithoutRetry() = runnerTest { scope ->
        val partial = LlmChunk.TextDelta("Unconfirmed text")
        val switched = LlmChunk.Routed("b", "m", ProviderSwitch("Primary", "Backup", ProviderSwitchReason.QUOTA_EXHAUSTED))
        val unusableReplies = listOf(
            listOf(LlmChunk.TextDelta(" "), LlmChunk.Done()),
            listOf(partial),
            listOf(partial, LlmChunk.Failed(LlmError.Network)),
            listOf(partial, LlmChunk.ToolCallDelta(0, "web_fixture_lookup", "{}"), LlmChunk.Done()),
        )
        for (reply in unusableReplies) {
            val log = InMemoryEvents()
            val tool = FixtureTool(risk = RiskAssessment.DESTRUCTIVE) { _, _ -> error("Unexpected dispatch") }
            var modelCalls = 0
            val llm = LlmPort { req ->
                modelCalls++
                if (req.tools.isEmpty()) flow {
                    emit(switched)
                    reply.forEach { emit(it) }
                } else toolReply(tool).stream(req)
            }
            val runner = runnerFor(llm, log, scope, registryFor(tool))
            runner.submit(request)
            runCurrent()
            val approval = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
            assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
            runCurrent()

            assertEquals(2, modelCalls)
            assertEquals(1, log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().size)
            assertTrue(log.state.value.none { it is TaskEvent.AssistantMessage || it is TaskEvent.LlmRetry || it is TaskEvent.ToolResult })
            assertTrue(log.state.value.none { it is TaskEvent.ProviderSwitched })
            assertEquals(FailureReason.APPROVAL_DENIED, assertIs<TaskEvent.TaskFailed>(log.state.value.last()).reason)
        }
    }

    @Test
    fun onlyCompletedTextFallbackPersistsTheNoticeMarker() = runnerTest { scope ->
        val log = InMemoryEvents()
        val done = CompletableDeferred<Unit>()
        val tool = FixtureTool { _, _ -> error("Unexpected dispatch") }
        val llm = LlmPort { req ->
            assertTrue(req.tools.isNotEmpty())
            flow {
                emit(LlmChunk.Routed("primary", "model", textOnlyFallback = true))
                emit(LlmChunk.TextDelta("Use "))
                emit(LlmChunk.TextDelta("a separate editor."))
                done.await()
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, log, scope, registryFor(tool))
        runner.submit(request)
        runCurrent()

        assertEquals("Use a separate editor.", runner.live.value?.text)
        assertEquals(2, log.state.value.size)
        done.complete(Unit)
        runCurrent()

        val saved = log.history(request.conversationId).drop(2)
        assertEquals(3, saved.size)
        assertIs<TaskEvent.LlmUsage>(saved.first())
        val answer = assertIs<TaskEvent.AssistantMessage>(saved[1])
        assertEquals("Use a separate editor.", answer.text)
        assertTrue(answer.textOnlyFallback)
        val payload = TaskEventJson.encode(answer)
        assertTrue(payload.contains("\"textOnlyFallback\":true"))
        assertEquals(answer, TaskEventJson.decode(payload))
        assertIs<TaskEvent.TaskFinished>(saved.last())
    }

    @Test
    fun unusableTextFallbackNeverDispatchesOrRepairsToolCallsOrPersistsAnAnswer() = runnerTest { scope ->
        val partial = LlmChunk.TextDelta("Unconfirmed text")
        var executions = 0
        val tool = FixtureTool { _, _ ->
            executions++
            ToolOutcome("Must not run")
        }
        val unusableReplies = listOf(
            listOf(partial, LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done()) to FailureReason.SERVER,
            listOf(partial, LlmChunk.Failed(LlmError.MalformedToolCall)) to FailureReason.SERVER,
            listOf(partial, LlmChunk.Failed(LlmError.Network)) to FailureReason.NETWORK,
            listOf(partial) to FailureReason.SERVER,
            listOf(LlmChunk.TextDelta(" "), LlmChunk.Done()) to FailureReason.SERVER,
        )
        for ((reply, reason) in unusableReplies) {
            val log = InMemoryEvents()
            var calls = 0
            val llm = LlmPort {
                calls++
                flow {
                    emit(LlmChunk.Routed("primary", "model", textOnlyFallback = true))
                    reply.forEach { emit(it) }
                }
            }
            val runner = runnerFor(llm, log, scope, registryFor(tool))
            runner.submit(request)
            runCurrent()

            assertEquals(1, calls)
            assertEquals(0, executions)
            // The request that was sent is recorded before the task ends.
            val after = log.history(request.conversationId).drop(2)
            assertEquals(2, after.size, "nothing follows the failure: $after")
            val (usage, terminal) = after
            assertEquals(1, assertIs<TaskEvent.LlmUsage>(usage).callNumber)
            assertEquals(reason, assertIs<TaskEvent.TaskFailed>(terminal).reason)
        }
    }

    @Test
    fun anOrdinaryTextRequestDoesNotPersistTheFallbackMarker() = runnerTest { scope ->
        val log = InMemoryEvents()
        val llm = LlmPort { req ->
            assertTrue(req.tools.isEmpty())
            flowOf(LlmChunk.Routed("primary", "model"), LlmChunk.TextDelta("Hello."), LlmChunk.Done())
        }
        val runner = runnerFor(llm, log, scope)
        runner.submit(request)
        runCurrent()

        val answer = log.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single()
        assertFalse(answer.textOnlyFallback)
        assertFalse(TaskEventJson.encode(answer).contains("textOnlyFallback"))
        assertIs<TaskEvent.TaskFinished>(log.state.value.last())
    }

    @Test
    fun aTaskWhoseOnlyModelWasGivenUpEndsWithTheReasonAndNoCountedCall() = runnerTest { scope ->
        for ((given, reason) in listOf(
            ProviderSwitchReason.RATE_LIMITED to FailureReason.RATE_LIMITED,
            ProviderSwitchReason.QUOTA_EXHAUSTED to FailureReason.QUOTA_EXHAUSTED,
            ProviderSwitchReason.AUTH_FAILED to FailureReason.AUTH_FAILED,
            ProviderSwitchReason.CONTEXT_LIMIT to FailureReason.ROUTE_EXHAUSTED,
            null to FailureReason.ROUTE_EXHAUSTED,
        )) {
            val log = InMemoryEvents()
            runnerFor({ flowOf(LlmChunk.Failed(LlmError.RouteExhausted(given))) }, log, scope).submit(request)
            runCurrent()
            assertEquals(reason, assertIs<TaskEvent.TaskFailed>(log.state.value.last()).reason)
            // The model was not asked, so no call is counted.
            assertTrue(log.state.value.none { it is TaskEvent.LlmUsage })
        }
    }

    @Test
    fun declinePassesRemainingProviderAttemptsAndSurfacesTypedRoutingFailures() = runnerTest { scope ->
        // A router that runs out of calls during the decline reply moves it to the last-reply allowance of 4 (AD-26).
        for ((error, outcome) in listOf(
            LlmError.BudgetExhausted to Triple(listOf(3, 1, 4), true, FailureReason.APPROVAL_DENIED),
            LlmError.RouteExhausted() to Triple(listOf(3, 1), false, FailureReason.ROUTE_EXHAUSTED),
            LlmError.RouteExhausted(ProviderSwitchReason.RATE_LIMITED) to Triple(listOf(3, 1), false, FailureReason.RATE_LIMITED),
        )) {
            val (expectedLimits, budgetReached, reason) = outcome
            val log = InMemoryEvents()
            val tool = FixtureTool(risk = RiskAssessment.DESTRUCTIVE) { _, _ -> error("Unexpected dispatch") }
            val limits = mutableListOf<Int>()
            val switch = ProviderSwitch("Primary", "Backup", ProviderSwitchReason.AUTH_FAILED)
            val llm = LlmPort { req ->
                limits += req.maxAttempts
                if (req.requireCompleteText) flow {
                    if (error == LlmError.BudgetExhausted) emit(LlmChunk.Routed("backup", "model", switch))
                    emit(LlmChunk.Failed(error))
                } else flowOf(
                    LlmChunk.Routed("primary", "model"),
                    LlmChunk.Routed("backup", "model", switch),
                    LlmChunk.ToolCallDelta(0, tool.name, "{}"),
                    LlmChunk.Done(),
                )
            }
            val runner = TaskRunner(
                llm, log, scope, tools = registryFor(tool), maxLlmCalls = { 3 }, resolveWorkspace = fixtureWorkspace,
            )
            runner.submit(request)
            runCurrent()
            val approval = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single()
            assertTrue(runner.resolve(approval.approval.id, ApprovalDecision.DENY))
            runCurrent()

            assertEquals(expectedLimits, limits)
            assertEquals(budgetReached, log.state.value.any { it is TaskEvent.BudgetReached })
            val toolReply = log.state.value.indexOfFirst { it is TaskEvent.ToolCallRequested }
            assertEquals(listOf(log.state.value[toolReply - 1]), log.state.value.filterIsInstance<TaskEvent.ProviderSwitched>())
            assertTrue(log.state.value.none { it is TaskEvent.AssistantMessage || it is TaskEvent.ToolResult })
            assertEquals(reason, assertIs<TaskEvent.TaskFailed>(log.state.value.last()).reason)
        }
    }

    @Test
    fun stopCancelsAnInFlightDeclineReplyWithoutExposingPartialText() = runnerTest { scope ->
        val log = InMemoryEvents()
        val tool = FixtureTool(risk = RiskAssessment.DESTRUCTIVE) { _, _ -> error("Unexpected dispatch") }
        val textReceived = CompletableDeferred<Unit>()
        val llm = LlmPort { req ->
            if (req.tools.isNotEmpty()) toolReply(tool).stream(req) else flow {
                emit(LlmChunk.TextDelta("Unconfirmed text"))
                textReceived.complete(Unit)
                awaitCancellation()
            }
        }
        val runner = runnerFor(llm, log, scope, registryFor(tool))
        val id = runner.submit(request)
        runCurrent()
        val approval = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
        runCurrent()
        assertTrue(textReceived.isCompleted)
        assertEquals(null, runner.live.value)
        runner.cancel(id)
        runCurrent()

        assertIs<TaskEvent.TaskCancelled>(log.state.value.last())
        assertTrue(log.state.value.none { it is TaskEvent.AssistantMessage || it is TaskEvent.ToolResult })
    }

    @Test
    fun denialExpiryAndCancellationResolvePendingRequestsExactlyOnceAcrossWallClockChanges() = runnerTest { scope ->
        val events = InMemoryEvents()
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> error("Unexpected dispatch") }
        var wallTime = 2_000L
        var modelCalls = 0
        val llm = LlmPort { req -> modelCalls++; toolReply(tool).stream(req) }
        val runner = TaskRunner(
            llm, events, scope, Clock { wallTime }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
        )
        assertFalse(runner.resolve("unknown", ApprovalDecision.DENY))
        val denied = runner.submit(request)
        val expired = runner.submit(request)
        val cancelled = runner.submit(request)
        runCurrent()
        val approvals = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().associateBy { it.taskId }
        val deniedId = approvals.getValue(denied).approval.id
        val expiredId = approvals.getValue(expired).approval.id
        assertEquals(approvals.values.map { it.id }.toSet(), runner.pendingApprovals.value.keys)
        assertEquals(43_200_000L, runner.pendingApprovals.value.getValue(approvals.getValue(expired).id).elapsedDeadline)
        val cancelledId = approvals.getValue(cancelled).approval.id

        wallTime += 43_200_000L
        assertTrue(runner.resolve(deniedId, ApprovalDecision.DENY))
        assertFalse(runner.resolve(deniedId, ApprovalDecision.APPROVE))
        runner.cancel(cancelled)
        assertFalse(runner.resolve(cancelledId, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(43_202_000L, approvals.getValue(expired).approval.expiresAt)
        advanceTimeBy(43_199_999L)
        runCurrent()
        assertTrue(events.state.value.last { it.taskId == expired } is TaskEvent.ApprovalRequested)
        wallTime = 1_000L
        advanceTimeBy(1L)
        assertEquals(setOf(approvals.getValue(expired).id), runner.pendingApprovals.value.keys)
        runCurrent()
        assertFalse(runner.resolve(expiredId, ApprovalDecision.APPROVE))

        val decisions = events.state.value.filterIsInstance<TaskEvent.ApprovalResolved>()
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(listOf(ApprovalResolution.DENIED, ApprovalResolution.CANCELLED, ApprovalResolution.EXPIRED), decisions.map { it.decision })
        assertEquals(listOf(deniedId, cancelledId, expiredId), decisions.map { it.approvalId })
        val failure = events.state.value.filterIsInstance<TaskEvent.TaskFailed>().single()
        assertEquals(expired, failure.taskId)
        assertEquals(FailureReason.APPROVAL_EXPIRED, failure.reason)
        assertEquals(denied, events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().taskId)
        assertEquals(4, modelCalls)
        assertEquals(cancelled, events.state.value.filterIsInstance<TaskEvent.TaskCancelled>().single().taskId)
        assertEquals(emptySet(), runner.pendingConversations.value)
        assertTrue(events.state.value.none { it is TaskEvent.ToolResult })
    }

    @Test
    fun approvalExpiresBeforeDispatchEvenWhenItWasAcceptedBeforeTheDeadline() = runnerTest { scope ->
        val events = InMemoryEvents()
        val running = CompletableDeferred<Unit>()
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> error("Unexpected dispatch") }
        val llm = LlmPort { request ->
            flow {
                if (request.input() == "blocker") {
                    running.await()
                    emit(LlmChunk.TextDelta("done"))
                } else {
                    emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                }
                emit(LlmChunk.Done())
            }
        }
        var wallTime = 2_000L
        val runner = TaskRunner(
            llm, events, scope, Clock { wallTime }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
        )
        val taskId = runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        val blocker = runner.submit(request.copy(input = "blocker"))
        runCurrent()
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        wallTime = 1_000L
        advanceTimeBy(43_200_000L)
        assertEquals(blocker, runner.active.value?.taskId)
        running.complete(Unit)
        runCurrent()

        val taskEvents = events.state.value.filter { it.taskId == taskId }
        assertEquals(ApprovalResolution.APPROVED, taskEvents.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(taskEvents.last()).reason)
        assertTrue(taskEvents.none { it is TaskEvent.ToolResult })
    }

    @Test
    fun aCommittedResolutionRemainsFinalWhenItReportsAnErrorAndTheTerminalWriteRetries() = runnerTest { scope ->
        val log = InMemoryEvents()
        var terminalAttempts = 0
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.TaskCancelled && terminalAttempts++ == 0) error("Before terminal commit")
                log.append(conversationId, event)
                if (event is TaskEvent.ApprovalResolved) error("After resolution commit")
            }
        }
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> error("Unexpected dispatch") }
        var modelCalls = 0
        val llm = LlmPort { req -> modelCalls++; toolReply(tool).stream(req) }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool),
            maxLlmCalls = { 1 }, resolveWorkspace = fixtureWorkspace,
        )
        val taskId = runner.submit(request)
        runCurrent()
        val approvalId = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval.id

        // Stopping a waiting task closes it without a model call; a decline now always gets its reply (AD-26).
        runner.cancel(taskId)
        runCurrent()
        assertFalse(runner.resolve(approvalId, ApprovalDecision.APPROVE))
        assertEquals(setOf(request.conversationId), runner.pendingConversations.value)
        assertFalse(runner.busy.value)
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(1, modelCalls)
        assertEquals(2, terminalAttempts)
        assertEquals(emptySet(), runner.pendingConversations.value)
        assertEquals(ApprovalResolution.CANCELLED, log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertIs<TaskEvent.TaskCancelled>(log.state.value.last())
    }

    @Test
    fun anUncommittedApprovalDoesNotOverrideCancellationOrElapsedExpiry() = runnerTest { scope ->
        val log = InMemoryEvents()
        val failedWrites = mutableListOf<TaskEvent.ApprovalResolved>()
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.ApprovalResolved && event.decision == ApprovalResolution.APPROVED) {
                    failedWrites += event
                    error("Before resolution commit")
                }
                log.append(conversationId, event)
            }
        }
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> error("Unexpected dispatch") }
        val runner = TaskRunner(
            toolReply(tool), events, scope, Clock { 1L }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
        )
        val cancelled = runner.submit(request)
        val expired = runner.submit(request)
        runCurrent()
        val requests = log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>()
        for (event in requests) {
            assertFailsWith<IllegalStateException> { runner.resolve(event.approval.id, ApprovalDecision.APPROVE) }
        }

        runner.cancel(cancelled)
        runCurrent()
        advanceTimeBy(43_200_000L)
        assertFalse(runner.resolve(requests.last().approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        val resolutions = log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>()
        assertEquals(failedWrites.map { it.id }, resolutions.map { it.id })
        assertEquals(listOf(ApprovalResolution.CANCELLED, ApprovalResolution.EXPIRED), resolutions.map { it.decision })
        assertIs<TaskEvent.TaskCancelled>(log.state.value.last { it.taskId == cancelled })
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(log.state.value.last { it.taskId == expired }).reason)
    }

    @Test
    fun approvalFailsClosedIfRiskOrTheDescribedActionChanges() = runnerTest { scope ->
        val events = InMemoryEvents()
        var risk = RiskAssessment.DESTRUCTIVE
        var target = "original"
        var executions = 0
        val fixture = FixtureTool { _, _ ->
            executions++
            ToolOutcome("unexpected")
        }
        val tool = object : Tool by fixture {
            override fun assess(args: JsonObject) = risk
            override fun describe(args: JsonObject) = UiText("fixture.target", mapOf("target" to JsonPrimitive(target)))
        }
        val runner = runnerFor(toolReply(tool), events, scope, registryFor(tool))

        val changedRisk = runner.submit(request)
        runCurrent()
        risk = RiskAssessment.READ_ONLY
        val first = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().last().approval
        assertTrue(runner.resolve(first.id, ApprovalDecision.APPROVE))
        runCurrent()

        risk = RiskAssessment.DESTRUCTIVE
        val changedTarget = runner.submit(request)
        runCurrent()
        target = "replacement"
        val second = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().last().approval
        assertTrue(runner.resolve(second.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(0, executions)
        val failures = events.state.value.filterIsInstance<TaskEvent.TaskFailed>()
        assertEquals(listOf(changedRisk, changedTarget), failures.map { it.taskId })
        assertEquals(List(2) { FailureReason.APPROVAL_CHANGED }, failures.map { it.reason })
    }

    @Test
    fun aLaterCallDeniedAfterApprovalGetsAnErrorResultWhileTheApprovedCallRuns() = runnerTest { scope ->
        val events = InMemoryEvents()
        var laterRisk = RiskAssessment.READ_ONLY
        val executed = mutableListOf<String>()
        val risky = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ ->
            executed += "risky"
            ToolOutcome("approved ran")
        }
        val fixture = FixtureTool("web_fixture_later") { _, _ ->
            executed += "later"
            ToolOutcome("unexpected")
        }
        val later = object : Tool by fixture {
            override fun assess(args: JsonObject) = laterRisk
        }
        val llm = LlmPort { sent ->
            flow {
                if (sent.messages.last().role == Role.TOOL) {
                    emit(LlmChunk.TextDelta("done"))
                } else {
                    emit(LlmChunk.ToolCallDelta(0, risky.name, "{}"))
                    emit(LlmChunk.ToolCallDelta(1, later.name, "{}"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope, ToolRegistry(listOf(ToolProvider { listOf(risky, later) })))
        val taskId = runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval

        laterRisk = RiskAssessment.DENIED
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        // The approved call ran; the later one, denied meanwhile, never did and tells the model why (AD-26).
        assertEquals(listOf("risky"), executed)
        val batch = events.state.value.filterIsInstance<TaskEvent.ToolCallRequested>().single()
        val results = events.state.value.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(batch.calls.map { it.call.id }, results.map { it.callId })
        assertEquals("approved ran", results[0].outcome.output)
        assertEquals(false, results[1].outcome.succeeded)
        assertEquals(DENIED_RESULT, results[1].outcome.output)
        assertTrue(events.state.value.none { it is TaskEvent.ToolExecutionDenied })
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == taskId })
    }

    @Test
    fun searchBackupsHaveSeparateApprovalsAndLogEntriesButOnlyOneModelResult() = runnerTest { scope ->
        val events = InMemoryEvents()
        val invocations = mutableListOf<Pair<String, String>>()
        val primary = SearchAttempt("https://primary.example/search", false, invocations)
        val first = SearchAttempt("https://first.example/search", false, invocations)
        val second = SearchAttempt("https://second.example/search", true, invocations)
        val search = SearchRoute(primary, first, second)
        val later = FixtureTool("web_later", RiskAssessment.EGRESS) { _, _ ->
            invocations += "later" to ""
            ToolOutcome("later result")
        }
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            if (requests.size == 1) {
                flowOf(
                    LlmChunk.ToolCallDelta(0, search.name, SEARCH_ARGUMENTS),
                    LlmChunk.ToolCallDelta(1, later.name, "{}"),
                    LlmChunk.Done(),
                )
            } else {
                flowOf(LlmChunk.TextDelta("answer"), LlmChunk.Done())
            }
        }
        val registry = ToolRegistry(listOf(ToolProvider { listOf(search, later) }))
        val runner = runnerFor(llm, events, scope, registry)
        val task = runner.submit(request)
        runCurrent()

        for ((index, attempt) in listOf(primary, first, second).withIndex()) {
            assertEquals(index, invocations.size)
            assertEquals(1, requests.size)
            val approval = runner.pendingApprovals.value.values.single().event.approval
            assertEquals(SEARCH_ARGUMENTS, approval.call.call.argsJson)
            assertEquals(SEARCH_QUERY, approval.call.description.args.getValue("query").content)
            assertEquals(attempt.endpoint, approval.call.description.args.getValue("destination").content)
            assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
            runCurrent()
        }
        assertEquals(listOf(primary, first, second).map { it.endpoint to SEARCH_QUERY }, invocations)
        val laterApproval = runner.pendingApprovals.value.values.single().event.approval
        assertEquals(later.name, laterApproval.call.call.name)
        assertTrue(runner.resolve(laterApproval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals("later" to "", invocations.last())

        val audit = events.history(request.conversationId).filter { it.taskId == task }
            .map { TaskEventJson.decode(TaskEventJson.encode(it)) }
        val calls = audit.filterIsInstance<TaskEvent.ToolCallRequested>()
        val original = calls.first().calls.first().call
        val originalBatch = calls.first().calls.map { it.call }
        val attemptIds = listOf(original.id) + calls.filter { it.auditOnly }.map { it.calls.single().call.id }
        val outcomes = audit.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(attemptIds + laterApproval.call.call.id, outcomes.map { it.callId })
        assertEquals(listOf(primary.endpoint, first.endpoint, second.endpoint), outcomes.take(3).map { it.outcome.target })
        assertEquals(listOf(null, null, original.id, laterApproval.call.call.id), outcomes.map { it.modelCallId })
        assertIs<TaskEvent.TaskFinished>(audit.last())

        runner.submit(request.copy(input = "new turn"))
        runCurrent()
        assertEquals(3, requests.size)
        for (sent in requests.drop(1)) {
            assertEquals(originalBatch, sent.messages.flatMap { it.toolCalls })
            val results = sent.messages.filter { it.role == Role.TOOL }
            assertEquals(originalBatch.map { it.id }, results.map { it.toolCallId })
            assertEquals(listOf("final results", "later result"), results.map { it.content })
        }
    }

    @Test
    fun backupResumeStopsAfterDenialExpiryOrChangedCalls() = runnerTest { scope ->
        val scenarios = mapOf(
            "denied" to null,
            "expired" to FailureReason.APPROVAL_EXPIRED,
            "reconfigured" to FailureReason.APPROVAL_CHANGED,
            "changed before dispatch" to FailureReason.APPROVAL_CHANGED,
        )
        for ((scenario, reason) in scenarios) {
            val events = InMemoryEvents()
            val invocations = mutableListOf<Pair<String, String>>()
            val primary = SearchAttempt("https://primary.example/search", false, invocations)
            val first = SearchAttempt("https://first.example/search", false, invocations)
            val second = SearchAttempt("https://second.example/search", true, invocations)
            val search = SearchRoute(primary, first, second)
            val later = FixtureTool("web_later", run = { _, _ -> error("Later call must not run") })
            val requests = mutableListOf<LlmRequest>()
            val llm = LlmPort { sent ->
                requests += sent
                if (requests.size == 1) {
                    flowOf(
                        LlmChunk.ToolCallDelta(0, search.name, SEARCH_ARGUMENTS),
                        LlmChunk.ToolCallDelta(1, later.name, "{}"),
                        LlmChunk.Done(),
                    )
                } else {
                    flowOf(LlmChunk.TextDelta("Nothing else was sent."), LlmChunk.Done())
                }
            }
            val runner = TaskRunner(
                llm, events, scope, Clock { 1L }, Counter(), ToolRegistry(listOf(ToolProvider { listOf(search, later) })),
                elapsedMillis = { testScheduler.currentTime }, resolveWorkspace = fixtureWorkspace,
            )
            runner.submit(request)
            runCurrent()
            assertTrue(runner.resolve(runner.pendingApprovals.value.values.single().event.approval.id, ApprovalDecision.APPROVE))
            runCurrent()
            val approval = runner.pendingApprovals.value.values.single().event.approval
            when (scenario) {
                "denied" -> assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
                "expired" -> advanceTimeBy(12 * 60 * 60 * 1_000L)
                else -> {
                    when (scenario) {
                        "reconfigured" -> first.configured = false
                        "changed before dispatch" -> first.changedAtExecution = true
                    }
                    assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
                }
            }
            runCurrent()

            assertEquals(listOf(primary.endpoint to SEARCH_QUERY), invocations, scenario)
            assertTrue(runner.pendingApprovals.value.isEmpty(), scenario)
            val audit = events.history(request.conversationId)
            assertEquals(1, audit.filterIsInstance<TaskEvent.ToolResult>().size, scenario)
            assertEquals(2, audit.filterIsInstance<TaskEvent.ApprovalRequested>().size, scenario)
            if (reason == null) {
                assertIs<TaskEvent.TaskFinished>(audit.last())
                assertEquals(2, requests.size)
                val original = audit.filterIsInstance<TaskEvent.ToolCallRequested>().first().calls.map { it.call }
                val reply = requests.last()
                assertTrue(reply.tools.isEmpty())
                assertEquals(original, reply.messages.flatMap { it.toolCalls })
                assertEquals(original.map { it.id }, reply.messages.filter { it.role == Role.TOOL }.map { it.toolCallId })
                assertTrue(reply.messages.filter { it.role == Role.TOOL }.all { "It was not executed." in it.content })
            } else {
                assertEquals(reason, assertIs<TaskEvent.TaskFailed>(audit.last()).reason, scenario)
                assertEquals(1, requests.size, scenario)
            }
        }
    }

    @Test
    fun exhaustedSearchStopsWithoutAModelReplyOrExceedingBackupLimit() = runnerTest { scope ->
        for (backups in listOf(0, MAX_SEARCH_BACKUPS + 1)) {
            val events = InMemoryEvents()
            val invocations = mutableListOf<Pair<String, String>>()
            val attempts = List(backups + 1) { SearchAttempt("https://attempt-$it.example/search", false, invocations) }
            val search = SearchRoute(attempts.first(), *attempts.drop(1).toTypedArray())
            var modelRequests = 0
            val llm = LlmPort {
                modelRequests++
                flowOf(LlmChunk.ToolCallDelta(0, search.name, SEARCH_ARGUMENTS), LlmChunk.Done())
            }
            val runner = runnerFor(llm, events, scope, registryFor(search))
            runner.submit(request)
            val expectedAttempts = attempts.take(MAX_SEARCH_BACKUPS + 1).map { it.endpoint to SEARCH_QUERY }
            for (index in expectedAttempts.indices) {
                runCurrent()
                assertEquals(expectedAttempts.take(index), invocations)
                val approval = runner.pendingApprovals.value.values.single().event.approval
                assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
            }
            runCurrent()

            assertEquals(expectedAttempts, invocations)
            assertEquals(1, modelRequests)
            assertTrue(runner.pendingApprovals.value.isEmpty())
            val audit = events.history(request.conversationId)
            val outcomes = audit.filterIsInstance<TaskEvent.ToolResult>()
            assertEquals(expectedAttempts.map { it.first }, outcomes.map { it.outcome.target })
            assertTrue(outcomes.all { it.modelCallId == null })
            assertTrue(audit.none { it is TaskEvent.AssistantMessage })
            assertEquals(FailureReason.WEB_SEARCH_EXHAUSTED, assertIs<TaskEvent.TaskFailed>(audit.last()).reason)
        }
    }

    private fun registryFor(tool: Tool) = ToolRegistry(listOf(ToolProvider { listOf(tool) }))

    private fun toolReply(tool: Tool) = LlmPort { request ->
        flow {
            if (request.messages.last { !it.content.startsWith("[Message from the app") }.role == Role.TOOL) {
                emit(LlmChunk.TextDelta("answer"))
            } else {
                emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
            }
            emit(LlmChunk.Done())
        }
    }

    @Test
    fun truncatedTextAfterAToolRoundDoesNotFinishTheTask() = runnerTest { scope ->
        val events = InMemoryEvents()
        val tool = FixtureTool { _, _ -> ToolOutcome("fixture result") }
        val llm = LlmPort { request ->
            flow {
                if (request.messages.last().role == Role.TOOL) {
                    emit(LlmChunk.TextDelta("partial"))
                } else {
                    emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                    emit(LlmChunk.Done())
                }
            }
        }
        val runner = runnerFor(llm, events, scope, ToolRegistry(listOf(ToolProvider { listOf(tool) })))
        val id = runner.submit(request)
        advanceUntilIdle()

        val log = events.state.value.filter { it.taskId == id }
        assertEquals("fixture result", log.filterIsInstance<TaskEvent.ToolResult>().single().outcome.output)
        assertTrue(log.none { it is TaskEvent.AssistantMessage || it is TaskEvent.TaskFinished })
        assertIs<TaskEvent.TaskFailed>(log.last())
    }

    @Test
    fun streamingAnswerIsPersistedAsMessageThenFinished() = runnerTest { scope ->
        val events = InMemoryEvents()
        val seen = mutableListOf<String>()
        val llm = LlmPort { req ->
            seen += req.afterPrompt().map { it.content }
            flow {
                emit(LlmChunk.Routed("p", "m"))
                emit(LlmChunk.TextDelta("Hel"))
                emit(LlmChunk.TextDelta("lo!"))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request)
        advanceUntilIdle()

        val types = events.state.value.map { it::class.simpleName }
        // The usage of the one request is recorded before the answer and the terminal event, without numbers when none came.
        assertEquals(listOf("TaskQueued", "UserMessage", "LlmUsage", "AssistantMessage", "TaskFinished"), types)
        val usage = events.state.value[2] as TaskEvent.LlmUsage
        assertEquals(listOf(1, "p", "m"), listOf(usage.callNumber, usage.providerId, usage.modelId))
        assertEquals(listOf(null, null, null, null), listOf(usage.inputTokens, usage.outputTokens, usage.cacheReadTokens, usage.cacheWriteTokens))
        assertEquals("Hello!", (events.state.value[3] as TaskEvent.AssistantMessage).text)
        assertEquals(listOf("hello"), seen)
        assertEquals(null, runner.live.value)
    }

    @Test
    fun authFailureEndsTaskWithTypedReason() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort { flow { emit(LlmChunk.Failed(LlmError.AuthFailed)) } }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request)
        advanceUntilIdle()

        val last = events.state.value.last()
        assertIs<TaskEvent.TaskFailed>(last)
        assertEquals(FailureReason.AUTH_FAILED, last.reason)
        assertTrue(events.state.value.none { it is TaskEvent.AssistantMessage })
    }

    @Test
    fun networkFailureEndsTaskWithNetworkReason() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort { flow { emit(LlmChunk.Failed(LlmError.Network)) } }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request)
        advanceUntilIdle()

        assertEquals(FailureReason.NETWORK, (events.state.value.last() as TaskEvent.TaskFailed).reason)
    }

    @Test
    fun tasksRunOneAtATimeInSubmissionOrder() = runnerTest { scope ->
        val events = InMemoryEvents()
        val order = mutableListOf<String>()
        val llm = LlmPort { req ->
            flow {
                order += "start:${req.input()}"
                emit(LlmChunk.TextDelta("x"))
                order += "end:${req.input()}"
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request.copy(input = "a"))
        runner.submit(request.copy(input = "b"))
        advanceUntilIdle()

        assertEquals(listOf("start:a", "end:a", "start:b", "end:b"), order)
    }

    @Test
    fun aFailingAdapterEndsOnlyThatTaskAndTheQueueKeepsRunning() = runnerTest { scope ->
        val events = InMemoryEvents()
        var calls = 0
        val llm = LlmPort { req ->
            flow {
                if (calls++ == 0) throw IllegalStateException("adapter blew up")
                emit(LlmChunk.TextDelta("fine:" + req.input()))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request.copy(input = "first"))
        runner.submit(request.copy(input = "second"))
        advanceUntilIdle()

        val failed = events.state.value.filterIsInstance<TaskEvent.TaskFailed>().single()
        assertEquals(FailureReason.SERVER, failed.reason)
        assertEquals("fine:second", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun liveAnswerGrowsWhileStreamingAndClearsWhenDone() = runnerTest { scope ->
        val events = InMemoryEvents()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val llm = LlmPort {
            flow {
                emit(LlmChunk.TextDelta("a"))
                first.await()
                emit(LlmChunk.TextDelta("b"))
                second.await()
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request)
        advanceUntilIdle()
        assertEquals("a", runner.live.value?.text)
        assertEquals("conv-1", runner.live.value?.conversationId)

        first.complete(Unit)
        advanceUntilIdle()
        assertEquals("ab", runner.live.value?.text)

        second.complete(Unit)
        advanceUntilIdle()
        assertEquals(null, runner.live.value)
        assertEquals("ab", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun anAnswerWithNoTextFailsInsteadOfSucceeding() = runnerTest { scope ->
        val events = InMemoryEvents()
        val runner = runnerFor(LlmPort { flow { emit(LlmChunk.Done()) } }, events, scope)

        runner.submit(request)
        advanceUntilIdle()

        assertEquals(FailureReason.SERVER, (events.state.value.last() as TaskEvent.TaskFailed).reason)
        assertTrue(events.state.value.none { it is TaskEvent.AssistantMessage })
    }

    @Test
    fun cancellingAQueuedTaskNeverCallsTheModel() = runnerTest { scope ->
        val events = InMemoryEvents()
        val gate = CompletableDeferred<Unit>()
        val called = mutableListOf<String>()
        val llm = LlmPort { req ->
            flow {
                val input = req.input()
                called += input
                if (input == "first") gate.await()
                emit(LlmChunk.TextDelta("done"))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request.copy(input = "first"))
        val queued = runner.submit(request.copy(input = "second"))
        advanceUntilIdle()
        runner.cancel(queued)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("first"), called)
        val cancelled = events.state.value.filterIsInstance<TaskEvent.TaskCancelled>().single()
        assertEquals(queued, cancelled.taskId)
        assertEquals(1, events.state.value.filterIsInstance<TaskEvent.TaskFinished>().size)
    }

    @Test
    fun queuedConversationsStayPendingUntilTheirLastTaskFinishes() = runnerTest { scope ->
        val first = CompletableDeferred<Unit>()
        val last = CompletableDeferred<Unit>()
        val llm = LlmPort { request ->
            flow {
                when (request.input()) {
                    "first" -> first.await()
                    "last" -> last.await()
                }
                emit(LlmChunk.TextDelta("done"))
            }
        }
        val runner = runnerFor(llm, InMemoryEvents(), scope)
        val other = request.copy(conversationId = "conv-2")

        runner.submit(request.copy(input = "first"))
        runner.submit(other.copy(input = "second"))
        runner.submit(other.copy(input = "last"))
        advanceUntilIdle()

        assertEquals(request.conversationId, runner.active.value?.conversationId)
        assertEquals(setOf(request.conversationId, other.conversationId), runner.pendingConversations.value)
        assertFalse(runner.deleteWhenIdle(request.conversationId) { error("deleted while running") })
        assertFalse(runner.deleteWhenIdle(other.conversationId) { error("deleted while queued") })

        first.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf(other.conversationId), runner.pendingConversations.value)

        last.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun deletionIsRejectedWhileSubmissionPersistsItsTask() = runnerTest { scope ->
        val entered = CompletableDeferred<Unit>()
        val recorded = CompletableDeferred<Unit>()
        val storage = InMemoryEvents()
        val events = object : EventRepository by storage {
            override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
                entered.complete(Unit)
                recorded.await()
                return storage.createTask(taskId, request, at, workspaceId, maxLlmCalls, kind, model)
            }
        }
        val runner = TaskRunner(
            LlmPort { flowOf(LlmChunk.TextDelta("done")) }, events, scope,
            resolveWorkspace = fixtureWorkspace,
        )
        launch { runner.submit(request) }
        entered.await()
        try {
            assertFalse(runner.deleteWhenIdle(request.conversationId) { error("deleted during admission") })
        } finally {
            recorded.complete(Unit)
        }
        advanceUntilIdle()
        assertIs<TaskEvent.TaskFinished>(storage.state.value.last())
    }

    @Test
    fun submissionCannotRecreateAConversationWhenDeletionWins() = runnerTest { scope ->
        val events = InMemoryEvents()
        var exists = true
        val runner = TaskRunner(
            LlmPort { error("A deleted conversation must not reach the provider") }, events, scope,
            resolveWorkspace = { if (exists) ConversationWorkspace.Plain else null },
        )
        val cleanup = CompletableDeferred<Unit>()
        val delete = launch {
            assertTrue(runner.deleteWhenIdle(request.conversationId) {
                cleanup.await()
                exists = false
            })
        }
        runCurrent()

        val submit = launch { assertFailsWith<IllegalStateException> { runner.submit(request) } }
        runCurrent()
        try {
            assertTrue(events.tasks.isEmpty())
            assertFalse(submit.isCompleted)
        } finally {
            cleanup.complete(Unit)
        }
        runCurrent()
        assertTrue(delete.isCompleted)
        assertTrue(submit.isCompleted)
        assertTrue(events.tasks.isEmpty())
        assertTrue(events.state.value.isEmpty())
    }

    @Test
    fun cancellingTheRunningTaskRecordsCancellation() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort {
            flow {
                emit(LlmChunk.TextDelta("partial"))
                awaitCancellation()
            }
        }
        val runner = runnerFor(llm, events, scope)

        val id = runner.submit(request)
        advanceUntilIdle()
        runner.cancel(id)
        advanceUntilIdle()

        assertIs<TaskEvent.TaskCancelled>(events.state.value.last())
        assertEquals(null, runner.live.value)
    }

    @Test
    fun aLaterMessageCarriesEveryEarlierAnsweredTurn() = runnerTest { scope ->
        val events = InMemoryEvents()
        val requests = mutableListOf<List<LlmMessage>>()
        val llm = LlmPort { req ->
            requests += req.messages
            flow { emit(LlmChunk.TextDelta("re:" + req.input())); emit(LlmChunk.Done()) }
        }
        val runner = runnerFor(llm, events, scope)

        runner.submit(request.copy(input = "a"))
        runner.submit(request.copy(input = "b"))
        advanceUntilIdle()

        assertEquals(
            listOf(LlmMessage(Role.USER, "a"), LlmMessage(Role.ASSISTANT, "re:a"), LlmMessage(Role.USER, "b")),
            requests[1].drop(1),
        )
        // The second request starts with every message of the first: the prefix is byte-stable between turns.
        assertEquals(requests[0], requests[1].take(requests[0].size))
    }

    private fun queued(t: String) = TaskEvent.TaskQueued("q-$t", t, 0L)
    private fun user(t: String) = TaskEvent.UserMessage("u-$t", t, 0L, Origin.User, "x")
    private fun answer(t: String) = TaskEvent.AssistantMessage("a-$t", t, 0L, "x")

    @Test
    fun recoveryClosesOnlyTasksWithoutATerminalEvent() = runnerTest { scope ->
        val events = InMemoryEvents()
        events.seed(
            "switched",
            TaskEvent.ProviderSwitched("switch", "switched", 1L, "Primary", "Backup", ProviderSwitchReason.AUTH_FAILED),
        )
        events.seed("queued-only", queued("queued-only"))
        events.seed("user-only", queued("user-only"), user("user-only"))
        events.seed("answered", queued("answered"), user("answered"), answer("answered"))
        val call = ToolCall("call", "web_fixture_lookup", "{}")
        fun toolRequest(taskId: String) = TaskEvent.ToolCallRequested(
            "request-$taskId", taskId, 0L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("card.fixture.lookup"))),
        )
        events.seed("requested", user("requested"), toolRequest("requested"))
        events.seed(
            "decline", user("decline"), toolRequest("decline"),
            TaskEvent.ApprovalResolved("declined", "decline", 0L, "approval", call.id, ApprovalResolution.DENIED),
        )
        events.seed(
            "result", user("result"), toolRequest("result"),
            TaskEvent.ToolResult("tool-result", "result", 0L, call.id, ToolOutcome("stored")),
        )
        events.seed("no-events")
        events.seed("done", queued("done"), user("done"), answer("done"), TaskEvent.TaskFinished("f-done", "done", 0L))
        events.seed("failed", user("failed"), TaskEvent.TaskFailed("x-failed", "failed", 0L, FailureReason.NETWORK))
        events.seed("stopped", user("stopped"), TaskEvent.TaskCancelled("c-stopped", "stopped", 0L))
        events.seed("unknown", user("unknown"), TaskEvent.Unknown("k", "unknown", 0L))
        val before = events.state.value.size
        var modelCalls = 0
        var toolCalls = 0
        val tool = FixtureTool { _, _ -> toolCalls++; ToolOutcome("unexpected") }
        runnerFor(
            LlmPort { modelCalls++; flow { emit(LlmChunk.Done()) } }, events, scope,
            ToolRegistry(listOf(ToolProvider { listOf(tool) })),
        )

        advanceUntilIdle()

        val added = events.state.value.drop(before)
        assertTrue(added.all { it is TaskEvent.TaskFailed && it.reason == FailureReason.INTERRUPTED })
        assertEquals(8, added.size)
        assertEquals(
            setOf("queued-only", "user-only", "answered", "requested", "decline", "result", "no-events", "switched"),
            added.map { it.taskId }.toSet(),
        )
        assertEquals(0, modelCalls)
        assertEquals(0, toolCalls)
    }

    @Test
    fun aSubmitDuringRecoveryIsNeverMarkedInterrupted() = runnerTest { scope ->
        val events = InMemoryEvents()
        events.seed("old", queued("old"), user("old"))
        val llm = LlmPort { flow { emit(LlmChunk.TextDelta("ok")); emit(LlmChunk.Done()) } }
        val runner = runnerFor(llm, events, scope)

        val id = runner.submit(request)
        advanceUntilIdle()

        val interrupted = events.state.value.filterIsInstance<TaskEvent.TaskFailed>()
        assertEquals(listOf("old"), interrupted.map { it.taskId })
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == id })
    }

    @Test
    fun aFailingRecoveryStillLetsTheQueueRun() = runnerTest { scope ->
        val log = InMemoryEvents()
        val events = object : EventRepository by log {
            override suspend fun unfinishedTasks(): List<UnfinishedTask> = error("disk gone")
        }
        val llm = LlmPort { flow { emit(LlmChunk.TextDelta("ok")); emit(LlmChunk.Done()) } }
        val runner = TaskRunner(llm, events, scope, Clock { 1L }, Counter(), resolveWorkspace = fixtureWorkspace)

        runner.submit(request)
        advanceUntilIdle()

        assertIs<TaskEvent.TaskFinished>(log.state.value.last())
    }

    @Test
    fun busyStaysTrueAcrossQueuedTasksAndDropsAfterTheLast() = runnerTest { scope ->
        val events = InMemoryEvents()
        val gate = CompletableDeferred<Unit>()
        val llm = LlmPort { req ->
            flow {
                if (req.input() == "a") gate.await()
                emit(LlmChunk.TextDelta("x"))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)
        val seen = mutableListOf<Boolean>()
        val watcher = scope.launch(UnconfinedTestDispatcher(testScheduler)) { runner.busy.collect { seen += it } }
        advanceUntilIdle()
        assertEquals(false, runner.busy.value)

        runner.submit(request.copy(input = "a"))
        runner.submit(request.copy(input = "b"))
        advanceUntilIdle()
        assertEquals(true, runner.busy.value)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(false, runner.busy.value)
        assertEquals(listOf(false, true, false), seen)
        watcher.cancel()
    }

    @Test
    fun activeIsSetBeforeTheFirstTokenAndClearedAfterwards() = runnerTest { scope ->
        val events = InMemoryEvents()
        val gate = CompletableDeferred<Unit>()
        val llm = LlmPort { flow { gate.await(); emit(LlmChunk.TextDelta("x")); emit(LlmChunk.Done()) } }
        val runner = runnerFor(llm, events, scope)

        val id = runner.submit(request)
        advanceUntilIdle()
        assertEquals(ActiveTask(id, "conv-1"), runner.active.value)
        assertEquals(null, runner.live.value)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(null, runner.active.value)
    }

    @Test
    fun cancellingATaskThatAlreadyFinishedChangesNothing() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort { flow { emit(LlmChunk.TextDelta("x")); emit(LlmChunk.Done()) } }
        val runner = runnerFor(llm, events, scope)

        val done = runner.submit(request)
        advanceUntilIdle()
        val before = events.state.value
        runner.cancel(done)
        advanceUntilIdle()
        assertEquals(before, events.state.value)

        val next = runner.submit(request.copy(input = "again"))
        advanceUntilIdle()
        assertIs<TaskEvent.TaskFinished>(events.state.value.last { it.taskId == next })
    }

    @Test
    fun cancellingBeforeTheFirstTokenRecordsCancellationAndStartsTheNextTask() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort { req ->
            flow {
                if (req.input() == "a") awaitCancellation()
                emit(LlmChunk.TextDelta("b-answer"))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)

        val a = runner.submit(request.copy(input = "a"))
        runner.submit(request.copy(input = "b"))
        advanceUntilIdle()
        runner.cancel(a)
        advanceUntilIdle()

        assertTrue(events.state.value.any { it is TaskEvent.TaskCancelled && it.taskId == a })
        assertTrue(events.state.value.none { it is TaskEvent.AssistantMessage && it.taskId == a })
        assertEquals("b-answer", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertEquals(false, runner.busy.value)
    }

    @Test
    fun eventsRoundTripThroughJsonAndUnknownTypesDecodeToUnknown() {
        val original = TaskEvent.UserMessage("e1", "t1", 5L, Origin.User, "hi")
        val text = TaskEventJson.encode(original)
        assertTrue(text.contains("\"type\":\"user_message\""))
        assertEquals(original, TaskEventJson.decode(text))

        val scheduled = TaskEvent.UserMessage("e2", "t2", 6L, Origin.Scheduled("sched-1"), "check")
        val scheduledText = TaskEventJson.encode(scheduled)
        assertTrue(scheduledText.contains("\"type\":\"scheduled\""))
        assertEquals(scheduled, TaskEventJson.decode(scheduledText))

        val schedule = TaskSchedule.Once(1_700_000_000_000L, "UTC")
        val scheduleText = TaskScheduleJson.encode(schedule)
        assertTrue(scheduleText.contains("\"type\":\"once\""))
        assertEquals(schedule, TaskScheduleJson.decode(scheduleText))

        val daily = TaskSchedule.Daily(hour = 8, minute = 30, zoneId = "Asia/Jakarta")
        val dailyText = TaskScheduleJson.encode(daily)
        assertTrue(dailyText.contains("\"type\":\"daily\""))
        assertEquals(daily, TaskScheduleJson.decode(dailyText))

        val weekly = TaskSchedule.Weekly(
            days = setOf(ScheduleDayOfWeek.MONDAY, ScheduleDayOfWeek.FRIDAY),
            hour = 19,
            minute = 15,
            zoneId = "America/New_York",
        )
        val weeklyText = TaskScheduleJson.encode(weekly)
        assertTrue(weeklyText.contains("\"type\":\"weekly\""))
        assertTrue(weeklyText.contains("\"monday\"") && weeklyText.contains("\"friday\""))
        assertEquals(weekly, TaskScheduleJson.decode(weeklyText))

        val future = TaskEventJson.decode("""{"type":"from_the_future","id":"e9","taskId":"t9","at":7,"extra":1}""")
        assertIs<TaskEvent.Unknown>(future)
    }

    @Test
    fun submitWithDuplicateRunKeyReturnsNullWithZeroDuplicateEventsOrLlmCalls() = runnerTest { scope ->
        val events = InMemoryEvents()
        var llmCalls = 0
        val llm = LlmPort {
            llmCalls++
            flow {
                emit(LlmChunk.TextDelta("scheduled answer"))
                emit(LlmChunk.Done())
            }
        }
        val runner = runnerFor(llm, events, scope)
        val req = TaskRequest(Origin.Scheduled("s-1"), "conv-1", "run report")

        val first = runner.submit(req, "s-1:1000")
        assertTrue(first != null)
        advanceUntilIdle()
        assertEquals(1, llmCalls)
        val countAfterFirst = events.state.value.size

        val duplicate = runner.submit(req, "s-1:1000")
        advanceUntilIdle()

        assertEquals(null, duplicate)
        assertEquals(1, llmCalls)
        assertEquals(countAfterFirst, events.state.value.size)
        assertFalse(runner.busy.value)
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun onTaskCompletedHookFiresAfterTerminalEventsAndBeforeBusyClears() = runnerTest { scope ->
        val events = InMemoryEvents()
        val llm = LlmPort {
            flow {
                emit(LlmChunk.TextDelta("done!"))
                emit(LlmChunk.Done())
            }
        }
        lateinit var runner: TaskRunner
        var observedBusyDuringHook: Boolean? = null
        var observedFinishedEventDuringHook: Boolean? = null
        var observedCompleted: CompletedTask? = null
        runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(),
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed ->
                observedBusyDuringHook = runner.busy.value
                observedFinishedEventDuringHook = events.state.value.any {
                    it is TaskEvent.TaskFinished && it.taskId == completed.taskId
                }
                observedCompleted = completed
            },
        )

        val req = TaskRequest(Origin.Scheduled("sched-42"), "conv-1", "summarize")
        val taskId = runner.submit(req, "sched-42:5000")
        advanceUntilIdle()

        assertEquals(true, observedBusyDuringHook)
        assertEquals(true, observedFinishedEventDuringHook)
        assertEquals(
            CompletedTask(taskId!!, "conv-1", Origin.Scheduled("sched-42"), answerText = "done!"),
            observedCompleted,
        )
        assertFalse(runner.busy.value)
    }

    @Test
    fun scheduledOriginExcludesScheduleToolsFromSnapshot() = runnerTest { scope ->
        val events = InMemoryEvents()
        val seenToolNames = mutableListOf<List<String>>()
        val llm = LlmPort { req ->
            seenToolNames += req.tools.map { it.name }
            flow {
                emit(LlmChunk.TextDelta("ok"))
                emit(LlmChunk.Done())
            }
        }
        val scheduleTool = FixtureTool("schedule_create") { _, _ -> ToolOutcome("ok") }
        val webTool = FixtureTool("web_lookup") { _, _ -> ToolOutcome("ok") }
        val registry = ToolRegistry(listOf(ToolProvider { listOf(scheduleTool, webTool) }))
        val runner = runnerFor(llm, events, scope, tools = registry)

        runner.submit(TaskRequest(Origin.Scheduled("s-1"), "conv-1", "run"), "s-1:9000")
        advanceUntilIdle()

        assertEquals(listOf(listOf("schedule_report", "web_lookup")), seenToolNames)
    }

    @Test
    fun submitScheduledReturnsNullWithZeroEventsWhenInactiveOrWorkspaceUnavailableInsideAdmissionLock() = runnerTest { scope ->
        val events = InMemoryEvents()
        var llmCalls = 0
        val llm = LlmPort {
            llmCalls++
            flow {
                emit(LlmChunk.TextDelta("should not run"))
                emit(LlmChunk.Done())
            }
        }
        var scheduleActive = false
        var workspace: ConversationWorkspace? = ConversationWorkspace.Project("ws-1")
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(),
            resolveWorkspace = { workspace },
            isScheduledRunActive = { scheduleActive },
        )

        // Inactive/deleted/disabled schedule returns null with zero task/event/LLM call.
        val inactiveResult = runner.submit(TaskRequest(Origin.Scheduled("s-deleted"), "conv-1", "run"), "s-deleted:1000")
        advanceUntilIdle()
        assertEquals(null, inactiveResult)
        assertEquals(0, llmCalls)
        assertEquals(emptyList(), events.tasks)
        assertEquals(emptyList(), events.state.value)
        assertFalse(runner.busy.value)
        assertEquals(emptySet(), runner.pendingConversations.value)

        // Unavailable workspace (e.g. DELETING project) also rejects scheduled admission cleanly.
        scheduleActive = true
        workspace = null
        val deletingProjectResult = runner.submit(TaskRequest(Origin.Scheduled("s-deleting"), "conv-1", "run"), "s-deleting:2000")
        advanceUntilIdle()
        assertEquals(null, deletingProjectResult)
        assertEquals(0, llmCalls)
        assertEquals(emptyList(), events.tasks)
        assertEquals(emptyList(), events.state.value)
        assertFalse(runner.busy.value)

        // Plain user submission still throws IllegalStateException when workspace is unavailable.
        assertFailsWith<IllegalStateException> {
            runner.submit(TaskRequest(Origin.User, "conv-1", "hello"))
        }

        // Concurrent race: withConversationLifecycle marks target inactive before submit acquires admissionLock.
        workspace = ConversationWorkspace.Project("ws-1")
        val enteredLifecycle = CompletableDeferred<Unit>()
        val releaseLifecycle = CompletableDeferred<Unit>()
        val lifecycleJob = scope.launch {
            runner.withConversationLifecycle {
                enteredLifecycle.complete(Unit)
                releaseLifecycle.await()
                scheduleActive = false
            }
        }
        enteredLifecycle.await()
        var racedResult: String? = "sentinel"
        val submitJob = scope.launch {
            racedResult = runner.submit(TaskRequest(Origin.Scheduled("s-race"), "conv-1", "run"), "s-race:3000")
        }
        runCurrent()
        assertEquals("sentinel", racedResult)
        releaseLifecycle.complete(Unit)
        lifecycleJob.join()
        submitJob.join()
        advanceUntilIdle()
        assertEquals(null, racedResult)
        assertEquals(0, llmCalls)
        assertEquals(emptyList(), events.tasks)
        assertEquals(emptyList(), events.state.value)
    }

    @Test
    fun scheduledRunPausesForGatedToolReleasesBusyExposesOriginAndCompletesOnApprove() = runnerTest { scope ->
        val events = InMemoryEvents()
        var toolExecuted = 0
        var sessionReleases = 0
        val tool = FixtureTool(name = "shell_replace_file", risk = RiskAssessment.DESTRUCTIVE, workspaceNeed = WorkspaceNeed.PROJECT) { _, _ ->
            toolExecuted++
            ToolOutcome("replaced")
        }
        val completed = mutableListOf<CompletedTask>()
        val runner = TaskRunner(
            toolReply(tool),
            events,
            scope,
            Clock { 10_000L },
            Counter(),
            registryFor(tool),
            toolSessions = ToolSessionRelease { sessionReleases++ },
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed += it },
        )
        val origin = Origin.Scheduled("sched-proj-a")
        val pendingWhenBusyCleared = mutableListOf<Set<String>>()
        var sawBusy = false
        val busyWatcher = scope.launch(UnconfinedTestDispatcher(testScheduler)) {
            runner.busy.collect { isBusy ->
                if (isBusy) sawBusy = true
                else if (sawBusy) pendingWhenBusyCleared += runner.pendingApprovals.value.keys
            }
        }
        val taskId = runner.submit(TaskRequest(origin, "conv-sched-a", "update config"), "sched-proj-a:1000")!!
        runCurrent()

        assertFalse(runner.busy.value)
        assertEquals(0, toolExecuted)
        assertEquals(1, sessionReleases)
        assertTrue(completed.isEmpty())
        val pending = runner.pendingApprovals.value.values.single()
        assertEquals(listOf(setOf(pending.event.id)), pendingWhenBusyCleared)
        assertEquals("conv-sched-a", pending.conversationId)
        assertEquals(origin, pending.origin)
        assertEquals(43_200_000L, pending.elapsedDeadline)
        assertEquals(taskId, pending.event.taskId)

        assertTrue(runner.resolve(pending.event.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        busyWatcher.cancel()

        assertEquals(1, toolExecuted)
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertFalse(runner.busy.value)
        assertEquals(
            listOf(
                CompletedTask(
                    taskId = taskId,
                    conversationId = "conv-sched-a",
                    origin = origin,
                    answerText = "answer",
                    failureReason = null,
                    cancelled = false,
                    approvalDeclined = false,
                ),
            ),
            completed,
        )
    }

    @Test
    fun scheduledRunDeclineProducesAlternativeReplyOrDenialCompletionWithoutExecutingTool() = runnerTest { scope ->
        val events = InMemoryEvents()
        var toolExecuted = 0
        val tool = FixtureTool(name = "shell_replace_file", risk = RiskAssessment.DESTRUCTIVE, workspaceNeed = WorkspaceNeed.PROJECT) { _, _ ->
            toolExecuted++
            ToolOutcome("should never run")
        }
        val seenToolLists = mutableListOf<List<String>>()
        val llm = LlmPort { req ->
            seenToolLists += req.tools.map { it.name }
            if (req.messages.any { it.role == Role.TOOL }) {
                flow { emit(LlmChunk.TextDelta("Skipped replacing the file. Here is a safe alternative.")); emit(LlmChunk.Done()) }
            } else {
                toolReply(tool).stream(req)
            }
        }
        val completed = mutableListOf<CompletedTask>()
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed += it },
        )
        val origin = Origin.Scheduled("sched-decline")
        val taskId = runner.submit(TaskRequest(origin, "conv-decline", "replace file"), "sched-decline:1")!!
        runCurrent()
        val approval = runner.pendingApprovals.value.values.single()
        assertTrue(runner.resolve(approval.event.approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()

        assertEquals(0, toolExecuted)
        assertEquals(listOf(listOf("schedule_report", "shell_replace_file"), emptyList()), seenToolLists)
        assertEquals(
            listOf(
                CompletedTask(
                    taskId = taskId,
                    conversationId = "conv-decline",
                    origin = origin,
                    answerText = "Skipped replacing the file. Here is a safe alternative.",
                    failureReason = null,
                    cancelled = false,
                    approvalDeclined = true,
                ),
            ),
            completed,
        )

        // When the call budget is already spent (maxLlmCalls = 1) the decline still gets its reply, now from the last-reply
        // allowance; a reply that comes back blank fails with APPROVAL_DENIED and still notifies.
        val budgetEvents = InMemoryEvents()
        val budgetCompleted = mutableListOf<CompletedTask>()
        val blankDecline = LlmPort { req ->
            if (req.requireCompleteText) {
                flow { emit(LlmChunk.ToolCallDelta(0, tool.name, "{}")); emit(LlmChunk.Done()) }
            } else {
                toolReply(tool).stream(req)
            }
        }
        val budgetRunner = TaskRunner(
            blankDecline, budgetEvents, scope, Clock { 1L }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            maxLlmCalls = { 1 },
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { budgetCompleted += it },
        )
        val budgetTaskId = budgetRunner.submit(TaskRequest(origin, "conv-decline-budget", "replace"), "sched-decline:2")!!
        runCurrent()
        val budgetApproval = budgetRunner.pendingApprovals.value.values.single()
        assertTrue(budgetRunner.resolve(budgetApproval.event.approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()

        assertEquals(0, toolExecuted)
        assertEquals(1, budgetEvents.state.value.filterIsInstance<TaskEvent.BudgetReached>().size)
        assertEquals(
            listOf(
                CompletedTask(
                    taskId = budgetTaskId,
                    conversationId = "conv-decline-budget",
                    origin = origin,
                    answerText = null,
                    failureReason = FailureReason.APPROVAL_DENIED,
                    cancelled = false,
                    approvalDeclined = true,
                ),
            ),
            budgetCompleted,
        )
    }

    @Test
    fun scheduledRunApprovalExpiresAfterTwelveMonotonicHoursAndNotifies() = runnerTest { scope ->
        val events = InMemoryEvents()
        val tool = FixtureTool(name = "shell_replace_file", risk = RiskAssessment.DESTRUCTIVE, workspaceNeed = WorkspaceNeed.PROJECT) { _, _ ->
            error("Unexpected execution")
        }
        var wallTime = 5_000L
        val completed = mutableListOf<CompletedTask>()
        val runner = TaskRunner(
            toolReply(tool), events, scope, Clock { wallTime }, Counter(), registryFor(tool),
            elapsedMillis = { testScheduler.currentTime },
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed += it },
        )
        val origin = Origin.Scheduled("sched-expire")
        val taskId = runner.submit(TaskRequest(origin, "conv-expire", "replace"), "sched-expire:1")!!
        runCurrent()
        assertEquals(1, runner.pendingApprovals.value.size)

        // Wall-clock jump backward or forward must not disturb the 12-hour monotonic deadline.
        wallTime += 86_400_000L
        advanceTimeBy(43_199_999L)
        runCurrent()
        assertEquals(1, runner.pendingApprovals.value.size)
        assertTrue(completed.isEmpty())

        wallTime = 1_000L
        advanceTimeBy(1L)
        runCurrent()

        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(
            ApprovalResolution.EXPIRED,
            events.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().decision,
        )
        assertEquals(
            FailureReason.APPROVAL_EXPIRED,
            events.state.value.filterIsInstance<TaskEvent.TaskFailed>().single().reason,
        )
        assertEquals(
            listOf(
                CompletedTask(
                    taskId = taskId,
                    conversationId = "conv-expire",
                    origin = origin,
                    answerText = null,
                    failureReason = FailureReason.APPROVAL_EXPIRED,
                    cancelled = false,
                    approvalDeclined = false,
                ),
            ),
            completed,
        )
    }

    @Test
    fun scheduledRunNotifiesOnProviderFailureAndCancellation() = runnerTest { scope ->
        val events = InMemoryEvents()
        val gate = CompletableDeferred<Unit>()
        var mode = "auth"
        val llm = LlmPort {
            flow {
                when (mode) {
                    "auth" -> emit(LlmChunk.Failed(LlmError.AuthFailed))
                    "hang" -> awaitCancellation()
                    else -> {
                        gate.await()
                        emit(LlmChunk.Done())
                    }
                }
            }
        }
        val completed = mutableListOf<CompletedTask>()
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(),
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed += it },
        )
        val origin = Origin.Scheduled("sched-fail")
        val failedId = runner.submit(TaskRequest(origin, "conv-fail", "run"), "sched-fail:1")!!
        advanceUntilIdle()

        mode = "hang"
        val cancelledId = runner.submit(TaskRequest(origin, "conv-fail", "run again"), "sched-fail:2")!!
        runCurrent()
        runner.cancel(cancelledId)
        advanceUntilIdle()

        assertEquals(
            listOf(
                CompletedTask(
                    taskId = failedId,
                    conversationId = "conv-fail",
                    origin = origin,
                    answerText = null,
                    failureReason = FailureReason.AUTH_FAILED,
                    cancelled = false,
                ),
                CompletedTask(
                    taskId = cancelledId,
                    conversationId = "conv-fail",
                    origin = origin,
                    answerText = null,
                    failureReason = null,
                    cancelled = true,
                ),
            ),
            completed,
        )
    }

    @Test
    fun recoverInterruptedNotifiesOnTaskCompletedWithScheduledOrigin() = runnerTest { scope ->
        val events = InMemoryEvents()
        val scheduledOrigin = Origin.Scheduled("sched-interrupted")
        events.seed(
            "t-sched",
            queued("t-sched"),
            TaskEvent.UserMessage("u-sched", "t-sched", 2L, scheduledOrigin, "run report"),
            conversationId = "conv-sched",
            origin = scheduledOrigin,
        )
        events.seed(
            "t-user",
            queued("t-user"),
            user("t-user"),
            conversationId = "conv-user",
            origin = Origin.User,
        )
        val completed = mutableListOf<CompletedTask>()
        val runner = TaskRunner(
            LlmPort { flowOf(LlmChunk.Done()) },
            events,
            scope,
            Clock { 10L },
            Counter(),
            resolveWorkspace = fixtureWorkspace,
            onTaskCompleted = { completed += it },
        )
        advanceUntilIdle()

        assertFalse(runner.busy.value)
        assertEquals(
            listOf(
                CompletedTask(
                    taskId = "t-sched",
                    conversationId = "conv-sched",
                    origin = scheduledOrigin,
                    answerText = null,
                    failureReason = FailureReason.INTERRUPTED,
                ),
                CompletedTask(
                    taskId = "t-user",
                    conversationId = "conv-user",
                    origin = Origin.User,
                    answerText = null,
                    failureReason = FailureReason.INTERRUPTED,
                ),
            ),
            completed,
        )
        val failedEvents = events.state.value.filterIsInstance<TaskEvent.TaskFailed>()
        assertEquals(listOf("t-sched", "t-user"), failedEvents.map { it.taskId })
        assertTrue(failedEvents.all { it.reason == FailureReason.INTERRUPTED })
    }

    @Test
    fun providerSwitchAndRouteExhaustionHaveStableStoredNames() {
        val switched = TaskEvent.ProviderSwitched("switch", "task", 1L, "Primary", "Backup", ProviderSwitchReason.AUTH_FAILED)
        val failed = TaskEvent.TaskFailed("failed", "task", 2L, FailureReason.ROUTE_EXHAUSTED)
        assertEquals(switched, TaskEventJson.decode(
            """{"type":"provider_switched","id":"switch","taskId":"task","at":1,"primaryName":"Primary","backupName":"Backup","reason":"auth_failed"}"""
        ))
        assertTrue(switched.needsRecovery)
        assertTrue(TaskEventJson.encode(failed).contains("\"reason\":\"route_exhausted\""))
        assertEquals(failed, TaskEventJson.decode(TaskEventJson.encode(failed)))
    }

    // ---- Allow all commands in one chat (AD-7, AD-29) ----

    private class ShellRig(
        val events: InMemoryEvents,
        val runner: TaskRunner,
        val ran: MutableList<String>,
        val requests: MutableList<LlmRequest>,
    )

    /** Each model request n answers with the n-th round of (tool name, arguments) calls, then plain text. */
    private fun scriptedRounds(requests: MutableList<LlmRequest>, vararg rounds: List<Pair<String, String>>) = LlmPort { sent ->
        val round = rounds.getOrNull(requests.size)
        requests += sent
        flow {
            if (round == null) {
                emit(LlmChunk.TextDelta("done"))
            } else {
                round.forEachIndexed { index, (name, args) -> emit(LlmChunk.ToolCallDelta(index, name, args)) }
            }
            emit(LlmChunk.Done())
        }
    }

    private fun shellRig(
        scope: CoroutineScope,
        vararg rounds: List<Pair<String, String>>,
        events: InMemoryEvents = InMemoryEvents(),
        eventsPort: EventRepository = events,
        /** Every task makes this one call, then answers: for tests that run several tasks. */
        oneShot: Pair<String, String>? = null,
    ): ShellRig {
        val ran = mutableListOf<String>()
        fun tool(name: String) = FixtureTool(name, RiskAssessment.DESTRUCTIVE, workspaceNeed = WorkspaceNeed.ANY) { _, context ->
            ran += "$name@${context.conversationId}"
            ToolOutcome("ran $name")
        }
        val requests = mutableListOf<LlmRequest>()
        val registry = ToolRegistry(listOf(ToolProvider { listOf(tool("shell_exec"), tool("shell_process_start"), tool("shell_other_write")) }))
        val llm = if (oneShot == null) scriptedRounds(requests, *rounds) else LlmPort { sent ->
            requests += sent
            flow {
                if (sent.messages.last().role == Role.TOOL) {
                    emit(LlmChunk.TextDelta("done"))
                } else {
                    emit(LlmChunk.ToolCallDelta(0, oneShot.first, oneShot.second))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = TaskRunner(
            // The chat permission belongs to plain chats (AD-29, AD-32); a project's chats use its rules.
            llm, eventsPort, scope, Clock { 1L }, Counter(), registry, resolveWorkspace = { ConversationWorkspace.Plain },
        )
        return ShellRig(events, runner, ran, requests)
    }

    private fun ShellRig.approvalRequests() = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>()

    private fun ShellRig.results() = events.state.value.filterIsInstance<TaskEvent.ToolResult>()

    private suspend fun TestScope.allowAll(rig: ShellRig, index: Int = 0) {
        val request = rig.approvalRequests()[index]
        assertTrue(rig.runner.resolve(request.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION))
        runCurrent()
    }

    private val SHELL = "shell_exec" to "{}"

    @Test
    fun onlyShellCardsOfUserTasksOfferTheConversationGrant() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf("shell_process_start" to "{}"), listOf("shell_other_write" to "{}"))
        rig.runner.submit(request)
        runCurrent()
        assertTrue(rig.approvalRequests().single().conversationGrantOffered)
        assertTrue(rig.runner.resolve(rig.approvalRequests().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertTrue(rig.approvalRequests()[1].conversationGrantOffered)
        assertTrue(rig.runner.resolve(rig.approvalRequests()[1].approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals("shell_other_write", rig.approvalRequests()[2].approval.call.call.name)
        assertFalse(rig.approvalRequests()[2].conversationGrantOffered)
    }

    @Test
    fun allowAllRunsTheCallAndTheLaterShellCallsOfThatChatWithoutACard() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL), listOf("shell_process_start" to "{}"), listOf(SHELL))
        val task = rig.runner.submit(request)
        runCurrent()
        assertTrue(rig.runner.conversationGrants.value.isEmpty())
        allowAll(rig)

        val resolved = rig.events.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single()
        assertEquals(ApprovalResolution.APPROVED, resolved.decision)
        assertTrue(resolved.conversationGrant)
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
        assertEquals(1, rig.approvalRequests().size)
        assertEquals(listOf("shell_exec@conv-1", "shell_exec@conv-1", "shell_process_start@conv-1", "shell_exec@conv-1"), rig.ran)
        // The card's own call ran under its approval, the three later ones under the grant.
        assertEquals(listOf(false, true, true, true), rig.results().map { it.viaConversationGrant })
        assertIs<TaskEvent.TaskFinished>(rig.events.state.value.last { it.taskId == task })
    }

    @Test
    fun aPlainApproveRecordsNoGrant() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL))
        rig.runner.submit(request)
        runCurrent()
        assertTrue(rig.runner.resolve(rig.approvalRequests().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertFalse(rig.events.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().conversationGrant)
        assertTrue(rig.runner.conversationGrants.value.isEmpty())
        // The second shell call asks again.
        assertEquals(2, rig.approvalRequests().size)
    }

    @Test
    fun anotherChatStillAsks() = runnerTest { scope ->
        val rig = shellRig(scope, oneShot = SHELL)
        rig.runner.submit(request)
        runCurrent()
        allowAll(rig)
        rig.runner.submit(TaskRequest(Origin.User, "conv-2", "other chat"))
        runCurrent()
        val card = rig.approvalRequests().last()
        assertEquals(2, rig.approvalRequests().size)
        assertEquals("conv-2", rig.events.conversations[card.taskId])
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
    }

    @Test
    fun anotherToolInAGrantedChatStillAsks() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf("shell_other_write" to "{}"))
        rig.runner.submit(request)
        runCurrent()
        allowAll(rig)
        val other = rig.approvalRequests().last()
        assertEquals(2, rig.approvalRequests().size)
        assertEquals("shell_other_write", other.approval.call.call.name)
        assertEquals(listOf("shell_exec@conv-1"), rig.ran)
    }

    @Test
    fun inOneBatchTheShellCallRunsAndTheOtherToolPauses() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL, "shell_other_write" to "{}"))
        rig.runner.submit(request)
        runCurrent()
        allowAll(rig)

        assertEquals(listOf("shell_exec@conv-1", "shell_exec@conv-1"), rig.ran)
        assertEquals(listOf(false, true), rig.results().map { it.viaConversationGrant })
        val pending = rig.runner.pendingApprovals.value.values.single().event
        assertEquals("shell_other_write", pending.approval.call.call.name)
        assertFalse(pending.conversationGrantOffered)
        // A resumed call runs under its own approval, never under the grant.
        assertTrue(rig.runner.resolve(pending.approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), rig.results().map { it.viaConversationGrant })
    }

    @Test
    fun aDeniedShellCallIsDeniedEvenInAGrantedChat() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf("shell_exec" to """{"unexpected":"x"}"""))
        val task = rig.runner.submit(request)
        runCurrent()
        allowAll(rig)
        assertEquals(1, rig.approvalRequests().size)
        // The grant never reaches a denied call: it runs nothing and comes back as an error the model can read (AD-26).
        assertEquals(listOf("shell_exec@conv-1"), rig.ran)
        val denied = rig.results().last { it.taskId == task }
        assertEquals(false, denied.outcome.succeeded)
        assertEquals(DENIED_RESULT, denied.outcome.output)
        assertIs<TaskEvent.TaskFinished>(rig.events.state.value.last { it.taskId == task })
    }

    @Test
    fun aGrantCannotBeUsedOnACardThatDidNotOfferIt() = runnerTest { scope ->
        val rig = shellRig(scope, listOf("shell_other_write" to "{}"))
        rig.runner.submit(request)
        runCurrent()
        val card = rig.approvalRequests().single()
        val before = rig.events.state.value.size
        assertFalse(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION))
        runCurrent()
        assertEquals(before, rig.events.state.value.size)
        assertTrue(rig.runner.pendingApprovals.value.containsKey(card.id))
        assertTrue(rig.runner.conversationGrants.value.isEmpty())
        // The card still answers to its real options.
        assertTrue(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
    }

    @Test
    fun aScheduledTaskNeverGetsTheGrantOfferOrTheBypass() = runnerTest { scope ->
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL))
        rig.runner.submit(request)
        runCurrent()
        allowAll(rig)
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
        val shellRuns = rig.ran.size

        // The permission of the chat belongs to the user's own tasks: the scheduled run gets shell_exec, but asks for it (AD-34).
        rig.requests.clear()
        val scheduled = rig.runner.submit(TaskRequest(Origin.Scheduled("sched-1"), "conv-1", "scheduled", runKey = "run-1"))
        runCurrent()
        assertEquals(shellRuns, rig.ran.size)
        assertTrue(rig.requests.all { sent -> sent.tools.any { it.name == "shell_exec" } && sent.tools.none { it.name == "shell_process_start" } })
        assertEquals(1, rig.approvalRequests().count { it.taskId == scheduled })
        assertTrue(rig.approvalRequests().none { it.taskId == scheduled && it.conversationGrantOffered })
        assertTrue(rig.results().none { it.taskId == scheduled && it.viaConversationGrant })
    }

    @Test
    fun revokeEndsTheGrantAtOnceAndTheNextShellCallAsksAgain() = runnerTest { scope ->
        val rig = shellRig(scope, oneShot = SHELL)
        rig.runner.submit(request)
        runCurrent()
        allowAll(rig)
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
        assertEquals(1, rig.approvalRequests().size)

        rig.runner.revokeConversationGrant("conv-1")
        assertTrue(rig.runner.conversationGrants.value.isEmpty())
        rig.runner.submit(TaskRequest(Origin.User, "conv-1", "again"))
        runCurrent()
        assertEquals(2, rig.approvalRequests().size)
        assertTrue(rig.approvalRequests().last().conversationGrantOffered)
    }

    @Test
    fun aWriteConfirmedAbsentRecordsNoGrantAndTheCardStaysPendingForAnotherTry() = runnerTest { scope ->
        val log = InMemoryEvents()
        var failResolution = true
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.ApprovalResolved && failResolution) {
                    failResolution = false
                    throw IOException("disk full")
                }
                log.append(conversationId, event)
            }
        }
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL), events = log, eventsPort = events)
        rig.runner.submit(request)
        runCurrent()
        val card = rig.approvalRequests().single()
        assertFailsWith<IOException> { rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION) }
        assertTrue(rig.runner.conversationGrants.value.isEmpty())
        assertTrue(log.state.value.none { it is TaskEvent.ApprovalResolved })
        assertTrue(rig.runner.pendingApprovals.value.containsKey(card.id))

        advanceTimeBy(1_500L)
        runCurrent()
        assertTrue(rig.runner.conversationGrants.value.isEmpty())

        assertTrue(rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION))
        advanceUntilIdle()
        assertTrue(log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().conversationGrant)
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
        assertEquals(listOf(false, true), rig.results().map { it.viaConversationGrant })
    }

    @Test
    fun aWriteWithUnknownOutcomeGrantsOnlyWhenTheRetryConfirmsTheStoredEvent() = runnerTest { scope ->
        val log = InMemoryEvents()
        var unreliable = true
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.ApprovalResolved && unreliable) {
                    // The storage reports an error although the event was committed, and cannot be read back right now.
                    log.append(conversationId, event)
                    throw IOException("lost the answer")
                }
                // Like the database, a repeated event ID is stored once.
                if (log.state.value.none { it.id == event.id }) log.append(conversationId, event)
            }

            override suspend fun history(conversationId: String): List<TaskEvent> {
                if (unreliable && log.state.value.any { it is TaskEvent.ApprovalResolved }) {
                    unreliable = false
                    throw IOException("cannot read back")
                }
                return log.history(conversationId)
            }
        }
        val rig = shellRig(scope, listOf(SHELL), listOf(SHELL), events = log, eventsPort = events)
        rig.runner.submit(request)
        runCurrent()
        val card = rig.approvalRequests().single()
        assertFailsWith<IOException> { rig.runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_CONVERSATION) }
        // Nothing is granted while the outcome of the write is unknown.
        assertTrue(rig.runner.conversationGrants.value.isEmpty())

        advanceTimeBy(1_500L)
        advanceUntilIdle()
        assertTrue(log.state.value.filterIsInstance<TaskEvent.ApprovalResolved>().single().conversationGrant)
        assertEquals(setOf("conv-1"), rig.runner.conversationGrants.value)
        assertEquals(listOf(false, true), rig.results().map { it.viaConversationGrant })
    }

    @Test
    fun aModelPathResultWriteThatFailsOnceIsRetriedThenTheTaskFailsAndTheToolRanOnce() = runnerTest { scope ->
        val log = InMemoryEvents()
        var resultAttempts = 0
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                if (event is TaskEvent.ToolResult && resultAttempts++ == 0) throw IOException("disk full")
                log.append(conversationId, event)
            }
        }
        var executions = 0
        var modelCalls = 0
        val tool = FixtureTool("web_fixture_egress", RiskAssessment.EGRESS) { _, _ ->
            executions++
            ToolOutcome("changed something")
        }
        val llm = LlmPort { req -> modelCalls++; toolReply(tool).stream(req) }
        val runner = TaskRunner(llm, events, scope, tools = registryFor(tool), resolveWorkspace = fixtureWorkspace)
        val task = runner.submit(request)
        runCurrent()
        assertTrue(runner.resolve(log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        // The tool ran; its result is not stored yet, and the conversation stays pending (delete stays blocked).
        assertEquals(1, executions)
        assertTrue(log.state.value.none { it is TaskEvent.ToolResult || it is TaskEvent.TaskFailed })
        assertEquals(setOf("conv-1"), runner.pendingConversations.value)

        advanceTimeBy(1_500L)
        advanceUntilIdle()
        val stored = log.state.value.filter { it.taskId == task }
        val result = stored.filterIsInstance<TaskEvent.ToolResult>().single()
        assertEquals("changed something", result.outcome.output)
        val failure = stored.last()
        assertIs<TaskEvent.TaskFailed>(failure)
        assertEquals(FailureReason.SERVER, failure.reason)
        assertTrue(stored.indexOf(result) < stored.indexOf(failure))
        assertEquals(1, executions)
        assertEquals(1, modelCalls)
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun aModelPathResultWriteThatReportsAnErrorButCommittedIsTreatedAsStored() = runnerTest { scope ->
        val log = InMemoryEvents()
        val events = object : EventRepository by log {
            override suspend fun append(conversationId: String, event: TaskEvent) {
                log.append(conversationId, event)
                if (event is TaskEvent.ToolResult) throw IOException("lost the answer")
            }
        }
        var executions = 0
        val tool = FixtureTool("web_fixture_egress", RiskAssessment.EGRESS) { _, _ -> executions++; ToolOutcome("approved result") }
        val llm = LlmPort { sent ->
            if (sent.messages.last().role == Role.TOOL) flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            else flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
        }
        val runner = TaskRunner(llm, events, scope, tools = registryFor(tool), resolveWorkspace = fixtureWorkspace)
        val task = runner.submit(request)
        runCurrent()
        assertTrue(runner.resolve(log.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        assertEquals(1, executions)
        assertEquals(1, log.state.value.filterIsInstance<TaskEvent.ToolResult>().size)
        assertIs<TaskEvent.TaskFinished>(log.state.value.last { it.taskId == task })
    }

    @Test
    fun grantFieldsAreOmittedWhenFalseSoOldEventsStillDecodeAndRoundTripWhenSet() {
        val approval = ToolApproval("a", TaskEvent.RequestedToolCall(ToolCall("c", "shell_exec", "{}"), UiText("k")), RiskAssessment.DESTRUCTIVE, 2L)
        val plain = listOf(
            TaskEvent.ApprovalRequested("r", "t", 1L, approval),
            TaskEvent.ApprovalResolved("x", "t", 1L, "a", "c", ApprovalResolution.APPROVED),
            TaskEvent.ToolResult("y", "t", 1L, "c", ToolOutcome("ok")),
        )
        for (event in plain) {
            val text = TaskEventJson.encode(event)
            assertFalse(text.contains("onversationGrant") || text.contains("viaConversationGrant"), text)
            assertEquals(event, TaskEventJson.decode(text))
        }
        val granted = listOf(
            TaskEvent.ApprovalRequested("r", "t", 1L, approval, conversationGrantOffered = true),
            TaskEvent.ApprovalResolved("x", "t", 1L, "a", "c", ApprovalResolution.APPROVED, conversationGrant = true),
            TaskEvent.ToolResult("y", "t", 1L, "c", ToolOutcome("ok"), viaConversationGrant = true),
        )
        for (event in granted) assertEquals(event, TaskEventJson.decode(TaskEventJson.encode(event)))
    }

    @Test
    fun theNewEventsAndTheContinueOriginRoundTripAndOldEventsStillDecode() {
        val reached = TaskEvent.BudgetReached("b", "t", 1L, 256)
        assertEquals(reached, TaskEventJson.decode(TaskEventJson.encode(reached)))
        assertTrue(TaskEventJson.encode(reached).contains("\"budget_reached\""))
        assertTrue(reached.needsRecovery)
        val message = TaskEvent.UserMessage("u", "t", 1L, Origin.Continue("earlier"), ContinueTask.TEXT)
        assertEquals(message, TaskEventJson.decode(TaskEventJson.encode(message)))
        assertTrue(TaskEventJson.encode(message).contains("\"continue\""))
        assertEquals(Origin.Continue("earlier"), TaskEventJson.json.decodeFromString(Origin.serializer(), TaskEventJson.json.encodeToString(Origin.serializer(), Origin.Continue("earlier"))))
        val reminded = TaskEvent.ToolResult("r", "t", 1L, "c", ToolOutcome("ok"), reminder = "again")
        assertEquals(reminded, TaskEventJson.decode(TaskEventJson.encode(reminded)))
        // A result and a batch written before this change carry no reminder and keep their denied-call list.
        val old = TaskEventJson.decode("""{"type":"tool_result","id":"r","taskId":"t","at":1,"callId":"c","outcome":{"output":"ok"}}""")
        assertNull(assertIs<TaskEvent.ToolResult>(old).reminder)
        val batch = TaskEvent.ToolCallRequested(
            "q", "t", 1L, "", listOf(TaskEvent.RequestedToolCall(ToolCall("c", "x", "{}"), UiText("k"))), deniedCallIds = listOf("c"),
        )
        assertEquals(batch, TaskEventJson.decode(TaskEventJson.encode(batch)))
    }

    private fun lastReplyRig(
        scope: CoroutineScope,
        limit: Int,
        tool: FixtureTool,
        events: InMemoryEvents = InMemoryEvents(),
        lastReply: (LlmRequest) -> Flow<LlmChunk>,
    ): Triple<TaskRunner, MutableList<LlmRequest>, InMemoryEvents> {
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { request ->
            requests += request
            if (request.toolChoice == ToolChoice.NONE) lastReply(request) else flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
        }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool), maxLlmCalls = { limit }, resolveWorkspace = fixtureWorkspace,
        )
        return Triple(runner, requests, events)
    }

    @Test
    fun aTextAnswerOnTheLastAllowedCallFinishesWithoutALimitNotice() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { request ->
            requests += request
            if (requests.size == 1) flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("answer on call 2"), LlmChunk.Done())
        }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool), maxLlmCalls = { 2 }, resolveWorkspace = fixtureWorkspace,
        )
        runner.submit(request)
        advanceUntilIdle()

        assertTrue(events.state.value.none { it is TaskEvent.BudgetReached })
        assertEquals(listOf(ToolChoice.AUTO, ToolChoice.AUTO), requests.map { it.toolChoice })
        assertEquals("answer on call 2", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun theLastReplyStreamsLiveDropsAToolCallAndKeepsItsText() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        var live: TaskRunner? = null
        val (runner, requests, events) = lastReplyRig(scope, limit = 1, tool = tool) {
            flow {
                emit(LlmChunk.TextDelta("Done: a. "))
                emit(LlmChunk.ToolCallDelta(0, tool.name, "{}"))
                emit(LlmChunk.TextDelta("Left: b."))
                // Live text shows while the reply streams, like any other reply.
                assertEquals("Done: a. Left: b.", live?.live?.value?.text)
                emit(LlmChunk.Done())
            }
        }
        live = runner
        runner.submit(request)
        advanceUntilIdle()

        assertEquals(2, requests.size)
        assertEquals(1, events.state.value.filterIsInstance<TaskEvent.ToolCallRequested>().size)
        assertEquals(1, events.state.value.filterIsInstance<TaskEvent.ToolResult>().size)
        assertEquals("Done: a. Left: b.", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertEquals(1, events.state.value.filterIsInstance<TaskEvent.BudgetReached>().size)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last())
    }

    @Test
    fun theLastReplyOfAModelWithoutToolsAlsoDropsACallAndKeepsItsText() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val (runner, _, events) = lastReplyRig(scope, limit = 1, tool = tool) {
            flowOf(
                LlmChunk.Routed("p", "m", textOnlyFallback = true),
                LlmChunk.TextDelta("Done: a."),
                LlmChunk.ToolCallDelta(0, tool.name, "{}"),
                LlmChunk.Done(),
            )
        }
        runner.submit(request)
        advanceUntilIdle()

        val answer = events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single()
        assertEquals("Done: a.", answer.text)
        assertTrue(answer.textOnlyFallback)
        assertIs<TaskEvent.TaskFinished>(events.state.value.last())
    }

    @Test
    fun aLastReplyThatFailsOrIsBlankFailsTheTaskWithBudgetExhaustedAfterTheNotice() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val replies = mapOf<String, Flow<LlmChunk>>(
            "failed" to flowOf(LlmChunk.Failed(LlmError.Server)),
            "blank" to flowOf(LlmChunk.TextDelta("  "), LlmChunk.Done()),
            "only a call" to flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done()),
            "context" to flowOf(LlmChunk.Failed(LlmError.ContextLimitExceeded)),
        )
        for ((name, reply) in replies) {
            val (runner, _, events) = lastReplyRig(scope, limit = 1, tool = tool) { reply }
            runner.submit(request)
            advanceUntilIdle()

            assertEquals(1, events.state.value.filterIsInstance<TaskEvent.BudgetReached>().size, name)
            assertTrue(events.state.value.none { it is TaskEvent.AssistantMessage }, name)
            assertEquals(FailureReason.BUDGET_EXHAUSTED, assertIs<TaskEvent.TaskFailed>(events.state.value.last()).reason, name)
        }
    }

    @Test
    fun aDeclineAtTheLimitStillGetsItsReplyFromTheLastReplyAllowance() = runnerTest { scope ->
        val tool = FixtureTool(risk = RiskAssessment.DESTRUCTIVE) { _, _ -> error("Unexpected dispatch") }
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            if (sent.requireCompleteText) flowOf(LlmChunk.TextDelta("Left the file as it was."), LlmChunk.Done())
            else flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
        }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool), maxLlmCalls = { 1 }, resolveWorkspace = fixtureWorkspace,
        )
        runner.submit(request)
        runCurrent()
        assertTrue(runner.resolve(events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval.id, ApprovalDecision.DENY))
        advanceUntilIdle()

        assertEquals(listOf(1, 4), requests.map { it.maxAttempts })
        val log = events.state.value
        assertEquals(1, log.filterIsInstance<TaskEvent.BudgetReached>().single().limit)
        assertTrue(log.none { it is TaskEvent.ToolResult })
        assertEquals("Left the file as it was.", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertIs<TaskEvent.TaskFinished>(log.last())
    }

    @Test
    fun aRouterThatRunsOutOfCallsMidReplyAsksForTheLastAnswerOnce() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { request ->
            requests += request
            when {
                request.toolChoice == ToolChoice.NONE -> flowOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("best"), LlmChunk.Done())
                requests.size == 1 -> flowOf(LlmChunk.Routed("p", "m"), LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
                else -> flowOf(LlmChunk.Routed("p", "m"), LlmChunk.Failed(LlmError.BudgetExhausted))
            }
        }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool), maxLlmCalls = { 5 }, resolveWorkspace = fixtureWorkspace,
        )
        runner.submit(request)
        advanceUntilIdle()

        assertEquals(listOf(5, 4, 4), requests.map { it.maxAttempts })
        val log = events.state.value
        val reached = log.single { it is TaskEvent.BudgetReached } as TaskEvent.BudgetReached
        assertEquals(5, reached.limit)
        val usage = log.filterIsInstance<TaskEvent.LlmUsage>()
        assertEquals(listOf(1, 2, 3), usage.map { it.callNumber })
        assertTrue(log.indexOf(usage[1]) < log.indexOf(reached) && log.indexOf(reached) < log.indexOf(usage[2]))
        assertEquals("best", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun identicalCallsAreCountedInAnyKeyOrderAndAnUnparseableOneAsText() = runnerTest { scope ->
        val tool = FixtureTool(properties = mapOf("a" to JsonObject(emptyMap()), "b" to JsonObject(emptyMap()))) { _, _ -> ToolOutcome("ok") }
        val events = InMemoryEvents()
        val calls = listOf(
            """{"a":"1","b":"2"}""", """{"b":"2","a":"1"}""", """{ "a" : "1", "b" : "2" }""", """{"a":"2","b":"2"}""",
            """{"a":"1","b":"2"}""", "{", "{", "{",
        )
        val llm = LlmPort { sent ->
            val used = sent.messages.count { it.role == Role.TOOL }
            if (used < calls.size) flowOf(LlmChunk.ToolCallDelta(0, tool.name, calls[used]), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        runner.submit(request)
        advanceUntilIdle()

        val results = events.state.value.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(calls.size, results.size)
        // The 1st, 2nd, 3rd and 5th call are one call (key order and spacing differ); "{" is counted as the text it is.
        val named = Regex("made this exact call (\\d+) times")
        assertEquals(
            listOf(null, null, "3", null, null, null, null, "3"),
            results.map { result -> result.reminder?.let { named.find(it)?.groupValues?.get(1) } },
        )
    }

    @Test
    fun aReminderSurvivesAnApprovalBecauseTheCountsBelongToTheTask() = runnerTest { scope ->
        val tool = FixtureTool(risk = RiskAssessment.EGRESS) { _, _ -> ToolOutcome("ok") }
        val events = InMemoryEvents()
        val llm = LlmPort { sent ->
            val used = sent.messages.count { it.role == Role.TOOL }
            if (used < 3) flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            else flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        }
        val runner = runnerFor(llm, events, scope, registryFor(tool))
        runner.submit(request)
        repeat(3) {
            runCurrent()
            assertTrue(runner.resolve(events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().last().approval.id, ApprovalDecision.APPROVE))
        }
        advanceUntilIdle()

        val results = events.state.value.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(listOf(false, false, true), results.map { it.reminder != null })
    }

    @Test
    fun continueStartsANewTaskWithTheEarlierToolResultsAndAFullLimitAndADoubleTapMakesOne() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("earlier result") }
        val events = InMemoryEvents()
        val requests = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent ->
            requests += sent
            when {
                sent.toolChoice == ToolChoice.NONE -> flowOf(LlmChunk.TextDelta("best so far"), LlmChunk.Done())
                sent.messages.last().content == ContinueTask.TEXT -> flowOf(LlmChunk.TextDelta("finished the rest"), LlmChunk.Done())
                else -> flowOf(LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done())
            }
        }
        val runner = TaskRunner(
            llm, events, scope, Clock { 1L }, Counter(), registryFor(tool), maxLlmCalls = { 1 }, resolveWorkspace = fixtureWorkspace,
        )
        val first = runner.submit(request)
        advanceUntilIdle()
        assertEquals(1, events.state.value.filterIsInstance<TaskEvent.BudgetReached>().size)

        val continued = TaskRequest(Origin.Continue(first), request.conversationId, ContinueTask.TEXT)
        val second = runner.submit(continued, ContinueTask.runKey(first))
        val duplicate = runner.submit(continued, ContinueTask.runKey(first))
        advanceUntilIdle()

        assertNull(duplicate)
        val sent = requests.last()
        assertEquals(ContinueTask.TEXT, sent.messages.last().content)
        assertEquals(listOf("earlier result"), sent.messages.filter { it.role == Role.TOOL }.map { it.content })
        assertTrue(sent.messages.any { it.role == Role.ASSISTANT && it.content == "best so far" })
        val log = events.state.value.filter { it.taskId == second }
        assertEquals(Origin.Continue(first), log.filterIsInstance<TaskEvent.UserMessage>().single().origin)
        assertEquals("finished the rest", log.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertTrue(log.none { it is TaskEvent.BudgetReached })
    }

    /** A port that hands the context request of each call to the test, so it can see what the runner sends along (AD-30). */
    private class ContextRecordingPort(private val reply: (Int, ContextRequest) -> Flow<LlmChunk>) : LlmPort {
        val seen = mutableListOf<ContextRequest>()
        override fun stream(request: LlmRequest): Flow<LlmChunk> = error("the runner sends context requests")
        override fun stream(request: ContextRequest): Flow<LlmChunk> {
            seen += request
            return reply(seen.size, request)
        }
    }

    private fun learnedThenToolCall(tool: Tool, learned: LlmChunk.LimitLearned) = flowOf(
        LlmChunk.Routed("p", "m"), learned, LlmChunk.Routed("p", "m"),
        LlmChunk.ToolCallDelta(0, tool.name, "{}"), LlmChunk.Done(),
    )

    @Test
    fun aLimitFoundTooHighIsWrittenAfterTheRefusedCallsUsageAndKeptForTheRestOfTheTask() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val events = InMemoryEvents()
        val port = ContextRecordingPort { call, _ ->
            if (call == 1) {
                learnedThenToolCall(tool, LlmChunk.LimitLearned("p", "m", 31_000, saved = true))
            } else {
                flowOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        val runner = TaskRunner(port, events, scope, Clock { 1L }, Counter(), registryFor(tool), resolveWorkspace = fixtureWorkspace)
        runner.submit(request)
        advanceUntilIdle()

        val log = events.state.value
        // The refused call is recorded complete, then the note, then the retry and what follows: each request is its own call.
        assertEquals(
            listOf("LlmUsage", "ContextLimitAdjusted", "LlmUsage", "LlmUsage"),
            log.filter { it is TaskEvent.LlmUsage || it is TaskEvent.ContextLimitAdjusted }.map { it::class.simpleName },
        )
        assertEquals(listOf(1, 2, 3), log.filterIsInstance<TaskEvent.LlmUsage>().map { it.callNumber })
        val adjusted = log.filterIsInstance<TaskEvent.ContextLimitAdjusted>().single()
        assertEquals(listOf("p", "m", 31_000, true, null), listOf(adjusted.providerId, adjusted.modelId, adjusted.tokens, adjusted.saved, adjusted.userLimit))
        assertTrue(adjusted.needsRecovery)
        assertEquals(emptyMap(), port.seen[0].taskLimits)
        assertEquals(mapOf(ModelRef("p", "m") to 31_000), port.seen[1].taskLimits)
        assertIs<TaskEvent.TaskFinished>(log.last())
    }

    @Test
    fun aSizeIsPerModelAndOnlyEverGetsSmaller() = runnerTest { scope ->
        val tool = FixtureTool { _, _ -> ToolOutcome("result") }
        val events = InMemoryEvents()
        val port = ContextRecordingPort { call, _ ->
            when (call) {
                1 -> learnedThenToolCall(tool, LlmChunk.LimitLearned("p", "m", 31_000, saved = false))
                2 -> learnedThenToolCall(tool, LlmChunk.LimitLearned("p", "other", 9_000, saved = true))
                3 -> learnedThenToolCall(tool, LlmChunk.LimitLearned("p", "m", 40_000, saved = false))
                else -> flowOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("done"), LlmChunk.Done())
            }
        }
        val runner = TaskRunner(port, events, scope, Clock { 1L }, Counter(), registryFor(tool), resolveWorkspace = fixtureWorkspace)
        runner.submit(request)
        advanceUntilIdle()

        assertEquals(
            mapOf(ModelRef("p", "m") to 31_000, ModelRef("p", "other") to 9_000),
            port.seen.last().taskLimits,
        )
        // Another task starts with none.
        runner.submit(request.copy(input = "again"))
        advanceUntilIdle()
        assertEquals(emptyMap(), port.seen[4].taskLimits)
    }

    @Test
    fun aSizeSurvivesAnApprovalPauseAndReachesTheLastReply() = runnerTest { scope ->
        val risky = FixtureTool(risk = RiskAssessment.DESTRUCTIVE) { _, _ -> ToolOutcome("result") }
        val events = InMemoryEvents()
        val port = ContextRecordingPort { call, _ ->
            when (call) {
                1 -> learnedThenToolCall(risky, LlmChunk.LimitLearned("p", "m", 20_000, saved = false, userLimit = 500_000))
                else -> flowOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("best answer"), LlmChunk.Done())
            }
        }
        // Two calls were used by the refused request and its retry, so the next reply is the last one.
        val runner = TaskRunner(
            port, events, scope, Clock { 1L }, Counter(), registryFor(risky), maxLlmCalls = { 2 }, resolveWorkspace = fixtureWorkspace,
        )
        runner.submit(request)
        runCurrent()
        val approval = events.state.value.filterIsInstance<TaskEvent.ApprovalRequested>().single().approval
        assertTrue(runner.resolve(approval.id, ApprovalDecision.APPROVE))
        advanceUntilIdle()

        val last = port.seen.last()
        assertEquals(ToolChoice.NONE, last.toolChoice)
        assertEquals(mapOf(ModelRef("p", "m") to 20_000), last.taskLimits)
        val adjusted = events.state.value.filterIsInstance<TaskEvent.ContextLimitAdjusted>().single()
        assertEquals(500_000, adjusted.userLimit)
        assertFalse(adjusted.saved)
        assertEquals("best answer", events.state.value.filterIsInstance<TaskEvent.AssistantMessage>().single().text)
    }

    @Test
    fun aRefusalThatCouldNotBeAnsweredFailsTheTaskAsTooLong() = runnerTest { scope ->
        for (error in listOf(LlmError.ContextOverflow(8_192), LlmError.ContextOverflow(null), LlmError.ContextLimitExceeded)) {
            val events = InMemoryEvents()
            runnerFor(LlmPort { flowOf(LlmChunk.Failed(error)) }, events, scope).submit(request)
            advanceUntilIdle()
            assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, events.state.value.filterIsInstance<TaskEvent.TaskFailed>().single().reason)
        }
    }

    @Test
    fun theLimitNoteSurvivesStorageAndIsRecoverable() {
        val note = TaskEvent.ContextLimitAdjusted("e", "t", 1L, "p", "m", 31_000, saved = true, userLimit = 500_000)
        assertEquals(note, TaskEventJson.decode(TaskEventJson.encode(note)))
        assertTrue(note.needsRecovery)
    }
}
