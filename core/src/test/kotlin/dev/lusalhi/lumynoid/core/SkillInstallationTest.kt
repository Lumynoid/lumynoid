package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SkillInstallationTest {
    private val sample = artifact()
    private val chat = TaskRequest(Origin.User, "chat", "hello")

    @Test
    fun declineAndExpiryDoNotInstallOrCallAnyAdapter() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val declined = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.DENY))
        assertEquals(ApprovalResolution.DENIED, fixture.events.of(declined).filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertEquals(FailureReason.APPROVAL_DENIED, fixture.events.failure(declined))

        val expired = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val approval = runner.approvalId()
        advanceTimeBy(APPROVAL_LIFETIME_MS)
        runCurrent()
        assertFalse(runner.resolve(approval, ApprovalDecision.APPROVE))
        assertEquals(ApprovalResolution.EXPIRED, fixture.events.of(expired).filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertEquals(FailureReason.APPROVAL_EXPIRED, fixture.events.failure(expired))
        fixture.assertNoDispatch()
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.store.records.isEmpty())

        runner.submit(chat)
        runCurrent()
        assertEquals(listOf(LlmMessage(Role.SYSTEM, PROJECT_RULES), LlmMessage(Role.USER, chat.input)), fixture.requests.single().messages)
    }

    @Test
    fun approvedRevisionSurvivesReopenAsPinnedInstructionsButNotAsHistory() = runTest {
        val fixture = Fixture(this)
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val installTask: String
        try {
            val runner = fixture.runner(scope = firstScope)
            installTask = runner.submitSkillInstall(chat.conversationId, sample)
            runCurrent()
            val approvalId = runner.approvalId()
            val pending = runner.pendingApprovals.value.values.single().event.approval
            assertEquals(RiskAssessment.PERSISTENT, pending.risk)
            assertEquals("skill_install", pending.call.call.name)
            assertEquals("skill_install", pending.call.description.key)
            assertEquals(JsonPrimitive(sample.id), pending.call.description.args["skill"])
            assertEquals(JsonPrimitive(sample.version), pending.call.description.args["skillVersion"])
            assertEquals(JsonPrimitive(SkillArtifact.BUNDLED_SOURCE), pending.call.description.args["source"])
            // No runtime grant is offered any more (6.12): the card names only the skill and its source.
            assertEquals(setOf("skill", "skillVersion", "skillSha256", "source"), pending.call.description.args.keys)
            assertTrue(fixture.store.records.isEmpty())
            assertTrue(runner.resolve(approvalId, ApprovalDecision.APPROVE))
            assertFalse(runner.resolve(approvalId, ApprovalDecision.APPROVE))
            runCurrent()
            fixture.assertNoDispatch()
            assertEquals(1, fixture.store.writes)
            assertEquals(StoredSkill(sample.id, sample.version, sample.document, sample.sha256), fixture.store.records[sample.id])
            assertIs<TaskEvent.TaskFinished>(fixture.events.of(installTask).last())
            assertInstallAudit(fixture.events.of(installTask), succeeded = true)
        } finally {
            firstScope.cancel()
        }

        val reopened = Fixture(this, store = fixture.store, events = fixture.events)
        val runner = reopened.runner()
        val task = runner.submit(chat.copy(conversationId = "new-chat"))
        runner.submit(chat)
        runCurrent()
        val expected = listOf(
            LlmMessage(Role.SYSTEM, PROJECT_RULES),
            LlmMessage(Role.SYSTEM, sample.instructions),
            LlmMessage(Role.USER, chat.input),
        )
        assertEquals(listOf(expected, expected), reopened.requests.map { it.messages })
        assertEquals(sample.instructions, reopened.events.of(task).filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertInstallAudit(reopened.events.history(chat.conversationId).filter { it.taskId == installTask }, succeeded = true)
    }

    @Test
    fun failedCommitIsAuditedAndKeepsPreviousRevision() = runTest {
        val fixture = Fixture(this)
        val previous = artifact(version = "1.0", body = "previous revision")
        fixture.store.open().install(previous)
        fixture.store.failWrites = true
        val runner = fixture.runner()
        val task = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()

        fixture.assertNoDispatch()
        assertEquals(2, fixture.store.writes)
        assertEquals(FailureReason.SKILL_INSTALL_FAILED, fixture.events.failure(task))
        assertInstallAudit(fixture.events.of(task), succeeded = false)
        assertEquals(previous.document, fixture.store.open().active().single().document)
    }

    @Test
    fun committedInstallRetriesOnlyTheMissingAuditEvents() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val task = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val resultIds = mutableListOf<String>()
        val terminalIds = mutableListOf<String>()
        fixture.events.beforeAppend = { event ->
            if (event.taskId == task) {
                val attempts = when (event) {
                    is TaskEvent.ToolResult -> resultIds
                    is TaskEvent.TaskFinished -> terminalIds
                    else -> null
                }
                if (attempts != null) {
                    attempts.add(event.id)
                    if (attempts.size == 1) throw IOException("Temporary event write failure")
                }
            }
        }

        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(sample.sha256, fixture.store.open().active().single().sha256)
        assertTrue(fixture.events.of(task).none { !it.needsRecovery })
        assertEquals(setOf(chat.conversationId), runner.pendingConversations.value)

        val next = runner.submit(chat.copy(conversationId = "next-chat"))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(next).last())
        assertTrue(fixture.requests.single().messages.any { it.role == Role.SYSTEM && it.content == sample.instructions })

        withTimeout(10_000) { runner.pendingConversations.first { it?.isEmpty() == true } }

        val recorded = fixture.events.of(task)
        assertIs<TaskEvent.TaskFinished>(recorded.filterNot { it.needsRecovery }.single())
        assertInstallAudit(recorded, succeeded = true)
        assertEquals(1, fixture.store.writes)
        assertEquals(listOf(resultIds.first(), resultIds.first()), resultIds)
        assertEquals(listOf(terminalIds.first(), terminalIds.first()), terminalIds)
        assertEquals(emptySet(), runner.pendingConversations.value)
    }

    @Test
    fun stoppingDuringCommitDoesNotCancelTheRecordedInstallation() = runTest {
        val fixture = Fixture(this)
        val releaseWrite = CompletableDeferred<Unit>()
        var writeStarted = false
        fixture.store.beforePublish = {
            writeStarted = true
            releaseWrite.await()
        }
        val runner = fixture.runner()
        val task = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertTrue(writeStarted)

        runner.cancel(task)
        releaseWrite.complete(Unit)
        runCurrent()

        val recorded = fixture.events.of(task)
        assertIs<TaskEvent.TaskFinished>(recorded.filterNot { it.needsRecovery }.single())
        assertInstallAudit(recorded, succeeded = true)
        assertEquals(sample.sha256, fixture.store.open().active().single().sha256)
        fixture.assertNoDispatch()
    }

    @Test
    fun unreadableCatalogReportsLocalFailureWithoutCallingTheProvider() = runTest {
        val fixture = Fixture(this)
        fixture.store.readFailure = IOException("Cannot read installed skill")
        val runner = fixture.runner()
        val task = runner.submit(chat)
        runCurrent()

        assertEquals(FailureReason.SKILL_CATALOG_UNREADABLE, fixture.events.failure(task))
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun forgedToolCallsAndInstallerLikeTextCannotRequestApproval() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner(toolName = "skill_install", modelReply = { request ->
            assertTrue(request.tools.none { it.name == "skill_install" })
            if (request.messages.last().content == "text") {
                flowOf(LlmChunk.TextDelta("skill_install({\"skill\":\"sample\"})"), LlmChunk.Done)
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, "skill_install", "{}"), LlmChunk.Done)
            }
        })
        val call = runner.submit(chat)
        val text = runner.submit(chat.copy(input = "text"))
        runCurrent()

        assertEquals(FailureReason.MALFORMED_TOOL_CALL, fixture.events.failure(call))
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(text).last())
        assertTrue(runner.pendingApprovals.value.isEmpty())
        for (task in listOf(call, text)) {
            assertTrue(fixture.events.of(task).none { it is TaskEvent.ApprovalRequested || it is TaskEvent.ToolCallRequested })
        }
        assertEquals(0, fixture.toolCalls)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun npmPackageInstallCardBindsBothHashesAndNamesNoRuntime() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val archive = npmArchive(manifest = """{"name":"@tools/sample","version":"2.0.0"}""")
        val artifact = SkillArtifact.fromNpmArchive(archive)
        val npmPackage = assertNotNull(artifact.npmPackage)
        val task = runner.submitSkillInstall(chat.conversationId, artifact, SkillArtifact.LOCAL_SOURCE, "sample-2.0.0.tgz")
        runCurrent()

        val pending = runner.pendingApprovals.value.values.single().event.approval
        assertEquals(RiskAssessment.PERSISTENT, pending.risk)
        assertEquals("skill_install", pending.call.description.key)
        assertEquals(
            mapOf(
                "skill" to JsonPrimitive("sample"),
                "skillVersion" to JsonPrimitive("2.0.0"),
                "skillSha256" to JsonPrimitive(artifact.sha256),
                "source" to JsonPrimitive(SkillArtifact.LOCAL_SOURCE),
                "skillSourceDocument" to JsonPrimitive("sample-2.0.0.tgz"),
                "package" to JsonPrimitive("@tools/sample"),
                "skillArchiveSha256" to JsonPrimitive(npmPackage.sha256),
            ),
            pending.call.description.args,
        )
        assertEquals(sha256(archive), npmPackage.sha256)
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(1, fixture.store.writes)
        fixture.assertNoDispatch()
    }

    @Test
    fun npmPackageNeedsNoEntrypointAndItsSourceRulesAreUnchanged() {
        // No bin or main, dependencies and lifecycle scripts: npm is only the packaging format now.
        val artifact = SkillArtifact.fromNpmArchive(npmArchive(
            manifest = """{"name":"sample","version":"2.0.0","dependencies":{"left-pad":"^1.0.0"},"scripts":{"install":"exit 97"}}""",
        ))
        assertEquals("sample", assertNotNull(artifact.npmPackage).packageName)
        assertEquals("https://downloads.example/sample.tgz",
            artifact.withInstallApproval("https://downloads.example/sample.tgz").installSource)
        assertNull(artifact.withInstallApproval("https://downloads.example/sample.tgz", "ignored.tgz").localDocumentName)
        assertEquals("sample.tgz", artifact.withInstallApproval(SkillArtifact.LOCAL_SOURCE, "sample.tgz").localDocumentName)
        for (source in listOf(SkillArtifact.BUNDLED_SOURCE, "http://downloads.example/sample.tgz", "https://bad host/")) {
            assertFailsWith<IllegalArgumentException>(source) { artifact.withInstallApproval(source) }
        }
        assertFailsWith<IllegalArgumentException> { sample.withInstallApproval(SkillArtifact.LOCAL_SOURCE) }
        // The version must still match SKILL.md.
        assertFailsWith<IllegalArgumentException> {
            SkillArtifact.fromNpmArchive(npmArchive(manifest = """{"name":"sample","version":"2.0.1"}"""))
        }
    }

    @Test
    fun installedPackageSkillsAddNoRunToolAndAProviderCannotExposeOne() = runTest {
        val fixture = Fixture(this)
        val installed = SkillArtifact.fromNpmArchive(npmArchive(
            manifest = """{"name":"sample","version":"2.0.0","bin":"index.cjs","lumynoid":{"offlineCommands":[["status"]]}}""",
        ))
        val catalog = object : SkillCatalog {
            override suspend fun install(artifact: SkillArtifact) = error("No install in this test")
            override suspend fun active() = listOf(installed)
        }
        val tools = mutableListOf<List<String>>()
        val runner = fixture.runner(toolName = "skill_run", catalog = catalog, modelReply = { request ->
            tools += request.tools.map { it.name }
            flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done)
        })
        val task = runner.submit(chat)
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(listOf(emptyList<String>()), tools)
        // The package skill still reaches the model as instructions.
        assertTrue(fixture.requests.single().messages.any { it.role == Role.SYSTEM && it.content == installed.instructions })
        assertEquals(0, fixture.toolCalls)
    }

    @Test
    fun oversizedSkillIsRejectedInsteadOfTruncatingItsInstructions() {
        val body = "😀".repeat(2_048)
        assertEquals(body, artifact(body = body).instructions)
        assertFailsWith<IllegalArgumentException> { artifact(body = "$body\n") }
    }

    @Test
    fun combinedRequiredInstructionsFailBeforeProviderDispatch() = runTest {
        val fixture = Fixture(this)
        val catalog = fixture.store.open()
        catalog.install(artifact(body = "a".repeat(4_096)))
        val runner = fixture.runner()
        val request = chat.copy(input = "x".repeat(95_000))
        val fitting = runner.submit(request)
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(fitting).last())

        catalog.install(artifact(id = "second", body = "b".repeat(4_096)))
        val overflowing = runner.submit(request.copy(conversationId = "overflow"))
        runCurrent()
        assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, fixture.events.failure(overflowing))
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun repairAndApprovalResumeKeepTheOriginalSkillRevisions() = runTest {
        val fixture = Fixture(this)
        val previous = artifact(version = "1.0", body = "previous revision\n")
        val other = artifact(id = "zeta", body = "other active skill\r\n")
        fixture.store.open().apply {
            install(other)
            install(previous)
        }
        val runner = fixture.runner(modelReply = { request ->
            val latest = request.messages.last()
            when {
                fixture.requests.size == 1 -> flowOf(LlmChunk.Failed(LlmError.MalformedToolCall))
                latest.role == Role.TOOL || latest.content == "later" -> flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done)
                else -> flowOf(LlmChunk.ToolCallDelta(0, "shell_fixture", "{}"), LlmChunk.Done)
            }
        })
        val task = runner.submit(chat)
        runCurrent()
        val chatApproval = runner.approvalId()
        val install = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val installApproval = runner.pendingApprovals.value.values.single { it.event.taskId == install }.event.approval.id
        assertTrue(runner.resolve(installApproval, ApprovalDecision.APPROVE))
        runCurrent()
        assertTrue(runner.resolve(chatApproval, ApprovalDecision.APPROVE))
        runner.submit(chat.copy(input = "later"))
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(1, fixture.toolCalls)
        val original = listOf(PROJECT_RULES, previous.instructions, other.instructions)
        val pinned = fixture.requests.map { request -> request.messages.filter { it.role == Role.SYSTEM }.map { it.content } }
        assertEquals(4, pinned.size)
        assertEquals(original, pinned[0])
        assertEquals(original, pinned[1].drop(1)) // The repair instruction precedes the pins.
        assertEquals(original, pinned[2])
        assertEquals(listOf(PROJECT_RULES, sample.instructions, other.instructions), pinned[3])
    }

    @Test
    fun approvedWorkThatExpiresOrIsCancelledInQueueNeverWrites() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner(modelReply = { flow { awaitCancellation() } })
        val expired = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val expiredApproval = runner.approvalId()
        val cancelled = runner.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val cancelledApproval = runner.pendingApprovals.value.values.single { it.event.taskId == cancelled }.event.approval.id
        val blocker = runner.submit(chat)
        runCurrent()
        assertTrue(runner.resolve(expiredApproval, ApprovalDecision.APPROVE))
        assertTrue(runner.resolve(cancelledApproval, ApprovalDecision.APPROVE))
        runner.cancel(cancelled)
        advanceTimeBy(APPROVAL_LIFETIME_MS)
        runner.cancel(blocker)
        runCurrent()

        assertEquals(FailureReason.APPROVAL_EXPIRED, fixture.events.failure(expired))
        assertIs<TaskEvent.TaskCancelled>(fixture.events.of(cancelled).last())
        assertEquals(1, fixture.requests.size)
        assertEquals(0, fixture.toolCalls)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun recoveryClosesPendingInstallWithoutReplayingApproval() = runTest {
        val fixture = Fixture(this)
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val first = fixture.runner(scope = firstScope)
        val task = first.submitSkillInstall(chat.conversationId, sample)
        runCurrent()
        val approvalId = first.approvalId()
        firstScope.cancel()
        val reopened = Fixture(this, store = fixture.store, events = fixture.events)
        val runner = reopened.runner()
        runCurrent()

        assertFalse(runner.resolve(approvalId, ApprovalDecision.APPROVE))
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.INTERRUPTED, reopened.events.failure(task))
        reopened.assertNoDispatch()
        assertEquals(0, reopened.store.writes)
    }

    private fun TaskRunner.approvalId() = pendingApprovals.value.values.single().event.approval.id

    private fun assertInstallAudit(events: List<TaskEvent>, succeeded: Boolean) {
        val request = events.filterIsInstance<TaskEvent.ToolCallRequested>().single()
        val call = request.calls.single()
        val resolution = events.filterIsInstance<TaskEvent.ApprovalResolved>().single()
        val result = events.filterIsInstance<TaskEvent.ToolResult>().single()
        assertTrue(request.auditOnly)
        assertEquals("skill_install", call.call.name)
        assertEquals(JsonPrimitive(sample.version), call.description.args["skillVersion"])
        assertEquals(ApprovalResolution.APPROVED, resolution.decision)
        assertEquals(JsonPrimitive(sample.sha256), call.description.args["skillSha256"])
        assertEquals(call.call.id, result.callId)
        assertEquals(succeeded, result.outcome.succeeded)
        assertNull(result.modelCallId)
        assertTrue(events.none { it is TaskEvent.UserMessage || it is TaskEvent.AssistantMessage })
    }

    private class Fixture(
        private val test: TestScope,
        val store: DurableCatalog = DurableCatalog(),
        val events: DurableEvents = DurableEvents(),
    ) {
        val requests = mutableListOf<LlmRequest>()
        var toolCalls = 0
        var registryReads = 0
        var budgetReads = 0

        fun runner(
            scope: CoroutineScope = test.backgroundScope,
            toolName: String = "shell_fixture",
            catalog: SkillCatalog = store.open(),
            modelReply: (LlmRequest) -> Flow<LlmChunk> = { request ->
                flowOf(LlmChunk.TextDelta(request.messages.last { it.role == Role.SYSTEM }.content), LlmChunk.Done)
            },
        ): TaskRunner {
            val tool = object : Tool {
                override val name = toolName
                override val description = "Fixture tool"
                override val inputSchema = JsonObject(emptyMap())
                override fun assess(args: JsonObject) = RiskAssessment.PERSISTENT
                override fun describe(args: JsonObject) = UiText("shell_fixture")
                override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
                    toolCalls++
                    return ToolOutcome("Tool result")
                }
            }
            return TaskRunner(
                LlmPort { request ->
                    requests += request
                    modelReply(request)
                },
                events,
                scope,
                clock = Clock { test.testScheduler.currentTime },
                ids = IdGenerator { "event-${events.nextId++}" },
                tools = ToolRegistry(listOf(ToolProvider { registryReads++; listOf(tool) })),
                elapsedMillis = { test.testScheduler.currentTime },
                maxLlmCalls = { budgetReads++; DEFAULT_MAX_LLM_CALLS },
                resolveWorkspace = { ConversationWorkspace.Project("project") },
                instructionsForWorkspace = { PROJECT_RULES },
                skillCatalog = catalog,
            )
        }

        fun assertNoDispatch() {
            assertTrue(requests.isEmpty())
            assertEquals(0, registryReads)
            assertEquals(0, budgetReads)
            assertEquals(0, toolCalls)
        }
    }

    private data class StoredSkill(val id: String, val version: String, val document: String, val digest: String)

    /** Reopening the port rehydrates records by value, not by sharing the installed artifact object. */
    private class DurableCatalog {
        val records = sortedMapOf<String, StoredSkill>()
        var writes = 0
        var failWrites = false
        var readFailure: IOException? = null
        var beforePublish: suspend () -> Unit = {}

        fun open(): SkillCatalog = object : SkillCatalog {
            override suspend fun install(artifact: SkillArtifact) {
                writes++
                check(!failWrites) { "Storage failure" }
                beforePublish()
                records[artifact.id] = StoredSkill(artifact.id, artifact.version, artifact.document, artifact.sha256)
            }

            override suspend fun active(): List<SkillArtifact> {
                readFailure?.let { throw it }
                return records.values.map {
                    SkillArtifact.fromDocument(it.document).also { artifact ->
                        check(artifact.sha256 == it.digest)
                    }
                }
            }
        }
    }

    private class DurableEvents : EventRepository {
        private val conversations = mutableMapOf<String, String>()
        private val log = MutableStateFlow<List<Pair<String, String>>>(emptyList())
        var nextId = 0
        var beforeAppend: (TaskEvent) -> Unit = {}

        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?): Boolean {
            conversations[taskId] = request.conversationId
            return true
        }

        override suspend fun append(conversationId: String, event: TaskEvent) {
            check(conversationId == conversations[event.taskId])
            beforeAppend(event)
            log.value += conversationId to TaskEventJson.encode(event)
        }

        override fun observe(conversationId: String) = log.map { read(it, conversationId) }
        override suspend fun history(conversationId: String) = read(log.value, conversationId)
        override suspend fun unfinishedTasks() = conversations.mapNotNull { (task, conversation) ->
            if (of(task).lastOrNull()?.needsRecovery == false) null else UnfinishedTask(task, conversation)
        }

        fun of(task: String) = read(log.value, conversations.getValue(task)).filter { it.taskId == task }
        fun failure(task: String) = assertIs<TaskEvent.TaskFailed>(of(task).last()).reason

        private fun read(events: List<Pair<String, String>>, conversationId: String) = events.mapNotNull { (id, json) ->
            if (id == conversationId) TaskEventJson.decode(json) else null
        }
    }

    private companion object {
        const val PROJECT_RULES = "project rules"
        const val APPROVAL_LIFETIME_MS = 12 * 60 * 60 * 1_000L

        fun artifact(version: String = "2.0", body: String = "sample marker\nFull instruction body.\n", id: String = "sample") =
            SkillArtifact.fromDocument("---\nname: $id\nmetadata:\n  version: $version\n---\n$body")

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        /** A minimal npm tarball: `package/SKILL.md` for skill `sample` 2.0.0, the given `package.json`, one script. */
        fun npmArchive(manifest: String): ByteArray {
            val files = mapOf(
                "SKILL.md" to "---\nname: sample\nmetadata:\n  version: 2.0.0\n---\nPackaged sample instructions.\n",
                "package.json" to manifest,
                "index.cjs" to "console.log('sample')\n",
            )
            val archive = ByteArrayOutputStream()
            GZIPOutputStream(archive).use { gzip ->
                for ((path, text) in files) {
                    val data = text.encodeToByteArray()
                    val header = ByteArray(512)
                    "package/$path".encodeToByteArray().copyInto(header)
                    "0000644".encodeToByteArray().copyInto(header, 100)
                    data.size.toString(8).padStart(11, '0').encodeToByteArray().copyInto(header, 124)
                    "ustar\u000000".encodeToByteArray().copyInto(header, 257)
                    header.fill(32, 148, 156)
                    header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0').encodeToByteArray().copyInto(header, 148)
                    header[154] = 0
                    gzip.write(header)
                    gzip.write(data)
                    gzip.write(ByteArray((512 - data.size % 512) % 512))
                }
                gzip.write(ByteArray(1024))
            }
            return archive.toByteArray()
        }
    }
}
