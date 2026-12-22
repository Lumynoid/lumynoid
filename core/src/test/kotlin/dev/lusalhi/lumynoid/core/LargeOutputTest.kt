package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A log that keeps events in memory, as the runner gave them. */
private class OutputLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = true
    override suspend fun append(conversationId: String, event: TaskEvent) { state.value += event }
    override fun observe(conversationId: String): Flow<List<TaskEvent>> = state.map { it }
    override suspend fun history(conversationId: String): List<TaskEvent> = state.value
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
    fun result() = state.value.filterIsInstance<TaskEvent.ToolResult>().single()
}

private class OutputIds : IdGenerator {
    private var n = 0
    override fun next() = "id-${n++}"
}

private class Printer(private val outcome: ToolOutcome) : Tool {
    override val name = "shell_exec"
    override val description = "Prints"
    override val inputSchema = JsonObject(emptyMap())
    override val workspaceNeed = WorkspaceNeed.ANY
    override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
    override fun describe(args: JsonObject) = UiText("card.fixture")
    override suspend fun execute(args: JsonObject, context: ToolContext) = outcome
}

private class Spills(private val answer: suspend () -> String? = { null }) : SpillPort {
    val written = mutableListOf<List<Any>>()
    override suspend fun write(scope: WorkspaceScope, conversationId: String, callId: String, text: String): String? {
        written += listOf(scope, conversationId, callId, text)
        return answer()
    }

    override suspend fun delete(scope: WorkspaceScope, conversationId: String) = error("the runner never deletes")
}

/** What the model gets of a large tool output, and where the rest of it goes (AD-31). */
@OptIn(ExperimentalCoroutinesApi::class)
class LargeOutputTest {
    private val path = "/workspace/.lumynoid/output/conv/call.txt"

    private fun text(output: String, hint: TruncationHint? = TruncationHint.TEXT, sources: List<String> = emptyList()) =
        ToolOutcome(output, sourceUrls = sources, truncationHint = hint, succeeded = true)

    private fun result(outcome: ToolOutcome, spillPath: String? = null, reminder: String? = null) =
        TaskEvent.ToolResult("r", "t", 1L, "call", outcome, spillPath = spillPath, reminder = reminder)

    private fun forModel(result: TaskEvent.ToolResult) = result.toLlmMessage().content

    @Test
    fun upToTheLimitTheWholeTextIsSentAndOneMoreCharacterMakesAnExcerpt() {
        val whole = "x".repeat(16_000)
        assertEquals(whole, forModel(result(text(whole))))

        val output = "a".repeat(4_000) + "m".repeat(292_000) + "z".repeat(4_000)
        assertEquals(
            "a".repeat(4_000) + "\n[... 292,000 of 300,000 characters left out ...]\n" + "z".repeat(4_000) +
                "\n[Full output: $path. Read it in parts with shell_read_file.]",
            forModel(result(text(output), path)),
        )
        assertTrue("[... 8,001 of 16,001 characters left out ...]" in forModel(result(text(whole + "x"))))
    }

    @Test
    fun withoutAFileTheExcerptSaysSoAndNamesNoPath() {
        val sent = forModel(result(text("x".repeat(20_000))))
        assertTrue(sent.endsWith("\n[The full output was not saved in a file.]"))
        assertFalse("/workspace" in sent)
    }

    @Test
    fun aCutNeverSplitsASurrogatePairAndTheCountStaysExact() {
        val output = "a".repeat(3_999) + "😀" + "m".repeat(20_000) + "😀" + "z".repeat(3_999)
        val excerpt = result(text(output)).withExcerpt().outcome
        assertEquals("a".repeat(3_999) + "\n[... 20,004 of 28,002 characters left out ...]\n" + "z".repeat(3_999), excerpt.output)
        assertEquals(28_002, excerpt.fullOutputChars)
    }

    @Test
    fun theExcerptFormAndTheWholeResultGiveTheSameTextAndAnExcerptIsNeverShortenedAgain() {
        val whole = result(text("ab".repeat(20_000), sources = listOf("https://fixture.example/page")), path, reminder = "[same call]")
        val row = TaskEventJson.decode(TaskEventJson.encode(whole.withExcerpt())) as TaskEvent.ToolResult
        assertEquals(forModel(whole), forModel(row))
        assertSame(row, row.withExcerpt())
        assertTrue(forModel(row).startsWith("Source URL: https://fixture.example/page\nabab"))
        assertTrue(forModel(row).endsWith("shell_read_file.]\n\n[same call]"))
        val small = result(text("small"))
        assertSame(small, small.withExcerpt())
    }

    @Test
    fun theCountsDoNotDependOnTheLanguageOfTheDevice() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertTrue("[... 12,000 of 20,000 characters" in forModel(result(text("x".repeat(20_000)))))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun aResultWithoutAHintStaysWhole() {
        val output = "x".repeat(48_000)
        assertEquals(output, forModel(result(text(output, hint = null))))
    }

