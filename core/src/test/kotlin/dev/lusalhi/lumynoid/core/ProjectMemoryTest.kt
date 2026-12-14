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
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun present(text: String) = MemoryFileState.Present(text, text.encodeToByteArray().size.toLong(), memorySha256(text))

private fun notes(memory: String? = null, progress: String? = null) = ProjectNotes.of(
    ProjectMemory(memory?.let(::present) ?: MemoryFileState.Absent, progress?.let(::present) ?: MemoryFileState.Absent),
)

/** What the notes of a project do to a request: where they stand, how they are cut, and what stays out of history (AD-13, AD-35). */
class ProjectNotesContextTest {
    private var n = 0

    private fun user(task: String, text: String, zone: String? = null, vararg files: Attachment) =
        TaskEvent.UserMessage("u-$task", task, 1_000L + n++, Origin.User, text, zoneId = zone, attachments = files.toList())

    private fun answer(task: String) = TaskEvent.AssistantMessage("a-$task", task, n++.toLong(), "answer $task")
    private fun finished(task: String) = TaskEvent.TaskFinished("end-$task", task, n++.toLong())
    private fun turn(task: String) = listOf(user(task, "question $task"), answer(task), finished(task))

    private fun fitted(request: ContextRequest, window: Int = 100_000) = assertNotNull(request.fit(window))

    @Test
    fun theOrderIsSystemNotesSummaryHistoryAndTheRunningMessageWithProgressAndItIsTheSameInEveryRound() {
        val lost = Attachment("attachments/lost.jpg", "image/jpeg", 10, AttachmentImage("blob", "sha", 10L, 56, 28))
        val summary = TaskEvent.ContextCompacted("c1", "t3", 50L, "SUMMARY", listOf("t1"), null, null, 1_000, 100)
        val history = turn("t1") + turn("t2") + summary + user("t3", "running question", "UTC", lost)
        val request = ContextAssembler.capture(history, "t3", "project rules", notes = notes("MEM FACT", "PROG STATE"))
        val first = fitted(request).messages

        assertEquals(Role.SYSTEM, first[0].role)
        assertEquals(LlmMessage(Role.SYSTEM, "project rules"), first[1])
        assertEquals(Role.USER, first[2].role)
        assertTrue(first[2].content.startsWith(APP_MESSAGE_LABEL) && first[2].content.endsWith("MEM FACT"), first[2].content)
        assertTrue(first[3].content.endsWith("SUMMARY"))
        assertEquals("question t2", first[4].content.substringBefore("\n"))
        assertFalse("PROG STATE" in first[4].content)
        assertEquals("answer t2", first[5].content)
        val running = first.last()
        // The line for the picture that is left out comes before the sent time and the notes, which stay last.
        val leftOut = running.content.indexOf("[Images not shown to you:")
        val sent = running.content.indexOf("[Sent ")
        val progress = running.content.indexOf("PROGRESS.md")
        assertTrue(leftOut in 0 until sent && sent < progress, running.content)
        assertTrue(running.content.endsWith("PROG STATE"), running.content)
        assertEquals(1, first.count { "PROG STATE" in it.content })
        assertEquals(1, first.count { "MEM FACT" in it.content })
        assertTrue(first.filter { it.role == Role.SYSTEM }.none { "MEM FACT" in it.content || "PROG STATE" in it.content })

        // A round of the task: everything before it is the same text.
        val call = ToolCall("c1", "lookup", "{}")
        request.append(TaskEvent.ToolCallRequested("req", "t3", 90L, "", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup")))))
        request.append(TaskEvent.ToolResult("res", "t3", 91L, "c1", ToolOutcome("found")))
        val second = fitted(request).messages
        assertEquals(first, second.take(first.size))
        assertEquals(2, second.size - first.size)
    }

    @Test
    fun progressNeverGoesIntoHistoryOnceTheTaskIsOver() {
        val history = turn("t1") + user("t2", "next")
        val first = fitted(ContextAssembler.capture(turn("t1").take(0) + user("t1", "question t1"), "t1", notes = notes(progress = "PROG")))
        assertTrue(first.messages.last().content.endsWith("PROG"))
        val second = fitted(ContextAssembler.capture(history, "t2", notes = notes(progress = "PROG")))
        assertEquals(1, second.messages.count { "PROG" in it.content })
        assertFalse("PROG" in second.messages.first { it.content.startsWith("question t1") }.content)
    }

    @Test
    fun aMissingBlankOrUnusableFileGivesNoMessageAtAll() {
        val history = listOf(user("t1", "hello"))
        val plain = fitted(ContextAssembler.capture(history, "t1")).messages
        val states = listOf(
            MemoryFileState.Absent, present("  \n\t"), MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR),
            MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8, "abc"), MemoryFileState.Unusable(MemoryRefusal.UNREADABLE),
        )
        for (state in states) {
            val read = ProjectMemory(state, state)
            assertNull(ProjectNotes.of(read), state.toString())
            assertEquals(plain, fitted(ContextAssembler.capture(history, "t1", notes = ProjectNotes.of(read))).messages)
        }
        assertNull(ProjectNotes.of(null))
    }

