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

    /** The messages after the base prompt, which comes first as `system`; its own text is covered in BasePromptTest. */
    private fun LlmRequest.afterPrompt(): List<LlmMessage> {
        assertEquals(Role.SYSTEM, messages.first().role)
        assertTrue(messages.first().content.startsWith("You are Lumy"))
        return messages.drop(1)
    }

    @Test
    fun declineAndExpiryDoNotInstallOrCallAnyAdapter() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val declined = fixture.install(runner, chat.conversationId, sample)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.DENY))
        assertEquals(ApprovalResolution.DENIED, fixture.events.of(declined).filterIsInstance<TaskEvent.ApprovalResolved>().single().decision)
        assertEquals(FailureReason.APPROVAL_DENIED, fixture.events.failure(declined))

        val expired = fixture.install(runner, chat.conversationId, sample)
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
        assertEquals(listOf(LlmMessage(Role.SYSTEM, PROJECT_RULES), LlmMessage(Role.USER, chat.input)), fixture.requests.single().afterPrompt())
    }

    @Test
    fun aSkillsScreenInstallOffersNoRuleChoiceAndIgnoresARuleOfItsTool() = runTest {
        val fixture = Fixture(this)
        val rules = FakeRules().also { it.put("proj", "skill_install", ProjectRuleEffect.BLOCK) }
        val runner = fixture.runner(workspace = ConversationWorkspace.Project("project", "proj"), projectRules = rules)
        val task = fixture.install(runner, chat.conversationId, sample)
        runCurrent()
        val card = fixture.events.of(task).filterIsInstance<TaskEvent.ApprovalRequested>().single()
        assertEquals(listOf(ApprovalDecision.APPROVE, ApprovalDecision.DENY), card.offered)
        assertFalse(runner.resolve(card.approval.id, ApprovalDecision.BLOCK_FOR_PROJECT))
        assertFalse(runner.resolve(card.approval.id, ApprovalDecision.APPROVE_FOR_PROJECT))
        assertTrue(runner.resolve(card.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(0, rules.reads)
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
    }

    // AD-22: the install card of the Skills screen survives the death of the app, and the install needs no model call.
    @Test
    fun aSkillsScreenInstallCardIsRestoredAfterARestartAndInstallsOnceWithoutAModelCall() = runTest {
        val fixture = Fixture(this)
        fixture.events.keepsRowDetails = true
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val first = fixture.runner(scope = firstScope)
        val task = fixture.install(first, chat.conversationId, sample)
        runCurrent()
        val card = fixture.events.of(task).filterIsInstance<TaskEvent.ApprovalRequested>().single()
        val size = fixture.events.of(task).size
        firstScope.cancel()
        runCurrent()

        val second = fixture.runner()
        runCurrent()
        assertEquals(card, second.pendingApprovals.value.values.single().event)
        assertEquals(setOf(chat.conversationId), second.pendingConversations.value)
        assertEquals(size, fixture.events.of(task).size)
        assertEquals(0, fixture.store.writes)
        fixture.assertNoDispatch()

        assertTrue(second.resolve(card.approval.id, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(1, fixture.store.writes)
        assertEquals(sample.digest, fixture.store.open().active().single().digest)
        val results = fixture.events.of(task).filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(listOf(card.approval.call.call.id), results.map { it.callId })
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        fixture.assertNoDispatch()

        // The install is over: a third start restores nothing and installs nothing.
        val third = fixture.runner()
        runCurrent()
        assertTrue(third.pendingApprovals.value.isEmpty())
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun aRestoredSkillsScreenCardForAPlanThatChangedFailsApprovalChangedAndInstallsNothing() = runTest {
        val fixture = Fixture(this)
        fixture.events.keepsRowDetails = true
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val task = fixture.install(fixture.runner(scope = firstScope), chat.conversationId, sample)
        runCurrent()
        firstScope.cancel()
        runCurrent()
        fixture.plans.stage(chat.conversationId, artifact(description = "replaced"), SkillArtifact.LOCAL_SOURCE)

        val second = fixture.runner()
        runCurrent()
        assertTrue(second.resolve(second.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(FailureReason.APPROVAL_CHANGED, fixture.events.failure(task))
        assertEquals(0, fixture.store.writes)
        fixture.assertNoDispatch()
    }

    @Test
    fun aSkillsScreenCardIsInterruptedWhenItsPlansCannotBeReadAnyMore() = runTest {
        val fixture = Fixture(this)
        fixture.events.keepsRowDetails = true
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val task = fixture.install(fixture.runner(scope = firstScope), chat.conversationId, sample)
        runCurrent()
        firstScope.cancel()
        runCurrent()

        val second = fixture.runner(withPlans = false)
        runCurrent()

        assertTrue(second.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.INTERRUPTED, fixture.events.failure(task))
        assertEquals(0, fixture.store.writes)
    }

    // AD-21 supersedes 6.3: the pinned message is now the skill index, never the SKILL.md body.
    @Test
    fun approvedRevisionSurvivesReopenAsPinnedIndexButNotAsHistory() = runTest {
        val fixture = Fixture(this)
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val installTask: String
        try {
            val runner = fixture.runner(scope = firstScope)
            installTask = fixture.install(runner, chat.conversationId, sample)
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
        val index = SkillIndex.message(listOf(installed(sample)), canRunShell = false)!!
        val expected = listOf(
            LlmMessage(Role.SYSTEM, PROJECT_RULES),
            LlmMessage(Role.SYSTEM, index),
            LlmMessage(Role.USER, chat.input),
        )
        assertEquals(listOf(expected, expected), reopened.requests.map { it.afterPrompt() })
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
        val task = fixture.install(runner, chat.conversationId, sample)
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
        val task = fixture.install(runner, chat.conversationId, sample)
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
        val task = fixture.install(runner, chat.conversationId, sample)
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

    // 6.14: skill_install is the runner's own tool over the conversation's plan; a forged call without a plan is DENIED.
    @Test
    fun forgedToolCallsAndInstallerLikeTextCannotRequestApproval() = runTest {
        val fixture = Fixture(this)
        val unplanned = "0".repeat(64)
        val runner = fixture.runner(toolName = "skill_install", modelReply = { request ->
            // The provider's own skill_install is replaced by the runner's definition.
            assertEquals(SkillInstallTool(fixture.plans, "any").description, request.tools.single { it.name == "skill_install" }.description)
            if (request.messages.last().role == Role.TOOL) {
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            } else when (request.messages.last().content) {
                "text" -> flowOf(LlmChunk.TextDelta("skill_install({\"skill\":\"sample\"})"), LlmChunk.Done())
                "unplanned" -> flowOf(LlmChunk.ToolCallDelta(0, "skill_install", """{"plan":"$unplanned"}"""), LlmChunk.Done())
                else -> flowOf(LlmChunk.ToolCallDelta(0, "skill_install", "{}"), LlmChunk.Done())
            }
        })
        val call = runner.submit(chat)
        val text = runner.submit(chat.copy(input = "text"))
        val noPlan = runner.submit(chat.copy(input = "unplanned"))
        runCurrent()

        // A call the runner refuses comes back to the model as an error result, never as an approval card (AD-26).
        for (task in listOf(call, text, noPlan)) assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertTrue(runner.pendingApprovals.value.isEmpty())
        for (task in listOf(call, text, noPlan)) assertTrue(fixture.events.of(task).none { it is TaskEvent.ApprovalRequested })
        assertTrue(fixture.events.of(text).none { it is TaskEvent.ToolCallRequested })
        for (task in listOf(call, noPlan)) {
            val requested = fixture.events.of(task).filterIsInstance<TaskEvent.ToolCallRequested>().single()
            assertTrue(requested.deniedCallIds.isEmpty())
            val result = fixture.events.of(task).filterIsInstance<TaskEvent.ToolResult>().single()
            assertEquals(requested.calls.single().call.id, result.modelCallId)
            assertEquals(false, result.outcome.succeeded)
            assertTrue(result.outcome.output.startsWith("This call was not allowed here"))
        }
        assertEquals(0, fixture.toolCalls)
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun zipInstallCardShowsSourceRevisionAndFilesAndDeclineLeavesTheListUnchanged() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val artifact = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")
        val declined = fixture.install(runner, chat.conversationId, artifact)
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

        val approved = fixture.install(runner, chat.conversationId, artifact)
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
        fixture.install(runner, chat.conversationId, changed)
        runCurrent()
        val card = runner.pendingApprovals.value.values.single().event.approval.call.description
        assertEquals(JsonPrimitive(SkillFixtures.FIXTURE_CHANGED_DIGEST), card.args["skillRevision"])
        assertEquals(SkillFixtures.FIXTURE_DIGEST, fixture.store.open().active().single().digest)
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(SkillFixtures.FIXTURE_CHANGED_DIGEST, fixture.store.open().active().single().digest)
        // An npm archive names its package on the card.
        fixture.install(runner, chat.conversationId, SkillArtifact.fromArchive(SkillFixtures.resource("fixture.tgz"), "fixture.tgz"))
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
            flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done())
        })
        val task = runner.submit(chat)
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        // Only the runner's own install tool is offered; the provider's skill_run never is.
        assertEquals(listOf(listOf("skill_install")), tools)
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
        val system = fixture.requests.single().afterPrompt().filter { it.role == Role.SYSTEM }.map { it.content }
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
        // Fill the budget exactly: the 400,000-token window less its output reserve, in characters, less the pinned project rules,
        // index and fixture tool.
        val budget = ContextBudget.requestChars(ContextAssembler.DEFAULT_CONTEXT_LIMIT)
        val basePrompt = BasePrompt.render(listOf("shell_fixture"), BasePrompt.Setting(Origin.User, WorkspaceScope.Project("project")))
        val fixed = (32 + basePrompt.length) + (32 + PROJECT_RULES.length) + (32 + oneIndex.length) +
            (64 + "shell_fixture".length + "Fixture tool".length + 2) + 32
        val request = chat.copy(input = "x".repeat((budget - fixed).toInt()))
        val runner = fixture.runner(withPlans = false)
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
                latest.role == Role.TOOL || latest.content == "later" -> flowOf(LlmChunk.TextDelta("ok"), LlmChunk.Done())
                else -> flowOf(LlmChunk.ToolCallDelta(0, "shell_fixture", "{}"), LlmChunk.Done())
            }
        })
        val task = runner.submit(chat)
        runCurrent()
        val chatApproval = runner.approvalId()
        val install = fixture.install(runner, chat.conversationId, sample)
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
        val pinned = fixture.requests.map { request -> request.afterPrompt().filter { it.role == Role.SYSTEM }.map { it.content } }
        assertEquals(4, pinned.size)
        assertEquals(original, pinned[0])
        assertEquals(original, pinned[1]) // The repair instruction is a user message at the end, not a pin.
        assertEquals(original, pinned[2])
        assertEquals(listOf(PROJECT_RULES, SkillIndex.message(listOf(installed(sample), installed(other)), false)), pinned[3])
    }

    @Test
    fun approvedWorkThatExpiresOrIsCancelledInQueueNeverWrites() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner(modelReply = { flow { awaitCancellation() } })
        val expired = fixture.install(runner, chat.conversationId, sample)
        runCurrent()
        val expiredApproval = runner.approvalId()
        val cancelled = fixture.install(runner, chat.conversationId, sample)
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
        val task = fixture.install(first, chat.conversationId, sample)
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

    // --- 6.14: the model's skill_install over a stored plan

    private fun installReply(digest: () -> String): (LlmRequest) -> Flow<LlmChunk> = { request ->
        if (request.messages.last().role == Role.TOOL) flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
        else flowOf(LlmChunk.ToolCallDelta(0, "skill_install", """{"plan":"${digest()}"}"""), LlmChunk.Done())
    }

    @Test
    fun theModelInstallsTheApprovedPlanOfItsOwnConversation() = runTest {
        val fixture = Fixture(this)
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat)
        runCurrent()

        val pending = runner.pendingApprovals.value.values.single().event.approval
        assertEquals(RiskAssessment.PERSISTENT, pending.risk)
        assertEquals("skill_install", pending.call.call.name)
        assertEquals(SkillInstallTool.installDescription(plan), pending.call.description)
        assertEquals(JsonPrimitive(COMMIT), pending.call.description.args["skillCommit"])
        assertEquals(JsonPrimitive(GITHUB_SOURCE), pending.call.description.args["source"])
        assertEquals(JsonPrimitive(sample.digest), pending.call.description.args["skillRevision"])
        assertEquals(0, fixture.store.writes)
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()

        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(1, fixture.store.writes)
        assertEquals(sample.digest, fixture.store.open().active().single().digest)
        assertEquals(true, fixture.events.of(task).filterIsInstance<TaskEvent.ToolResult>().single().outcome.succeeded)
        assertNull(fixture.plans.plan(chat.conversationId))
        assertEquals(0, fixture.toolCalls)
    }

    /** 6.15: a marketplace plan's card names the plugin, the marketplace and the plugin parts that are not installed. */
    @Test
    fun aMarketplacePlanCardShowsThePluginTheMarketplaceAndTheSkippedParts() = runTest {
        val fixture = Fixture(this)
        val origin = SkillPluginOrigin(
            "acme-market", "document-skills", listOf(SkillPluginPart.HOOKS, SkillPluginPart.COMMANDS, SkillPluginPart.MCP_SERVERS),
        )
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT, origin)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat)
        runCurrent()

        val card = runner.pendingApprovals.value.values.single().event.approval.call.description
        assertEquals(SkillInstallTool.installDescription(plan), card)
        assertEquals(JsonPrimitive("document-skills"), card.args["skillPlugin"])
        assertEquals(JsonPrimitive("acme-market"), card.args["skillMarketplace"])
        // Stable tokens in a fixed order, whatever order the resolver found them in.
        assertEquals(JsonPrimitive("commands,hooks,mcp_servers"), card.args["skillSkippedParts"])
        assertEquals(JsonPrimitive(COMMIT), card.args["skillCommit"])
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(sample.digest, fixture.store.open().active().single().digest)

        // No skipped parts: the field is absent. No plugin: none of the plugin fields.
        val bare = SkillInstallTool.installDescription(
            fixture.plans.stage("other", sample, GITHUB_SOURCE, COMMIT, SkillPluginOrigin("m", "p", emptyList())),
        )
        val pluginKeys = setOf("skillPlugin", "skillMarketplace", "skillSkippedParts")
        assertEquals(setOf("skillPlugin", "skillMarketplace"), bare.args.keys.intersect(pluginKeys))
        val direct = SkillInstallTool.installDescription(fixture.plans.stage("direct", sample, GITHUB_SOURCE, COMMIT))
        assertTrue(direct.args.keys.intersect(pluginKeys).isEmpty())
        assertEquals(direct.args, card.args.filterKeys { it !in pluginKeys })

        assertFailsWith<IllegalArgumentException> { SkillPluginOrigin("", "p", emptyList()) }
        assertFailsWith<IllegalArgumentException> { SkillPluginOrigin("m", "p\u0000", emptyList()) }
        assertFailsWith<IllegalArgumentException> { SkillPluginOrigin("m", "x".repeat(129), emptyList()) }
    }

    @Test
    fun aPlanMadeInConversationAIsDeniedInConversationB() = runTest {
        val fixture = Fixture(this)
        val plan = fixture.plans.stage("conversation-a", sample, GITHUB_SOURCE, COMMIT)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat.copy(conversationId = "conversation-b"))
        runCurrent()

        // The plan of another conversation is refused as an error result, and the task goes on.
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
        assertEquals(false, fixture.events.of(task).filterIsInstance<TaskEvent.ToolResult>().single().outcome.succeeded)
        assertTrue(fixture.events.of(task).none { it is TaskEvent.ApprovalRequested })
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(0, fixture.store.writes)
        // The plan stays with conversation A.
        assertEquals(plan.digest, fixture.plans.plan("conversation-a")?.digest)
    }

    @Test
    fun aPlanReplacedAfterApprovalFailsApprovalChangedAndInstallsNothing() = runTest {
        val fixture = Fixture(this)
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat)
        runCurrent()
        val approval = runner.approvalId()
        fixture.plans.stage(chat.conversationId, artifact(description = "replaced"), GITHUB_SOURCE, COMMIT)
        assertTrue(runner.resolve(approval, ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(FailureReason.APPROVAL_CHANGED, fixture.events.failure(task))
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.store.open().active().isEmpty())
    }

    @Test
    fun aPlanWhoseFilesChangedAfterApprovalFailsApprovalChangedAndInstallsNothing() = runTest {
        val fixture = Fixture(this)
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat)
        runCurrent()
        fixture.plans.filesChanged = true
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(FailureReason.APPROVAL_CHANGED, fixture.events.failure(task))
        assertTrue(fixture.events.of(task).any { it is TaskEvent.ToolExecutionDenied })
        assertEquals(0, fixture.store.writes)
    }

    @Test
    fun aPlanReplacedJustBeforeAnInstallAllowedByAProjectRuleIsAnErrorResultAndTheTaskGoesOn() = runTest {
        val fixture = Fixture(this)
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT)
        val rules = FakeRules().also { it.put("proj", "skill_install", ProjectRuleEffect.ALLOW) }
        val runner = fixture.runner(
            workspace = ConversationWorkspace.Project("project", "proj"), projectRules = rules, modelReply = installReply { plan.digest },
        )
        // The plan still holds the digest when the call is checked, but its files are gone when the install starts.
        fixture.plans.filesChanged = true
        val task = runner.submit(chat)
        runCurrent()

        val events = fixture.events.of(task)
        assertTrue(events.none { it is TaskEvent.ApprovalRequested })
        assertTrue(events.none { it is TaskEvent.ToolExecutionDenied })
        val result = events.filterIsInstance<TaskEvent.ToolResult>().single()
        assertEquals(false, result.outcome.succeeded)
        assertNull(result.source)
        assertIs<TaskEvent.TaskFinished>(events.last())
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.store.open().active().isEmpty())
    }

    @Test
    fun aScreenPlanReplacedBeforeApprovalFailsApprovalChangedAndInstallsNothing() = runTest {
        val fixture = Fixture(this)
        val runner = fixture.runner()
        val task = fixture.install(runner, chat.conversationId, sample)
        runCurrent()
        fixture.plans.stage(chat.conversationId, artifact(description = "replaced"), SkillArtifact.LOCAL_SOURCE)
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()

        assertEquals(FailureReason.APPROVAL_CHANGED, fixture.events.failure(task))
        assertEquals(0, fixture.store.writes)
        fixture.assertNoDispatch()
    }

    @Test
    fun stoppingDuringTheModelsCommitStillRecordsTheInstallation() = runTest {
        val fixture = Fixture(this)
        val releaseWrite = CompletableDeferred<Unit>()
        var writeStarted = false
        fixture.store.beforePublish = {
            writeStarted = true
            releaseWrite.await()
        }
        val plan = fixture.plans.stage(chat.conversationId, sample, GITHUB_SOURCE, COMMIT)
        val runner = fixture.runner(modelReply = installReply { plan.digest })
        val task = runner.submit(chat)
        runCurrent()
        assertTrue(runner.resolve(runner.approvalId(), ApprovalDecision.APPROVE))
        runCurrent()
        assertTrue(writeStarted)

        runner.cancel(task)
        releaseWrite.complete(Unit)
        runCurrent()

        val result = fixture.events.of(task).filterIsInstance<TaskEvent.ToolResult>().single()
        assertEquals(true, result.outcome.succeeded)
        assertEquals(sample.digest, fixture.store.open().active().single().digest)
    }

    /** The same zip from the Skills screen and from a link: equal content fields and digest; only provenance differs. */
    @Test
    fun screenAndAgentCardsForTheSameZipShowTheSameFieldsAndDigest() = runTest {
        val fixture = Fixture(this)
        val zip = SkillArtifact.fromArchive(SkillFixtures.resource("fixture.zip"), "fixture.zip")
        val runner = fixture.runner(modelReply = installReply { checkNotNull(fixture.plans.plan("agent")).digest })
        fixture.install(runner, "screen", zip)
        runCurrent()
        fixture.plans.stage("agent", zip, "https://downloads.example/fixture.zip")
        runner.submit(chat.copy(conversationId = "agent"))
        runCurrent()

        val cards = runner.pendingApprovals.value.values.associate { it.conversationId to it.event.approval.call.description }
        val screen = cards.getValue("screen").args
        val agent = cards.getValue("agent").args
        assertEquals(cards.getValue("screen").key, cards.getValue("agent").key)
        assertEquals(JsonPrimitive(SkillFixtures.FIXTURE_DIGEST), screen["skillRevision"])
        assertEquals(screen["skillRevision"], agent["skillRevision"])
        val provenance = setOf("source", "skillSourceDocument")
        assertEquals(screen.filterKeys { it !in provenance }, agent.filterKeys { it !in provenance })
        assertEquals(setOf("skillSourceDocument"), screen.keys - agent.keys)
        assertEquals(JsonPrimitive("https://downloads.example/fixture.zip"), agent["source"])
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
                flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done())
            } else {
                flowOf(LlmChunk.ToolCallDelta(0, "skill_read", """{"skill":"long-guide","path":"SKILL.md"}"""), LlmChunk.Done())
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
    fun theIndexMentionsScriptsOnlyWhenTheTaskCanRunShellExec() = runTest {
        val fixture = Fixture(this)
        fixture.store.open().install(artifact())
        val shellExec = ToolProvider {
            listOf(object : Tool {
                override val name = "shell_exec"
                override val description = "Run"
                override val inputSchema = JsonObject(emptyMap())
                // As in :userland since 6.17: a plain chat's scratch meets this need too.
                override val workspaceNeed = WorkspaceNeed.ANY
                override fun assess(args: JsonObject) = RiskAssessment.PERSISTENT
                override fun describe(args: JsonObject) = UiText("shell_exec")
                override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome("ran")
            })
        }
        // Without a run tool (no userland on this device) the index promises no scripts.
        fixture.runner().submit(chat)
        runCurrent()
        fixture.runner(extraTools = listOf(shellExec), workspace = ConversationWorkspace.Plain).submit(chat.copy(conversationId = "plain"))
        runCurrent()
        fixture.runner(extraTools = listOf(shellExec)).submit(chat.copy(conversationId = "project"))
        runCurrent()
        val (none, plain, project) = fixture.requests.map { request -> request.messages.single { it.role == Role.SYSTEM && "Installed skills" in it.content }.content }
        assertEquals(SkillIndex.message(listOf(installed(artifact())), canRunShell = false), none)
        assertTrue("skill_read" in none && "shell_exec" !in none && "script" !in none)
        // Plain chats run skill scripts in their own scratch workspace (6.17), so their index mentions them.
        assertEquals(SkillIndex.message(listOf(installed(artifact())), canRunShell = true), plain)
        assertEquals(plain, project)
        assertTrue("shell_exec" in project && "shell_process_start" in project && "/skills/<name>" in project)
        assertTrue(fixture.requests.flatMap { it.messages }.none { "sample marker" in it.content })
    }

    private class Fixture(
        private val test: TestScope,
        val store: DurableCatalog = DurableCatalog(),
        val events: DurableEvents = DurableEvents(),
    ) {
        val requests = mutableListOf<LlmRequest>()
        val plans = DurablePlans(store)
        var toolCalls = 0
        var registryReads = 0
        var budgetReads = 0

        /** The Skills screen's path: stage a plan in [conversationId], then queue its install card. */
        suspend fun install(runner: TaskRunner, conversationId: String, artifact: SkillArtifact, source: String = SkillArtifact.LOCAL_SOURCE): String {
            val plan = plans.stage(conversationId, artifact, source)
            return runner.submitSkillInstall(conversationId, plan.digest)
        }

        fun runner(
            scope: CoroutineScope = test.backgroundScope,
            toolName: String = "shell_fixture",
            catalog: SkillCatalog = store.open(),
            extraTools: List<ToolProvider> = emptyList(),
            workspace: ConversationWorkspace = ConversationWorkspace.Project("project"),
            withPlans: Boolean = true,
            projectRules: ProjectRulePort? = null,
            modelReply: (LlmRequest) -> Flow<LlmChunk> = { request ->
                flowOf(LlmChunk.TextDelta(request.messages.last { it.role == Role.SYSTEM }.content), LlmChunk.Done())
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
                skillPlans = if (withPlans) plans else null,
                projectRules = projectRules,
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
    class DurableCatalog {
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

    /** One plan per conversation, held by value; [installPlan] publishes through the durable catalog. */
    class DurablePlans(private val store: DurableCatalog) : SkillPlanPort {
        private class Staged(val artifact: SkillArtifact, val commit: String?, val plugin: SkillPluginOrigin?)

        private val staged = mutableMapOf<String, Staged>()
        /** Makes the next install find the staged files changed, as if the plan folder was edited after approval. */
        var filesChanged = false

        override suspend fun stage(
            conversationId: String,
            artifact: SkillArtifact,
            source: String,
            commit: String?,
            plugin: SkillPluginOrigin?,
        ): SkillInstallPlan {
            staged[conversationId] = Staged(artifact.withInstallApproval(source, artifact.localDocumentName), commit, plugin)
            return checkNotNull(plan(conversationId))
        }

        override fun plan(conversationId: String): SkillInstallPlan? = staged[conversationId]?.let { entry ->
            val artifact = entry.artifact
            SkillInstallPlan(
                conversationId, artifact.id, artifact.version, artifact.packageName, checkNotNull(artifact.installSource),
                artifact.localDocumentName, entry.commit, artifact.manifest, entry.plugin,
            )
        }

        override suspend fun installPlan(conversationId: String, digest: String): SkillPlanInstall {
            val artifact = staged[conversationId]?.artifact?.takeIf { it.digest == digest && !filesChanged }
                ?: return SkillPlanInstall.PLAN_CHANGED
            store.open().install(artifact)
            staged.remove(conversationId)
            return SkillPlanInstall.INSTALLED
        }

        override suspend fun deletePlan(conversationId: String) {
            staged.remove(conversationId)
        }

        override suspend fun sweepPlans(liveConversationIds: suspend () -> Set<String>) {
            staged.keys.retainAll(liveConversationIds())
        }
    }

    private class DurableEvents : EventRepository {
        private class Row(val workspaceId: String?, val maxLlmCalls: Int?, val kind: TaskKind?)

        private val conversations = mutableMapOf<String, String>()
        private val rows = mutableMapOf<String, Row>()

        /** True stores the task row's limit and kind, as the database does since the version that restores approvals (AD-22). */
        var keepsRowDetails = false
        private val log = MutableStateFlow<List<Pair<String, String>>>(emptyList())
        var nextId = 0
        var beforeAppend: (TaskEvent) -> Unit = {}

        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
            conversations[taskId] = request.conversationId
            rows[taskId] = Row(workspaceId, maxLlmCalls, kind)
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
            when {
                of(task).lastOrNull()?.needsRecovery == false -> null
                !keepsRowDetails -> UnfinishedTask(task, conversation)
                else -> rows.getValue(task).let { UnfinishedTask(task, conversation, Origin.User, it.workspaceId, it.maxLlmCalls, it.kind) }
            }
        }

        fun of(task: String) = read(log.value, conversations.getValue(task)).filter { it.taskId == task }
        fun failure(task: String) = assertIs<TaskEvent.TaskFailed>(of(task).last()).reason

        private fun read(events: List<Pair<String, String>>, conversationId: String) = events.mapNotNull { (id, json) ->
            if (id == conversationId) TaskEventJson.decode(json) else null
        }
    }

    private companion object {
        const val PROJECT_RULES = "project rules"
        const val COMMIT = "0123456789abcdef0123456789abcdef01234567"
        const val GITHUB_SOURCE = "https://github.com/example/skills/tree/$COMMIT/sample"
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