    @Test
    fun anOldWholeFileReadGivesItsFirst32KiBOnACharacterBoundary() {
        val content = "a".repeat(32 * 1024 - 1) + "é" + "b".repeat(50_000)
        val output = buildJsonObject { put("content", content); put("sha256", "digest") }.toString()
        val sent = Json.parseToJsonElement(forModel(result(ToolOutcome(output, truncationHint = TruncationHint.FILE_CONTENT)))).jsonObject
        assertEquals("a".repeat(32 * 1024 - 1), sent.getValue("content").jsonPrimitive.content)
        assertEquals("digest", sent.getValue("sha256").jsonPrimitive.content)
        assertEquals(content.encodeToByteArray().size, sent.getValue("size").jsonPrimitive.int)
        assertEquals(32 * 1024 - 1, sent.getValue("nextOffset").jsonPrimitive.int)

        // Exactly the limit, as one read returns at most today, is sent as it is, also when its JSON form is longer.
        val exact = JsonObject(mapOf("content" to JsonPrimitive("\n".repeat(32 * 1024)))).toString()
        assertEquals(exact, forModel(result(ToolOutcome(exact, truncationHint = TruncationHint.FILE_CONTENT))))
    }

    // --- the runner

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private fun runner(
        log: OutputLog, scope: CoroutineScope, spills: SpillPort?, outcome: ToolOutcome, seen: MutableList<LlmRequest>,
        workspace: ConversationWorkspace = ConversationWorkspace.Project("ws-1", "proj-1"),
    ) = TaskRunner(
        LlmPort { request ->
            seen += request
            if (request.messages.last().role == Role.TOOL) {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, "shell_exec", "{}"), LlmChunk.Done())
            }
        },
        log, scope, Clock { 5L }, OutputIds(), tools = ToolRegistry(listOf(ToolProvider { listOf(Printer(outcome)) })),
        resolveWorkspace = { workspace }, zoneId = { null }, spills = spills,
    )

    @Test
    fun aLargeOutputIsSavedBeforeItsResultIsRecordedAndTheNextTaskSendsTheSameText() = runnerTest { scope ->
        val log = OutputLog()
        val seen = mutableListOf<LlmRequest>()
        var recordedAtWrite = true
        val spills = Spills { recordedAtWrite = log.state.value.any { it is TaskEvent.ToolResult }; path }
        val output = "0123456789".repeat(30_000)
        val runner = runner(log, scope, spills, text(output), seen)
        runner.submit(TaskRequest(Origin.User, "conv", "run it"))
        advanceUntilIdle()

        val result = log.result()
        assertFalse(recordedAtWrite)
        assertEquals(listOf(listOf(WorkspaceScope.Project("ws-1", "proj-1"), "conv", result.callId, output)), spills.written)
        assertEquals(path, result.spillPath)
        // The log gets the whole output; only its storage keeps the excerpt in the row.
        assertEquals(output, result.outcome.output)
        val live = seen[1].messages.last()
        assertTrue(path in live.content)

        runner.submit(TaskRequest(Origin.User, "conv", "and now"))
        advanceUntilIdle()
        assertEquals(live, seen[2].messages.single { it.role == Role.TOOL })
    }

    @Test
    fun smallUnhintedAndFileResultsAreNeverSaved() = runnerTest { scope ->
        for (outcome in listOf(
            text("x".repeat(16_000)), text("x".repeat(50_000), hint = null),
            text("""{"content":"${"x".repeat(32_768)}"}""", hint = TruncationHint.FILE_CONTENT),
        )) {
            val log = OutputLog()
            val spills = Spills { path }
            runner(log, scope, spills, outcome, mutableListOf()).submit(TaskRequest(Origin.User, "conv", "run it"))
            advanceUntilIdle()
            assertTrue(spills.written.isEmpty())
            assertNull(log.result().spillPath)
        }
    }

    @Test
    fun aFailedWriteNeverFailsTheTask() = runnerTest { scope ->
        val failures = listOf<suspend () -> String?>(
            { null }, { throw IOException("disk full") }, { throw IllegalStateException("bug") }, { throw CancellationException("late") },
        )
        for (failure in failures) {
            val log = OutputLog()
            val seen = mutableListOf<LlmRequest>()
            runner(log, scope, Spills(failure), text("x".repeat(20_000)), seen, ConversationWorkspace.Plain)
                .submit(TaskRequest(Origin.User, "conv", "run it"))
            advanceUntilIdle()
            assertNull(log.result().spillPath)
            assertTrue(seen[1].messages.last().content.endsWith("[The full output was not saved in a file.]"))
            assertTrue(log.state.value.last() is TaskEvent.TaskFinished)
        }
    }

    @Test
    fun aStopDuringTheWriteStillRecordsTheResultOfTheCommandThatRan() = runnerTest { scope ->
        val log = OutputLog()
        val release = CompletableDeferred<Unit>()
        val runner = runner(log, scope, Spills { release.await(); path }, text("x".repeat(20_000)), mutableListOf())
        val id = runner.submit(TaskRequest(Origin.User, "conv", "run it"))
        advanceUntilIdle()
        runner.cancel(id)
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(path, log.result().spillPath)
        assertTrue(log.state.value.last() is TaskEvent.TaskCancelled)
    }
}
