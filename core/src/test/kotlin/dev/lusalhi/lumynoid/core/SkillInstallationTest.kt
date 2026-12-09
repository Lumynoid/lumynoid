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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    // AD-21 supersedes 6.3: the pinned message is now the skill index, never the SKILL.md body.
    @Test
    fun approvedRevisionSurvivesReopenAsPinnedIndexButNotAsHistory() = runTest {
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
            assertEquals(JsonPrimitive(SkillArtifact.LOCAL_SOURCE), pending.call.description.args["source"])
            assertEquals(JsonPrimitive(sample.digest), pending.call.description.args["skillRevision"])
            // No runtime grant is offered (6.12): the card names the skill, its source and the folder's revision and files.
            assertEquals(
                setOf("skill", "skillVersion", "source", "skillRevision", "skillFileCount", "skillTotalBytes", "skillFiles"),
                pending.call.description.args.keys,
            )
            assertTrue(fixture.store.records.isEmpty())
            assertTrue(runner.resolve(approvalId, ApprovalDecision.APPROVE))
            assertFalse(runner.resolve(approvalId, ApprovalDecision.APPROVE))
            runCurrent()
            fixture.assertNoDispatch()
            assertEquals(1, fixture.store.writes)
            assertEquals(sample.digest, fixture.store.records[sample.id]?.digest)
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
        val index = SkillIndex.message(listOf(installed(sample)), canRunScripts = false)!!
        val expected = listOf(
            LlmMessage(Role.SYSTEM, PROJECT_RULES),
            LlmMessage(Role.SYSTEM, index),
            LlmMessage(Role.USER, chat.input),
        )
        assertEquals(listOf(expected, expected), reopened.requests.map { it.messages })
        assertTrue("- sample (/skills/sample): Sample skill." in index)
        assertTrue(reopened.requests.flatMap { it.messages }.none { "sample marker" in it.content })
        assertEquals(index, reopened.events.of(task).filterIsInstance<TaskEvent.AssistantMessage>().single().text)
        assertInstallAudit(reopened.events.history(chat.conversationId).filter { it.taskId == installTask }, succeeded = true)
    }

    @Test
    fun failedCommitIsAuditedAndKeepsPreviousRevision() = runTest {
        val fixture = Fixture(this)
        val previous = artifact(version = "1.0", description = "previous revision")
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
        assertEquals(previous.digest, fixture.store.open().active().single().digest)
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
        assertEquals(sample.digest, fixture.store.open().active().single().digest)
        assertTrue(fixture.events.of(task).none { !it.needsRecovery })
        assertEquals(setOf(chat.conversationId), runner.pendingConversations.value)

        val next = runner.submit(chat.copy(conversationId = "next-chat"))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(next).last())
        assertTrue(fixture.requests.single().messages.any { it.role == Role.SYSTEM && "- sample (/skills/sample)" in it.content })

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
        assertEquals(sample.digest, fixture.store.open().active().single().digest)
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
    fun zipInstallCardShowsSourceRevisionAndFilesAndDeclineLeavesTheListUnchanged() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val artifact = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")
        val declined = runner.submitSkillInstall(chat.conversationId, artifact)
        runCurrent()
        val pending = runner.pendingApprovals.value.values.single().event.approval
        assertEquals(RiskAssessment.PERSISTENT, pending.risk)
        assertEquals("skill_install", pending.call.description.key)
        assertEquals(
            mapOf(
                "skill" to JsonPrimitive("fixture"),
                "skillVersion" to JsonPrimitive("1.0.0"),
                "source" to JsonPrimitive(SkillArtifact.LOCAL_SOURCE),
                "skillSourceDocument" to JsonPrimitive("fixture.zip"),
                "skillRevision" to JsonPrimitive(SkillFixtures.FIXTURE_DIGEST),
                "skillFileCount" to JsonPrimitive(4),
                "skillTotalBytes" to JsonPrimitive(612L),
                "skillFiles" to JsonPrimitive("SKILL.md\npackage.json\nreferences/guide.md\nscripts/hello.py"),
            ),
            pending.call.description.args,
        )
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.DENY))
        runCurrent()
        assertEquals(FailureReason.APPROVAL_DENIED, fixture.events.failure(declined))
        assertTrue(fixture.store.open().active().isEmpty())

        val approved = runner.submitSkillInstall(chat.conversationId, artifact)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(approved).last())
        assertEquals(listOf("fixture"), fixture.store.open().active().map { it.id })
        assertEquals(1, fixture.store.writes)
        fixture.assertNoDispatch()
    }

    @Test
    fun aChangedFolderIsANewCardAndTheOldRevisionStaysUntilApproved() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val original = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")
        val changed = SkillArtifact.fromArchive(SkillFixtures.resource("fixture-changed.zip"), "fixture-changed.zip")
        fixture.store.open().install(original)
        runner.submitSkillInstall(chat.conversationId, changed)
        runCurrent()
        val card = runner.pendingApprovals.value.values.single().event.approval.call.description
        assertEquals(JsonPrimitive(SkillFixtures.FIXTURE_CHANGED_DIGEST), card.args["skillRevision"])
        assertEquals(SkillFixtures.FIXTURE_DIGEST, fixture.store.open().active().single().digest)
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(SkillFixtures.FIXTURE_CHANGED_DIGEST, fixture.store.open().active().single().digest)
        // An npm archive names its package on the card.
        runner.submitSkillInstall(chat.conversationId, SkillArtifact.fromArchive(SkillFixtures.resource("fixture.tgz"), "fixture.tgz"))
        runCurrent()
        val npmCard = runner.pendingApprovals.value.values.single().event.approval.call.description
        assertEquals(JsonPrimitive("lumynoid-skill-fixture"), npmCard.args["package"])
        assertEquals(JsonPrimitive(SkillFixtures.FIXTURE_DIGEST), npmCard.args["skillRevision"])
    }

    @Test
    fun installSourcesAreLocalBundledOrHttpsOnly() {
        val artifact = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")
        assertEquals("https://downloads.example/sample.tgz",
            artifact.withInstallApproval("https://downloads.example/sample.tgz").installSource)
        assertNull(artifact.withInstallApproval("https://downloads.example/sample.tgz", "ignored.tgz").localDocumentName)
        assertEquals("sample.tgz", artifact.withInstallApproval(SkillArtifact.LOCAL_SOURCE, "sample.tgz").localDocumentName)
        assertEquals(SkillArtifact.BUNDLED_SOURCE, artifact.withInstallApproval(SkillArtifact.BUNDLED_SOURCE).installSource)
        for (source in listOf("http://downloads.example/sample.tgz", "https://bad host/", "file:///x")) {
            assertFailsWith<IllegalArgumentException>(source) { artifact.withInstallApproval(source) }
        }
        assertNull(artifact.withInstallApproval(SkillArtifact.LOCAL_SOURCE, "a/b.zip").localDocumentName)
    }

    @Test
    fun installedSkillsAddNoRunToolAndAProviderCannotExposeOne() = runTest {
        val fixture = Fixture(this)
        val installed = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.tgz"), "fixture.tgz")
        fixture.store.open().install(installed)
        val tools = mutableListOf<List<String>>()
        val runner = fixture.runner(toolName = "skill_run", modelReply = { request ->
            tools += request.tools.map { it.name }
            flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done)
        })
        val task = runner.submit(chat)
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(listOf(emptyList<String>()), tools)
        assertTrue(fixture.requests.single().messages.any { it.role == Role.SYSTEM && "- fixture (/skills/fixture)" in it.content })
        assertEquals(0, fixture.toolCalls)
    }

    // AD-21 supersedes 6.3: a large SKILL.md is no longer rejected or pinned; only the index reaches the request.
    @Test
    fun oversizedSkillIsRejectedInsteadOfTruncatingItsInstructionsNowOnlyItsIndexIsPinned() = runTest {
        val body = "😀".repeat(5_000)
        val large = artifact(body = body)
        assertEquals(SkillFolder.SKILL_DOCUMENT, large.manifest.entries.single().path)
        val fixture = Fixture(this)
        fixture.store.open().install(large)
        val task = fixture.runner().submit(chat)
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        val system = fixture.requests.single().messages.filter { it.role == Role.SYSTEM }.map { it.content }
        assertEquals(listOf(PROJECT_RULES, SkillIndex.message(listOf(installed(large)), false)), system)
        assertTrue(system.none { "😀" in it })
    }

    // AD-21 supersedes 6.3: the pinned index, not the bodies, counts against the request budget.
    @Test
    fun combinedRequiredInstructionsFailBeforeProviderDispatchNowCountsTheIndex() = runTest {
        val fixture = Fixture(this)
        val catalog = fixture.store.open()
        val first = artifact(id = "first", description = "d".repeat(1_024), body = "x".repeat(50_000))
        catalog.install(first)
        val oneIndex = SkillIndex.message(listOf(installed(first)), false)!!
        // Fill the budget exactly: 32,000 tokens * 4/5 * 4 chars, less the pinned project rules, index and fixture tool.
        val budget = (ContextAssembler.DEFAULT_CONTEXT_LIMIT * 4L / 5) * 4
        val fixed = (32 + PROJECT_RULES.length) + (32 + oneIndex.length) + (64 + "shell_fixture".length + "Fixture tool".length + 2) + 32
        val request = chat.copy(input = "x".repeat((budget - fixed).toInt()))
        val runner = fixture.runner()
        val fitting = runner.submit(request)
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(fitting).last())

        catalog.install(artifact(id = "second", description = "short"))
        val overflowing = runner.submit(request.copy(conversationId = "overflow"))
        runCurrent()
        assertEquals(FailureReason.CONTEXT_LIMIT_EXCEEDED, fixture.events.failure(overflowing))
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun repairAndApprovalResumeKeepTheOriginalSkillIndex() = runTest {
        val fixture = Fixture(this)
        val previous = artifact(version = "1.0", description = "previous revision")
        val other = artifact(id = "zeta", description = "other active skill")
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
        val original = listOf(PROJECT_RULES, SkillIndex.message(listOf(installed(previous), installed(other)), false))
        val pinned = fixture.requests.map { request -> request.messages.filter { it.role == Role.SYSTEM }.map { it.content } }
        assertEquals(4, pinned.size)
        assertEquals(original, pinned[0])
        assertEquals(original, pinned[1].drop(1)) // The repair instruction precedes the pins.
        assertEquals(original, pinned[2])
        assertEquals(listOf(PROJECT_RULES, SkillIndex.message(listOf(installed(sample), installed(other)), false)), pinned[3])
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
        assertEquals(JsonPrimitive(sample.digest), call.description.args["skillRevision"])
        assertEquals(call.call.id, result.callId)
        assertEquals(succeeded, result.outcome.succeeded)
        assertNull(result.modelCallId)
        assertTrue(events.none { it is TaskEvent.UserMessage || it is TaskEvent.AssistantMessage })
    }

    @Test
    fun aTenKilobyteSkillMdReachesTheModelWholeThroughSkillRead() = runTest {
        val body = buildString { var line = 0; while (length < 10_240) append("Step ").append(line++).append(": do the next thing carefully.\n") }
        val large = artifact(id = "long-guide", body = body)
        val fixture = Fixture(this)
        val catalog = fixture.store.open()
        catalog.install(large)
        val runner = fixture.runner(catalog = catalog, extraTools = listOf(SkillTools(catalog)), modelReply = { request ->
            if (request.messages.last().role == Role.TOOL) {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done)
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, "skill_read", """{"skill":"long-guide","path":"SKILL.md"}"""), LlmChunk.Done)
            }
        })
        val task = runner.submit(chat)
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        val document = large.folder.file("SKILL.md")!!.open().use { it.readBytes() }.decodeToString()
        assertTrue(document.length > 10_000)
        val toolMessage = fixture.requests.last().messages.single { it.role == Role.TOOL }
        assertEquals(document, Json.parseToJsonElement(toolMessage.content).jsonObject["content"]?.jsonPrimitive?.content)
        assertTrue("truncated" !in toolMessage.content)
        // The first request held only the index, never the body.
        assertTrue(fixture.requests.first().messages.none { "Step 1:" in it.content })
        assertEquals(0, fixture.toolCalls)
    }

    @Test
    fun theIndexMentionsScriptsOnlyWhenTheTaskCanRunShellPackageRun() = runTest {
        val fixture = Fixture(this)
        fixture.store.open().install(artifact())
        val packageRun = ToolProvider {
            listOf(object : Tool {
                override val name = "shell_package_run"
                override val description = "Run"
                override val inputSchema = JsonObject(emptyMap())
                // As in :userland since 6.17: a plain chat's scratch meets this need too.
                override val workspaceNeed = WorkspaceNeed.ANY
                override fun assess(args: JsonObject) = RiskAssessment.PERSISTENT
                override fun describe(args: JsonObject) = UiText("package_run")
                override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome("ran")
            })
        }
        // Without a run tool (no userland on this device) the index promises no scripts.
        fixture.runner().submit(chat)
        runCurrent()
        fixture.runner(extraTools = listOf(packageRun), workspace = ConversationWorkspace.Plain).submit(chat.copy(conversationId = "plain"))
        runCurrent()
        fixture.runner(extraTools = listOf(packageRun)).submit(chat.copy(conversationId = "project"))
        runCurrent()
        val (none, plain, project) = fixture.requests.map { request -> request.messages.single { it.role == Role.SYSTEM && "Installed skills" in it.content }.content }
        assertEquals(SkillIndex.message(listOf(installed(artifact())), canRunScripts = false), none)
        assertTrue("skill_read" in none && "shell_package_run" !in none && "script" !in none)
        // Plain chats run skill scripts in their own scratch workspace (6.17), so their index mentions them.
        assertEquals(SkillIndex.message(listOf(installed(artifact())), canRunScripts = true), plain)
        assertEquals(plain, project)
        assertTrue("shell_package_run" in project && "/skills/<name>" in project)
        assertTrue(fixture.requests.flatMap { it.messages }.none { "sample marker" in it.content })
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
            extraTools: List<ToolProvider> = emptyList(),
            workspace: ConversationWorkspace = ConversationWorkspace.Project("project"),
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
                tools = ToolRegistry(listOf(ToolProvider { registryReads++; listOf(tool) }) + extraTools),
                elapsedMillis = { test.testScheduler.currentTime },
                maxLlmCalls = { budgetReads++; DEFAULT_MAX_LLM_CALLS },
                resolveWorkspace = { workspace },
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

    /** Reopening the port rehydrates records by value, not by sharing the installed artifact object. */
    private class DurableCatalog {
        val records = sortedMapOf<String, SkillArtifact>()
        var writes = 0
        var failWrites = false
        var readFailure: IOException? = null
        var beforePublish: suspend () -> Unit = {}

        fun open(): SkillCatalog = object : SkillCatalog {
            override suspend fun install(artifact: SkillArtifact) {
                writes++
                check(!failWrites) { "Storage failure" }
                beforePublish()
                records[artifact.id] = SkillArtifact.fromFolder(SkillFolder.of(artifact.folder.files), artifact.packageName)
            }

            override suspend fun active(): List<InstalledSkill> {
                readFailure?.let { throw it }
                return records.values.map(::installed)
            }

            override suspend fun remove(id: String) {
                records.remove(id)
            }

            override suspend fun read(id: String, path: String): SkillFileRead {
                val artifact = records[id] ?: return SkillFileRead.SkillNotInstalled
                val file = artifact.folder.file(path) ?: return SkillFileRead.NotListed
                return SkillFileRead.Found(file.open().use { it.readBytes() })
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

        fun artifact(
            version: String = "2.0",
            body: String = "sample marker\nFull instruction body.\n",
            id: String = "sample",
            description: String = "Sample skill.",
        ) = SkillFixtures.artifact(id = id, description = description, version = version, body = body)
            .withInstallApproval(SkillArtifact.LOCAL_SOURCE)

        fun installed(artifact: SkillArtifact) = InstalledSkill(
            artifact.id, artifact.description, artifact.version, artifact.manifest, artifact.packageName,
            artifact.installSource, artifact.localDocumentName,
        )

    }
}
