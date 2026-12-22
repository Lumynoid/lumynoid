package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Log : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    private val conversations = linkedMapOf<String, String>()
    private val origins = linkedMapOf<String, Origin>()
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
        conversations[taskId] = request.conversationId
        origins[taskId] = request.origin
        return true
    }
    override suspend fun append(conversationId: String, event: TaskEvent) { state.value = state.value + event }
    override fun observe(conversationId: String): Flow<List<TaskEvent>> =
        state.map { events -> events.filter { conversations[it.taskId] == conversationId } }
    override suspend fun history(conversationId: String): List<TaskEvent> =
        state.value.filter { conversations[it.taskId] == conversationId }
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = conversations.mapNotNull { (taskId, conversation) ->
        val last = state.value.lastOrNull { it.taskId == taskId }
        if (last == null || last.needsRecovery) UnfinishedTask(taskId, conversation, origins[taskId] ?: Origin.User) else null
    }
}

private class SeqIds : IdGenerator {
    private var n = 0
    override fun next() = "id-${n++}"
}

private class NamedTool(
    override val name: String,
    private val risk: RiskAssessment = RiskAssessment.READ_ONLY,
) : Tool {
    override val description = "A tool"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.ANY
    override fun assess(args: JsonObject) = risk
    override fun describe(args: JsonObject) = UiText("card.fixture")
    override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome("done $name")
}

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessPromptRunnerTest {
    private val request = TaskRequest(Origin.User, "conv", "hello")
    private val workspace: suspend (String) -> ConversationWorkspace = { ConversationWorkspace.Project("ws") }

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private fun runner(
        llm: LlmPort,
        log: Log,
        scope: CoroutineScope,
        vararg tools: Tool,
        zone: String? = null,
        maxCalls: Int = 20,
    ) = TaskRunner(
        llm, log, scope, Clock { 5L }, SeqIds(), ToolRegistry(listOf(ToolProvider { tools.toList() })),
        maxLlmCalls = { maxCalls }, resolveWorkspace = workspace, zoneId = { zone },
    )

    private fun Log.usages(task: String? = null) = state.value.filterIsInstance<TaskEvent.LlmUsage>().filter { task == null || it.taskId == task }

    @Test
    fun everyAttemptOfAFailoverIsRecordedWithItsOwnNumbersBeforeTheAnswer() = runnerTest { scope ->
        val log = Log()
        val llm = LlmPort {
            flow {
                emit(LlmChunk.Routed("p1", "m1"))
                emit(LlmChunk.Usage(100, 5, 40, null))
                emit(LlmChunk.Routed("p2", "m2", ProviderSwitch("One", "Two", ProviderSwitchReason.RATE_LIMITED)))
                emit(LlmChunk.TextDelta("hi"))
                emit(LlmChunk.Usage(200, 7, 150, 10))
                emit(LlmChunk.Done())
            }
        }
        val task = runner(llm, log, scope).submit(request)
        advanceUntilIdle()

        val types = log.state.value.map { it::class.simpleName }
        assertEquals(listOf("TaskQueued", "UserMessage", "LlmUsage", "LlmUsage", "ProviderSwitched", "AssistantMessage", "TaskFinished"), types)
        val (first, second) = log.usages(task)
        assertEquals(listOf(1, "p1", "m1", 100, 5, 40, null), listOf(first.callNumber, first.providerId, first.modelId, first.inputTokens, first.outputTokens, first.cacheReadTokens, first.cacheWriteTokens))
        assertEquals(listOf(2, "p2", "m2", 200, 7, 150, 10), listOf(second.callNumber, second.providerId, second.modelId, second.inputTokens, second.outputTokens, second.cacheReadTokens, second.cacheWriteTokens))
    }

    @Test
    fun theLastUsageOfAnAttemptWinsAndAFailedAttemptWithoutNumbersStillCounts() = runnerTest { scope ->
        val log = Log()
        val llm = LlmPort {
            flowOf(LlmChunk.Routed("p", "m"), LlmChunk.Usage(1, 1), LlmChunk.Usage(9, 3), LlmChunk.Failed(LlmError.Network))
        }
        val silent = Log()
        val noNumbers = LlmPort { flowOf(LlmChunk.Routed("p", "m"), LlmChunk.Failed(LlmError.Server)) }
        runner(llm, log, scope).submit(request)
        runner(noNumbers, silent, scope).submit(request)
        advanceUntilIdle()

        val usage = log.usages().single()
        assertEquals(listOf(9, 3), listOf(usage.inputTokens, usage.outputTokens))
        assertIs<TaskEvent.TaskFailed>(log.state.value.last())
        assertIs<TaskEvent.LlmUsage>(log.state.value[log.state.value.size - 2])
        val empty = silent.usages().single()
        assertEquals(listOf(null, null, null, null), listOf(empty.inputTokens, empty.outputTokens, empty.cacheReadTokens, empty.cacheWriteTokens))
        assertIs<TaskEvent.TaskFailed>(silent.state.value.last())
    }

    @Test
    fun noRequestMeansNoRecord() = runnerTest { scope ->
        for (error in listOf(LlmError.RouteExhausted(), LlmError.ContextLimitExceeded, LlmError.BudgetExhausted)) {
            val log = Log()
            runner(LlmPort { flowOf(LlmChunk.Failed(error)) }, log, scope).submit(request)
            advanceUntilIdle()
            assertTrue(log.usages().isEmpty(), error.toString())
            assertIs<TaskEvent.TaskFailed>(log.state.value.last())
        }
    }

    @Test
    fun aPortThatNeverRoutesStillRecordsOneRequestWithoutProviderOrModel() = runnerTest { scope ->
        val log = Log()
        runner(LlmPort { flowOf(LlmChunk.TextDelta("x"), LlmChunk.Usage(4, 2), LlmChunk.Done()) }, log, scope).submit(request)
        advanceUntilIdle()

        val usage = log.usages().single()
        assertEquals(listOf(1, null, null, 4, 2), listOf(usage.callNumber, usage.providerId, usage.modelId, usage.inputTokens, usage.outputTokens))
    }

    @Test
    fun theRecordsEqualTheCallsOfTheTaskAcrossARepair() = runnerTest { scope ->
        val log = Log()
        var calls = 0
        val llm = LlmPort {
            calls++
            if (calls == 1) flowOf(LlmChunk.Routed("p", "m"), LlmChunk.Failed(LlmError.MalformedToolCall))
            else flowOf(LlmChunk.Routed("p", "m"), LlmChunk.TextDelta("fixed"), LlmChunk.Done())
        }
        runner(llm, log, scope).submit(request)
        advanceUntilIdle()

        assertEquals(listOf(1, 2), log.usages().map { it.callNumber })
        assertEquals(2, calls)
        val usageIndexes = log.state.value.indices.filter { log.state.value[it] is TaskEvent.LlmUsage }
        val terminal = log.state.value.indexOfFirst { it is TaskEvent.TaskFinished }
        assertTrue(usageIndexes.all { it < terminal })
    }

    @Test
    fun cancellingARunningRequestStillRecordsItBeforeTheCancelledEvent() = runnerTest { scope ->
        val log = Log()
        val llm = LlmPort { flow { emit(LlmChunk.Routed("p", "m")); emit(LlmChunk.Usage(7, null)); awaitCancellation() } }
        val runner = runner(llm, log, scope)
        val task = runner.submit(request)
        runCurrent()
        runner.cancel(task)
        advanceUntilIdle()

        val usage = log.usages().single()
        assertEquals(7, usage.inputTokens)
        assertIs<TaskEvent.TaskCancelled>(log.state.value.last())
        assertIs<TaskEvent.LlmUsage>(log.state.value[log.state.value.size - 2])
    }

    @Test
    fun aTaskThatEndedIsNotInterruptedAtTheNextStartButAnOpenOneWithUsageIs() = runnerTest { scope ->
        val log = Log()
        val llm = LlmPort { flowOf(LlmChunk.Routed("p", "m"), LlmChunk.Usage(1, 1), LlmChunk.TextDelta("a"), LlmChunk.Done()) }
        runner(llm, log, scope).submit(request)
        advanceUntilIdle()
        val before = log.state.value
        assertTrue(log.usages().isNotEmpty())
        assertTrue(log.unfinishedTasks().isEmpty())

        TaskRunner(llm, log, scope, resolveWorkspace = workspace)
        advanceUntilIdle()
        assertEquals(before, log.state.value)

        // A task that stopped right after a request was recorded is still unfinished.
        val crashed = Log()
        crashed.createTask("t", request, 1L, "ws")
        crashed.append("conv", TaskEvent.TaskQueued("q", "t", 1L))
        crashed.append("conv", TaskEvent.LlmUsage("u", "t", 2L, 1, "p", "m", 3, 1))
        assertEquals(listOf("t"), crashed.unfinishedTasks().map { it.taskId })
    }

    @Test
    fun theToolListIsSortedAndThePromptListsTheRequestsOwnNames() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent -> seen += sent; flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done()) }
        runner(llm, log, scope, NamedTool("web_search"), NamedTool("shell_read_file"), NamedTool("shell_exec"), NamedTool("skill_marketplace"))
            .submit(request)
        advanceUntilIdle()

        val names = seen.single().tools.map { it.name }
        assertEquals(listOf("shell_exec", "shell_read_file", "skill_marketplace", "web_search"), names)
        val prompt = seen.single().messages.first().content
        assertTrue(prompt.endsWith("Tools in this task: ${names.joinToString(", ")}. There are no others."), prompt)
    }

    @Test
    fun aScheduledTaskIsOfferedShellExecButNoProcessOrScheduleToolsAndIsToldNobodyIsWatching() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent -> seen += sent; flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done()) }
        val tools = arrayOf(
            NamedTool("shell_exec"), NamedTool("shell_process_start"), NamedTool("schedule_create"), NamedTool("shell_read_file"),
            NamedTool("web_search"),
        )
        runner(llm, log, scope, *tools).submit(TaskRequest(Origin.Scheduled("s1"), "conv", "run"), "run-1")
        runner(llm, Log(), scope, *tools).submit(request)
        advanceUntilIdle()

        val scheduled = seen[0]
        assertEquals(listOf("schedule_report", "shell_exec", "shell_read_file", "web_search"), scheduled.tools.map { it.name })
        val prompt = scheduled.messages.first().content
        assertTrue("This is a scheduled run and the user is not watching." in prompt)
        assertTrue("shell_exec" in prompt && "/workspace" in prompt, prompt)
        assertFalse("shell_process_start" in prompt || "schedule_create" in prompt, prompt)
        assertTrue("shell_exec" in seen[1].messages.first().content)
        assertFalse("schedule_report" in seen[1].messages.first().content)
    }

    @Test
    fun aReplyWithoutToolsGetsAPromptWithoutTools() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent -> seen += sent; flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done()) }
        runner(llm, log, scope).submit(request)
        advanceUntilIdle()

        assertTrue(seen.single().tools.isEmpty())
        assertTrue(seen.single().messages.first().content.endsWith("No tools are available for this reply."))
    }

    @Test
    fun theZoneIsStoredWithTheMessageAndTheSentLineReadsTheSameInTheNextTurn() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent -> seen += sent; flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done()) }
        val runner = runner(llm, log, scope, zone = "Asia/Jakarta")
        runner.submit(request)
        runner.submit(request.copy(input = "again"))
        advanceUntilIdle()

        val stored = log.state.value.filterIsInstance<TaskEvent.UserMessage>()
        assertEquals(listOf("Asia/Jakarta", "Asia/Jakarta"), stored.map { it.zoneId })
        // The clock reads 5 ms after the epoch: 07:00 in Jakarta, the first of January 1970 (a Thursday).
        val line = "\n[Sent Thu 1970-01-01 07:00, Asia/Jakarta]"
        assertEquals("hello$line", seen[0].messages.last().content)
        assertEquals(seen[0].messages, seen[1].messages.take(seen[0].messages.size))
        assertEquals("again$line", seen[1].messages.last().content)
    }

    @Test
    fun aMessageStoredWithoutAZoneIsSentAsIs() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val llm = LlmPort { sent -> seen += sent; flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done()) }
        runner(llm, log, scope).submit(request)
        advanceUntilIdle()

        assertNull(log.state.value.filterIsInstance<TaskEvent.UserMessage>().single().zoneId)
        assertEquals("hello", seen.single().messages.last().content)
    }

    @Test
    fun reasoningTravelsWithItsToolCallsInTheRunningTaskOnly() = runnerTest { scope ->
        val log = Log()
        val seen = mutableListOf<LlmRequest>()
        val secret = Reasoning("OPAQUE-THINKING-PAYLOAD")
        val llm = LlmPort { sent ->
            seen += sent
            val last = sent.messages.last()
            flow {
                emit(LlmChunk.Routed("p", "m"))
                if (sent.tools.isNotEmpty() && last.role == Role.USER && last.content == "hello") {
                    emit(LlmChunk.ReasoningRecord(secret))
                    emit(LlmChunk.ToolCallDelta(0, "web_search", "{}"))
                } else {
                    emit(LlmChunk.ReasoningRecord(Reasoning("not kept: a final answer")))
                    emit(LlmChunk.TextDelta("answer"))
                }
                emit(LlmChunk.Done())
            }
        }
        val runner = runner(llm, log, scope, NamedTool("web_search"))
        runner.submit(request)
        runner.submit(request.copy(input = "next"))
        advanceUntilIdle()

        assertEquals(3, seen.size)
        // The second request of the task carries the reasoning on the assistant message that asked for the tool, and nowhere else.
        assertEquals(secret, seen[1].messages.single { it.toolCalls.isNotEmpty() }.reasoning)
        assertTrue(seen[1].messages.filter { it.toolCalls.isEmpty() }.all { it.reasoning == null })
        // The next task sees the finished turn without it, and no stored event holds it.
        assertTrue(seen[2].messages.all { it.reasoning == null })
        assertTrue(log.state.value.none { "OPAQUE-THINKING-PAYLOAD" in TaskEventJson.encode(it) })
        assertEquals("Reasoning(opaque)", secret.toString())
    }

    @Test
    fun usageAndZoneSurviveStorageAndOldMessagesStillDecode() {
        val usage = TaskEvent.LlmUsage("u", "t", 3L, 2, "p", "m", 100, 7, 40, null)
        assertEquals(usage, TaskEventJson.decode(TaskEventJson.encode(usage)))
        assertTrue("\"type\":\"llm_usage\"" in TaskEventJson.encode(usage))
        val bare = TaskEvent.LlmUsage("u", "t", 3L, 1)
        assertEquals(bare, TaskEventJson.decode(TaskEventJson.encode(bare)))
        val message = TaskEvent.UserMessage("x", "t", 1L, Origin.User, "hi", "Asia/Jakarta")
        assertEquals(message, TaskEventJson.decode(TaskEventJson.encode(message)))
        val old = TaskEventJson.decode("""{"type":"user_message","id":"x","taskId":"t","at":1,"origin":{"type":"user"},"text":"hi"}""")
        assertNull(assertIs<TaskEvent.UserMessage>(old).zoneId)
        assertTrue(usage.needsRecovery)
    }
}
