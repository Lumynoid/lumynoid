package dev.lusalhi.lumynoid.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SkillRunTest {
    @Test
    fun declinedExpiredAndUnapprovedInvocationsCannotLaunch() = runTest {
        val fixture = Fixture(this)
        val denied = fixture.submit()
        runCurrent()
        assertTrue(fixture.runs.isEmpty())
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.DENY))
        runCurrent()
        assertEquals(ApprovalResolution.DENIED, fixture.resolution(denied))

        val expired = fixture.submit()
        runCurrent()
        val expiredGrant = fixture.approval.id
        advanceTimeBy(TTL)
        runCurrent()
        assertFalse(fixture.runner.resolve(expiredGrant, ApprovalDecision.APPROVE))
        assertEquals(ApprovalResolution.EXPIRED, fixture.resolution(expired))
        assertTrue(fixture.runs.isEmpty())
    }

    @Test
    fun approvedRunThatExpiresWhileRevalidatingDoesNotStart() = runTest {
        val fixture = Fixture(this)
        val task = fixture.submit()
        runCurrent()
        val approval = fixture.approval
        fixture.catalog.beforeRead = { delay(TTL) }
        assertTrue(fixture.runner.resolve(approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        advanceTimeBy(TTL)
        runCurrent()
        assertTrue(fixture.runs.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(fixture.events.of(task).last()).reason)
    }

    @Test
    fun approvedRunThatExpiresWhilePreparingWorkerDoesNotStart() = runTest {
        val fixture = Fixture(this)
        val task = fixture.submit()
        runCurrent()
        fixture.beforeLaunch = { delay(TTL) }
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        advanceTimeBy(TTL)
        runCurrent()
        assertTrue(fixture.runs.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, assertIs<TaskEvent.TaskFailed>(fixture.events.of(task).last()).reason)
    }

    @Test
    fun approvalBindsArgsAndReadOnlySnapshotAndCannotAuthorizeTheNextCall() = runTest {
        val fixture = Fixture(this, repeat = true)
        val bytes = "one selected file".encodeToByteArray()
        val input = SkillInput.snapshot("chosen.txt", bytes)
        val task = fixture.submit(input)
        bytes.fill(0)
        runCurrent()
        val first = fixture.approval
        assertEquals(JsonPrimitive("[\"node\",\"index.cjs\",\"first\"]"), first.call.description.args["skillCommand"])
        assertEquals(JsonPrimitive(input.sha256), first.call.description.args["skillInputSha256"])
        assertEquals(JsonPrimitive(fixture.catalog.current!!.cli!!.sha256), first.call.description.args["skillArchiveSha256"])
        assertTrue(fixture.runner.resolve(first.id, ApprovalDecision.APPROVE))
        runCurrent()
        val invocation = fixture.runs.single()
        assertEquals(listOf("first"), invocation.args)
        assertEquals("one selected file", invocation.input!!.open().use { it.readBytes().decodeToString() })
        assertTrue(invocation.publicInternet)
        val next = fixture.approval
        assertNotEquals(first.id, next.id)
        assertEquals(JsonPrimitive(false), next.call.description.args["skillInternet"])
        assertFalse(fixture.runner.resolve(first.id, ApprovalDecision.APPROVE))
        assertTrue(fixture.runner.resolve(next.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(listOf("second"), fixture.runs.last().args)
        assertFalse(fixture.runs.last().publicInternet)
        assertIs<TaskEvent.TaskFinished>(fixture.events.of(task).last())
    }

    @Test
    fun replacingArchiveWithSameVersionWhileAwaitingApprovalFailsClosed() = runTest {
        val fixture = Fixture(this)
        val id = fixture.submit()
        runCurrent()
        val displayed = fixture.approval
        val previous = fixture.catalog.current!!
        fixture.catalog.install(skill("replaced"))
        assertEquals(previous.version, fixture.catalog.current!!.version)
        assertEquals(previous.sha256, fixture.catalog.current!!.sha256)
        assertTrue(fixture.runner.resolve(displayed.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(FailureReason.APPROVAL_CHANGED, assertIs<TaskEvent.TaskFailed>(fixture.events.of(id).last()).reason)
        assertTrue(fixture.runs.isEmpty())
    }

    @Test
    fun installOnlyPublishesTheExactArchiveAfterOfflineVerification() = runTest {
        val fixture = Fixture(this)
        val packageRevision = skill("another package revision")
        val before = fixture.catalog.current
        val declined = fixture.runner.submitSkillInstall("chat", packageRevision)
        runCurrent()
        assertTrue(fixture.verifications.isEmpty())
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.DENY))
        runCurrent()
        assertEquals(ApprovalResolution.DENIED, fixture.resolution(declined))
        assertEquals(before, fixture.catalog.current)

        fixture.failInstall = true
        val failed = fixture.runner.submitSkillInstall("chat", packageRevision)
        runCurrent()
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(FailureReason.SKILL_INSTALL_FAILED, assertIs<TaskEvent.TaskFailed>(fixture.events.of(failed).last()).reason)
        assertEquals(before, fixture.catalog.current)
        fixture.failInstall = false
        val approved = fixture.runner.submitSkillInstall("chat", packageRevision)
        runCurrent()
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        val archiveDigest = checkNotNull(packageRevision.cli).sha256
        assertEquals(listOf(archiveDigest, archiveDigest), fixture.verifications)
        assertEquals(archiveDigest, fixture.catalog.current!!.cli!!.sha256)
        assertTrue(fixture.events.of(approved).filterIsInstance<TaskEvent.ToolResult>().single().outcome.succeeded == true)
    }

    @Test
    fun stoppingApprovedCodeCancelsExecutionAndRecordsInterruption() = runTest {
        val fixture = Fixture(this, hold = true)
        val task = fixture.submit()
        runCurrent()
        assertTrue(fixture.runner.resolve(fixture.approval.id, ApprovalDecision.APPROVE))
        runCurrent()
        assertEquals(1, fixture.runs.size)
        fixture.runner.cancel(task)
        runCurrent()
        assertTrue(fixture.runtimeCancelled)
        assertIs<TaskEvent.TaskCancelled>(fixture.events.of(task).last())
    }

    private class Fixture(scope: TestScope, repeat: Boolean = false, hold: Boolean = false) {
        val catalog = Catalog(skill("original"))
        val events = Events()
        val runs = mutableListOf<CliSkillInvocation>()
        val verifications = mutableListOf<String>()
        var runtimeCancelled = false
        var failInstall = false
        var beforeLaunch: suspend () -> Unit = {}
        val runner = TaskRunner(
            llm = LlmPort { request ->
                val count = request.messages.count { it.role == Role.TOOL }
                if (request.tools.none { it.name == "skill_run" } || count > (if (repeat) 1 else 0)) {
                    flowOf(LlmChunk.TextDelta("done"), LlmChunk.Done)
                } else {
                    val json = if (count == 0) """{"skill":"fixture","args":["first"],"publicInternet":true}"""
                    else """{"skill":"fixture","args":["second"],"publicInternet":false}"""
                    flowOf(LlmChunk.ToolCallDelta(0, "skill_run", json), LlmChunk.Done)
                }
            },
            events = events,
            scope = scope.backgroundScope,
            clock = Clock { scope.testScheduler.currentTime },
            elapsedMillis = { scope.testScheduler.currentTime },
            resolveWorkspace = { ConversationWorkspace.Plain },
            skillCatalog = catalog,
            cliSkillRuntime = object : CliSkillRuntime {
                override val available = true
                override suspend fun verifyInstall(packageRevision: CliSkillPackage) {
                    verifications += packageRevision.sha256
                    if (failInstall) throw IOException("fixture failure")
                }
                override suspend fun run(invocation: CliSkillInvocation): ToolOutcome {
                    beforeLaunch()
                    invocation.requireUnexpired()
                    runs += invocation
                    if (hold) try {
                        awaitCancellation()
                    } finally {
                        runtimeCancelled = true
                    }
                    return ToolOutcome("fixture output", succeeded = true)
                }
            },
        )
        val approval get() = runner.pendingApprovals.value.values.single().event.approval
        suspend fun submit(input: SkillInput? = null) = runner.submit(TaskRequest(Origin.User, "chat", "run the skill"), input)
        fun resolution(id: String) = events.of(id).filterIsInstance<TaskEvent.ApprovalResolved>().single().decision
    }

    private class Catalog(var current: SkillArtifact?) : SkillCatalog {
        var beforeRead: suspend () -> Unit = {}
        override suspend fun install(artifact: SkillArtifact) { current = artifact }
        override suspend fun active(): List<SkillArtifact> {
            beforeRead()
            return listOfNotNull(current)
        }
    }

    private class Events : EventRepository {
        private val events = MutableStateFlow<List<TaskEvent>>(emptyList())
        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?) = Unit
        override suspend fun append(conversationId: String, event: TaskEvent) { events.value += event }
        override fun observe(conversationId: String) = events
        override suspend fun history(conversationId: String) = events.value
        override suspend fun unfinishedTasks() = emptyList<UnfinishedTask>()
        fun of(task: String) = events.value.filter { it.taskId == task }
    }

    private companion object {
        const val TTL = 12 * 60 * 60 * 1000L

        fun skill(code: String): SkillArtifact {
            val files = mapOf(
                "SKILL.md" to "---\nname: fixture\nmetadata:\n  version: 1.0.0\n---\nRun the approved fixture.\n",
                "package.json" to """{"name":"fixture","version":"1.0.0","bin":"index.cjs"}""",
                "index.cjs" to code,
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
            return SkillArtifact.fromNpmArchive(archive.toByteArray())
        }
    }
}