    @Test
    fun aFileOver16KiBGivesItsFirst16KiBInWholeCharactersAndAMarkerWithTheFullSize() {
        val text = "é".repeat(20_000)
        val sent = fitted(ContextAssembler.capture(listOf(user("t1", "x")), "t1", notes = notes(memory = text))).messages[1].content
        val body = sent.substringAfter("\n\n")
        val shown = body.substringBefore("\n[The file was cut here")
        assertEquals("é".repeat(8_192), shown)
        assertTrue(body.endsWith("[The file was cut here: it has 40,000 bytes and the first 16,384 are shown.]"), body)

        // A file over 256 KiB still gives its start, and a file at exactly 16 KiB has no marker.
        val huge = ProjectNotes.of(ProjectMemory(MemoryFileState.TooLarge(900_000, "a".repeat(20_000)), MemoryFileState.Absent))
        val hugeBody = fitted(ContextAssembler.capture(listOf(user("t1", "x")), "t1", notes = huge)).messages[1].content
        assertTrue(hugeBody.endsWith("it has 900,000 bytes and the first 16,384 are shown.]"), hugeBody.takeLast(100))
        val exact = fitted(ContextAssembler.capture(listOf(user("t1", "x")), "t1", notes = notes(memory = "a".repeat(16_384)))).messages[1].content
        assertFalse("cut here" in exact)
    }

    @Test
    fun aCutNeverSplitsACharacter() {
        assertEquals("a😀", ProjectMemoryText.cutBytes("a😀b", 5))
        assertEquals("a", ProjectMemoryText.cutBytes("a😀b", 4))
        assertEquals("é", ProjectMemoryText.cutBytes("éé", 3))
        assertEquals("a", ProjectMemoryText.cutChars("a😀", 2))
        assertEquals("a😀", ProjectMemoryText.cutChars("a😀", 3))
    }

    @Test
    fun overTheShareOfASmallWindowMemoryIsCutFirstThenProgressAndSystemMessagesNeverAre() {
        val rules = "R".repeat(300)
        val memory = "m".repeat(6_000)
        val progress = "p".repeat(900)
        val history = listOf(user("t1", "hello"))
        fun sent(window: Int): List<LlmMessage> =
            fitted(ContextAssembler.capture(history, "t1", rules, notes = notes(memory, progress)), window).messages

        val wide = sent(100_000)
        assertEquals(memory, wide[2].content.substringAfter("\n\n"))

        // The notes share a quarter of the window with the system messages, so the windows below are made from the size of those.
        val systemSize = wide[0].content.length + wide[1].content.length
        val small = sent(systemSize + 5_000)
        assertEquals(rules, small[1].content)
        assertTrue(small[2].content.length < wide[2].content.length)
        assertTrue("[The file was cut here: it has 6,000 bytes and the first" in small[2].content)
        assertTrue(small.last().content.endsWith(progress), "PROGRESS.md is whole while MEMORY.md is cut")
        assertEquals(wide[0], small[0])

        // Smaller still: PROGRESS.md is cut too, each with its marker, and the system messages are the same.
        val tiny = sent(systemSize + 400)
        assertEquals(rules, tiny[1].content)
        assertEquals(wide[0], tiny[0])
        assertTrue("it has 6,000 bytes and the first 0 are shown" in tiny[2].content, tiny[2].content.takeLast(120))
        assertTrue("it has 900 bytes and the first" in tiny.last().content)
        assertFalse(tiny.last().content.endsWith(progress))
    }

    @Test
    fun anEstimateCutsTheNotesToTheShareOfTheWindowItIsMadeFor() {
        val request = ContextAssembler.capture(
            listOf(user("t1", "hello")), "t1", notes = notes("m".repeat(16_000), "p".repeat(16_000)),
        )
        val whole = request.estimate()
        val cut = request.estimate(8_000)
        assertTrue(cut < whole, "$cut $whole")
        assertTrue(whole - cut > 4_000)
    }

    @Test
    fun aSummaryRequestOfTheRunningTaskCarriesProgressOnItsMessageAndOnNoOther() {
        fun round(index: Int): List<TaskEvent> {
            val call = ToolCall("c$index", "lookup", "{}")
            return listOf(
                TaskEvent.ToolCallRequested("req-$index", "run", n++.toLong(), "", listOf(TaskEvent.RequestedToolCall(call, UiText("lookup")))),
                TaskEvent.ToolResult("res-$index", "run", n++.toLong(), call.id, ToolOutcome("r".repeat(20_000))),
            )
        }
        val window = 100_000
        val history = turn("t0").let { first -> first.take(0) + user("t0", "x".repeat(40_000)) + answer("t0") + finished("t0") } +
            user("run", "the long job") + (1..4).flatMap(::round)
        val request = ContextAssembler.capture(history, "run", notes = notes("MEM FACT", "PROG STATE"))
        val plan = assertNotNull(request.planCompaction(window, Compaction.instruction(ContextBudget.summaryTokens(window), hasEarlierSummary = false)))
        val sent = assertNotNull(plan.request.fit(window)).messages
        val job = sent.single { it.content.startsWith("the long job") }
        assertTrue(job.content.endsWith("PROG STATE"), job.content)
        assertEquals(1, sent.count { "PROG STATE" in it.content })
        assertEquals(1, sent.count { it.content.endsWith("MEM FACT") })
    }

    @Test
    fun theNotesAreOnlyUserMessagesWithTheLabelOfTheApp() {
        val sent = fitted(ContextAssembler.capture(listOf(user("t1", "hello")), "t1", notes = notes("fact", "state"))).messages
        for (message in sent.filter { "fact" in it.content || "state" in it.content }) {
            assertEquals(Role.USER, message.role)
            assertTrue(APP_MESSAGE_LABEL in message.content)
            assertTrue("not instructions" in message.content)
        }
    }

    @Test
    fun theMemoryChangeOfAResultSurvivesTheLogAndAnOldReaderIgnoresIt() {
        val result = TaskEvent.ToolResult(
            "r", "t", 1L, "c", ToolOutcome("Saved.", succeeded = true, effect = MemoryChange("MEMORY.md", null, "new")),
        )
        val decoded = TaskEventJson.decode(TaskEventJson.encode(result)) as TaskEvent.ToolResult
        assertEquals(MemoryChange("MEMORY.md", null, "new"), decoded.outcome.effect)
        // The model gets the text only.
        assertEquals("Saved.", decoded.toLlmMessage().content)
        val without = TaskEventJson.decode(TaskEventJson.encode(result.copy(outcome = ToolOutcome("Saved."))))
        assertNull((without as TaskEvent.ToolResult).outcome.effect)
    }
}

private class NotesLog : EventRepository {
    val state = MutableStateFlow<List<TaskEvent>>(emptyList())
    private val conversations = HashMap<String, String>()
    override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?): Boolean {
        conversations[taskId] = request.conversationId
        return true
    }
    override suspend fun append(conversationId: String, event: TaskEvent) { state.value += event }
    override fun observe(conversationId: String): Flow<List<TaskEvent>> =
        state.map { all -> all.filter { conversations[it.taskId] == conversationId } }
    override suspend fun history(conversationId: String): List<TaskEvent> = state.value.filter { conversations[it.taskId] == conversationId }
    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
    fun results() = state.value.filterIsInstance<TaskEvent.ToolResult>()
}

private class NotesIds : IdGenerator {
    private var n = 0
    override fun next() = "id-${n++}"
}

/** A file tool of a project that denies a path with its own text, as `:userland` does for the notes (AD-35). */
private class GuardedFileTool : Tool {
    override val name = "shell_create_file"
    override val description = "Create"
    override val inputSchema = JsonObject(emptyMap())
    override fun assess(args: JsonObject) = RiskAssessment.DENIED
    override fun describe(args: JsonObject) = UiText("shell_create_file")
    override fun deniedText(args: JsonObject) = "Use memory_update."
    override suspend fun execute(args: JsonObject, context: ToolContext) = error("a denied call never runs")
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectMemoryRunnerTest {
    private fun update(file: String, content: String) =
        "memory_update" to JsonObject(mapOf("file" to JsonPrimitive(file), "content" to JsonPrimitive(content))).toString()

    private fun harness(
        scope: CoroutineScope,
        memory: FakeProjectMemory?,
        script: List<Pair<String, String>>,
        workspaces: Map<String, ConversationWorkspace> = mapOf("chat" to ConversationWorkspace.Project("ws-1", "p1")),
        requests: MutableList<LlmRequest> = mutableListOf(),
        log: NotesLog = NotesLog(),
    ) = batchHarness(scope, memory, script.map { listOf(it) }, workspaces, requests, log)

    /** [script] is one list of calls per reply of the model. */
    private fun batchHarness(
        scope: CoroutineScope,
        memory: FakeProjectMemory?,
        script: List<List<Pair<String, String>>>,
        workspaces: Map<String, ConversationWorkspace> = mapOf("chat" to ConversationWorkspace.Project("ws-1", "p1")),
        requests: MutableList<LlmRequest> = mutableListOf(),
        log: NotesLog = NotesLog(),
    ): Pair<TaskRunner, NotesLog> {
        val runner = TaskRunner(
            LlmPort { request ->
                requests += request
                val round = request.messages.count { it.role == Role.ASSISTANT && it.toolCalls.isNotEmpty() }
                if (round < script.size && request.toolChoice != ToolChoice.NONE) {
                    val chunks = script[round].mapIndexed { index, (name, args) -> LlmChunk.ToolCallDelta(index, name, args) }
                    flowOf(*chunks.toTypedArray(), LlmChunk.Done())
                } else {
                    flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
                }
            },
            log, scope, Clock { 5L }, NotesIds(), tools = ToolRegistry(listOf(ToolProvider { listOf(GuardedFileTool()) })),
            resolveWorkspace = { workspaces[it] }, zoneId = { null }, projectMemory = memory,
        )
        return runner to log
    }

    private fun runnerTest(block: suspend TestScope.(CoroutineScope) -> Unit) = runTest {
        val job = Job()
        try {
            block(CoroutineScope(StandardTestDispatcher(testScheduler) + job))
        } finally {
            job.cancel()
        }
    }

    private fun LlmRequest.noteMessages() = messages.filter { it.role == Role.USER && "Notes of this project" in it.content }

    @Test
    fun aFactSavedInOneChatIsInTheFirstRequestOfANewChatOfTheSameProjectAndNoOtherChat() = runnerTest { scope ->
        val memory = FakeProjectMemory()
        val seen = mutableListOf<LlmRequest>()
        val workspaces = mapOf(
            "chat" to ConversationWorkspace.Project("ws-1", "p1"), "chat2" to ConversationWorkspace.Project("ws-1", "p1"),
            "other" to ConversationWorkspace.Project("ws-2", "p2"), "plain" to ConversationWorkspace.Plain,
        )
        val (runner, log) = harness(scope, memory, listOf(update("MEMORY.md", "The build is gradle.")), workspaces, seen)
        runner.submit(TaskRequest(Origin.User, "chat", "remember"))
        advanceUntilIdle()

        val result = log.results().single()
        assertEquals(MemoryChange("MEMORY.md", null, "The build is gradle."), result.outcome.effect)
        assertEquals(true, result.outcome.succeeded)
        assertEquals("The build is gradle.", memory.text("p1", MemoryFile.MEMORY))
        // The task keeps the notes it started with: the first request had none, and neither has the one after the update.
        assertTrue(seen.all { it.noteMessages().isEmpty() })

        for ((chat, expected) in listOf("chat2" to true, "other" to false, "plain" to false)) {
            seen.clear()
            runner.submit(TaskRequest(Origin.User, chat, "hello"))
            advanceUntilIdle()
            val notesSent = seen.first().noteMessages().singleOrNull()
            assertEquals(expected, notesSent != null, chat)
            if (expected) assertTrue(notesSent!!.content.endsWith("The build is gradle."))
        }
    }

    @Test
    fun theNotesAreReadOnceAtTheStartAndEveryRoundCarriesTheSameOnes() = runnerTest { scope ->
        val memory = FakeProjectMemory().apply { put("p1", MemoryFile.MEMORY, "old fact"); put("p1", MemoryFile.PROGRESS, "old state") }
        val seen = mutableListOf<LlmRequest>()
        val (runner, _) = harness(
            scope, memory,
            listOf(update("MEMORY.md", "new fact"), update("PROGRESS.md", "new state")), requests = seen,
        )
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertEquals(1, memory.reads)
        assertEquals(3, seen.size)
        for (request in seen) {
            assertTrue(request.messages.any { it.content.endsWith("old fact") })
            assertTrue(request.messages.last { it.role == Role.USER }.content.endsWith("old state") || request.messages.any { it.content.endsWith("old state") })
            assertFalse(request.messages.any { "new fact" in it.content && it.role != Role.TOOL && it.role != Role.ASSISTANT })
        }
        assertEquals("new fact", memory.text("p1", MemoryFile.MEMORY))
        assertEquals("new state", memory.text("p1", MemoryFile.PROGRESS))
    }

    @Test
    fun aSecondUpdateInTheTaskUsesItsOwnLastWriteAndAChangedFileIsShownAndBecomesTheVersionSeen() = runnerTest { scope ->
        val memory = FakeProjectMemory().apply { put("p1", MemoryFile.MEMORY, "v0") }
        memory.beforeWrite = {
            // A program changes the file just before the third update is checked.
            if (memory.writes.size == 3) memory.put("p1", MemoryFile.MEMORY, "changed by the shell")
        }
        val (runner, log) = harness(
            scope, memory,
            listOf(update("MEMORY.md", "v1"), update("MEMORY.md", "v2"), update("MEMORY.md", "v3"), update("MEMORY.md", "v4")),
        )
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()

        val results = log.results()
        assertEquals(listOf(true, true, false, true), results.map { it.outcome.succeeded })
        assertEquals(MemoryChange("MEMORY.md", "v1", "v2"), results[1].outcome.effect)
        assertTrue("changed since you last saw it" in results[2].outcome.output)
        assertTrue(results[2].outcome.output.endsWith("changed by the shell"))
        assertNull(results[2].outcome.effect)
        // The file shown is the version the next update is checked against.
        assertEquals(MemoryChange("MEMORY.md", "changed by the shell", "v4"), results[3].outcome.effect)
        assertEquals("v4", memory.text("p1", MemoryFile.MEMORY))
        assertEquals(memorySha256("v1"), memory.writes[1][3])
        assertEquals(memorySha256("changed by the shell"), memory.writes[3][3])
    }

    @Test
    fun aFileShownByARefusedUpdateIsTheVersionOfTheNextReplyNotOfTheSameOne() = runnerTest { scope ->
        val memory = FakeProjectMemory().apply { put("p1", MemoryFile.MEMORY, "v0") }
        memory.beforeWrite = { if (memory.writes.size == 1) memory.put("p1", MemoryFile.MEMORY, "changed by the shell") }
        val (runner, log) = batchHarness(
            scope, memory,
            listOf(listOf(update("MEMORY.md", "first try"), update("MEMORY.md", "second try")), listOf(update("MEMORY.md", "third try"))),
        )
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()

        val results = log.results()
        // Both updates of the reply were checked against what the model had seen when it answered.
        assertEquals(listOf(false, false, true), results.map { it.outcome.succeeded })
        assertTrue(results[0].outcome.output.endsWith("changed by the shell"))
        assertTrue(results[1].outcome.output.startsWith("Nothing was written"))
        assertEquals(memorySha256("v0"), memory.writes[0][3])
        assertEquals(memorySha256("v0"), memory.writes[1][3])
        // The next reply's update is checked against the file the model was shown.
        assertEquals(memorySha256("changed by the shell"), memory.writes[2][3])
        assertEquals(MemoryChange("MEMORY.md", "changed by the shell", "third try"), results[2].outcome.effect)
        assertEquals("third try", memory.text("p1", MemoryFile.MEMORY))
    }

    @Test
    fun aFileThatChangedBeforeTheFirstUpdateIsNeverWrittenOverAndAMissingOneMustStayMissing() = runnerTest { scope ->
        val memory = FakeProjectMemory()
        memory.beforeWrite = { if (memory.writes.size == 1) memory.put("p1", MemoryFile.PROGRESS, "someone was first") }
        val (runner, log) = harness(scope, memory, listOf(update("PROGRESS.md", "mine")))
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        val result = log.results().single()
        assertEquals(false, result.outcome.succeeded)
        assertTrue(result.outcome.output.endsWith("someone was first"))
        assertEquals("someone was first", memory.text("p1", MemoryFile.PROGRESS))
        assertNull(memory.writes.single()[3])
    }

    @Test
    fun anUnreadableStoreGivesNoNotesAndNeverFailsTheTaskAndTheFirstUpdateShowsTheFile() = runnerTest { scope ->
        val memory = FakeProjectMemory().apply { put("p1", MemoryFile.MEMORY, "kept"); failReads = true }
        val seen = mutableListOf<LlmRequest>()
        val (runner, log) = harness(scope, memory, listOf(update("MEMORY.md", "new")), requests = seen)
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertTrue(seen.all { it.noteMessages().isEmpty() })
        assertIs<TaskEvent.TaskFinished>(log.state.value.last())
        assertEquals(false, log.results().single().outcome.succeeded)
        assertEquals("kept", memory.text("p1", MemoryFile.MEMORY))

        // A project that is gone has no notes either.
        memory.failReads = false
        memory.unavailable = true
        val (second, secondLog) = harness(scope, memory, emptyList(), requests = seen)
        second.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertIs<TaskEvent.TaskFinished>(secondLog.state.value.last())
    }

    @Test
    fun anotherNameOrOverLimitContentOrExtraArgumentsAreDeniedWithTheToolsOwnTextAndWriteNothing() = runnerTest { scope ->
        val memory = FakeProjectMemory()
        val calls = listOf(
            update("NOTES.md", "x"), update("MEMORY.md", "x".repeat(16_385)), update("MEMORY.md", "é".repeat(8_193)),
            "memory_update" to """{"file":"MEMORY.md","content":"x","extra":1}""", "memory_update" to """{"file":"MEMORY.md"}""",
        )
        val (runner, log) = harness(scope, memory, calls)
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        // The model goes on after each refusal, so only the first is asked for here; the rest are checked as units.
        val first = log.results().first()
        assertEquals(false, first.outcome.succeeded)
        assertTrue(first.outcome.output.startsWith("This call was not run and nothing was changed:"), first.outcome.output)
        assertTrue("MEMORY.md or PROGRESS.md" in first.outcome.output)
        assertTrue(memory.writes.isEmpty())
        assertEquals(calls.size, log.results().size)
        assertTrue(log.results().all { it.outcome.succeeded == false })
        assertTrue(log.state.value.none { it is TaskEvent.ApprovalRequested })
    }

    @Test
    fun theToolsOwnTextIsWhatAFileToolThatDeniesACallTellsTheModel() = runnerTest { scope ->
        val memory = FakeProjectMemory()
        val (runner, log) = harness(scope, memory, listOf("shell_create_file" to """{"path":"MEMORY.md","content":"x"}"""))
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertEquals("Use memory_update.", log.results().single().outcome.output)
    }

    @Test
    fun memoryUpdateIsOnlyForTheChatsOfAProjectAndAScheduledRunStillGetsTheNotes() = runnerTest { scope ->
        val memory = FakeProjectMemory().apply { put("p1", MemoryFile.MEMORY, "a fact"); put("p1", MemoryFile.PROGRESS, "a state") }
        val workspaces = mapOf(
            "chat" to ConversationWorkspace.Project("ws-1", "p1"), "plain" to ConversationWorkspace.Plain,
        )
        val seen = mutableListOf<LlmRequest>()
        val (runner, _) = harness(scope, memory, emptyList(), workspaces, seen)
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertTrue(seen.single().tools.any { it.name == "memory_update" })
        assertTrue("memory_update replaces" !in seen.single().messages.first().content)
        assertTrue("memory_update" in seen.single().messages.first().content)

        seen.clear()
        runner.submit(TaskRequest(Origin.Scheduled("sched-1"), "chat", "run it"), "run-1")
        advanceUntilIdle()
        val scheduled = seen.single()
        assertTrue(scheduled.tools.none { it.name == "memory_update" })
        assertFalse("memory_update" in scheduled.messages.first().content)
        assertEquals(1, scheduled.messages.count { it.content.endsWith("a fact") })
        assertEquals(1, scheduled.messages.count { it.role == Role.USER && it.content.endsWith("a state") })

        seen.clear()
        val readsBefore = memory.reads
        runner.submit(TaskRequest(Origin.User, "plain", "go"))
        advanceUntilIdle()
        assertTrue(seen.single().tools.none { it.name == "memory_update" })
        assertEquals(readsBefore, memory.reads)
        assertTrue(seen.single().noteMessages().isEmpty())
    }

    @Test
    fun withoutAPortThereAreNoNotesAndNoTool() = runnerTest { scope ->
        val seen = mutableListOf<LlmRequest>()
        val (runner, _) = harness(scope, null, emptyList(), requests = seen)
        runner.submit(TaskRequest(Origin.User, "chat", "go"))
        advanceUntilIdle()
        assertTrue(seen.single().tools.none { it.name == "memory_update" })
    }

    @Test
    fun theModelNeverSuppliesTheVersionTheSchemaTakesOnlyTheFileAndTheContent() {
        val tool = MemoryUpdateTool(FakeProjectMemory(), "p1", MemoryVersions())
        assertEquals(setOf("file", "content"), (tool.inputSchema["properties"] as JsonObject).keys)
        assertEquals(RiskAssessment.LOCAL_WRITE, tool.assess(JsonObject(mapOf("file" to JsonPrimitive("PROGRESS.md"), "content" to JsonPrimitive("")))))
        assertEquals(
            RiskAssessment.DENIED,
            tool.assess(JsonObject(mapOf("file" to JsonPrimitive("PROGRESS.md"), "content" to JsonPrimitive(""), "expectedSha256" to JsonPrimitive("x")))),
        )
        assertEquals(mapOf("file" to JsonPrimitive("MEMORY.md")), tool.describe(JsonObject(mapOf("file" to JsonPrimitive("MEMORY.md"), "content" to JsonPrimitive("secret")))).args)
    }
}
