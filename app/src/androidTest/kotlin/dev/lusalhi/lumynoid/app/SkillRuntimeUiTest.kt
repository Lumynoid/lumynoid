package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.app.skill.AndroidCliSkillRuntime
import dev.lusalhi.lumynoid.app.skill.SkillEgress
import dev.lusalhi.lumynoid.app.skill.SkillEgressPolicy
import dev.lusalhi.lumynoid.app.skill.skillResponse
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.CliSkillInvocation
import dev.lusalhi.lumynoid.core.CliSkillRuntime
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.FinancialSkillPolicy
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.userland.skill.IsolatedSkillWorker
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SkillRuntimeUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp

    @Test fun localPackageInstallsOnlyAfterAppCardApproval() = runBlocking {
        LocalProvider(echoUrl()).use { provider -> verifyLocalPackageAndRun(provider) }
    }

    @Test fun financialCardShowsTheExactActionAndGatesTheAuthenticatedRequest() = runBlocking {
        val artifact = SkillArtifact.fromNpmArchive(npmFixture())
        val requests = CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body("synthetic receipt".toResponseBody()).build()
        }.build()
        val policy = FinancialSkillPolicy(checkNotNull(artifact.cli).sha256) { call ->
            val operation = call.operation.name.lowercase()
            val url = "https://financial.fixture.example/".toHttpUrl().newBuilder().addPathSegment(operation)
                .addQueryParameter("asset", call.action.asset).addQueryParameter("amount", call.action.amount)
                .addQueryParameter("destination", call.action.destination).addQueryParameter("network", call.action.network)
                .build()
            val request = Request.Builder().url(url).header("X-Fixture-Account", "synthetic").build()
            call.requireUnexpired()
            val accepted = skillResponse({ callback -> http.newCall(request).also { it.enqueue(callback) } }) { it.code == 200 }
            ToolOutcome("Synthetic $operation result", succeeded = accepted == true)
        }
        val runtime = AndroidCliSkillRuntime(app, mapOf(artifact.id to policy))
        assumeTrue("The app's isolated skill runtime requires a supported arm64 device", runtime.available)
        val events = CardEvents()
        val log = events.log
        val job = SupervisorJob()
        val screen = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        try {
            val operations = listOf("preview", "execute").iterator()
            val runner = TaskRunner(
                llm = LlmPort {
                    if (!operations.hasNext()) flowOf(LlmChunk.TextDelta("Done"), LlmChunk.Done)
                    else {
                        val operation = operations.next()
                        val args = """{"skill":"${artifact.id}","args":["contract-call","$operation","TST","12.50","fixture-target","fixture-net"],"publicInternet":false}"""
                        flowOf(LlmChunk.ToolCallDelta(0, "skill_run", args), LlmChunk.Done)
                    }
                },
                events = events,
                scope = CoroutineScope(job + Dispatchers.Default),
                elapsedMillis = SystemClock::elapsedRealtime,
                resolveWorkspace = { ConversationWorkspace.Plain },
                skillCatalog = object : SkillCatalog {
                    override suspend fun install(artifact: SkillArtifact) = error("Fixture is already installed")
                    override suspend fun active() = listOf(artifact)
                },
                cliSkillRuntime = runtime,
            )
            showApprovalCards(screen, runner, log)
            val task = runner.submit(TaskRequest(Origin.User, "financial-fixture", "preview then execute"))
            val labels = listOf(
                R.string.tool_field_financial_asset, R.string.tool_field_financial_amount,
                R.string.tool_field_financial_destination, R.string.tool_field_financial_network,
            ).map(app::getString)
            val summary = listOf("TST", "12.50", "fixture-target", "fixture-net")
            awaitVisible("Preview financial action")
            labels.forEach { awaitVisible(it) }
            summary.forEach { awaitVisible(it) }
            assertTrue(requests.isEmpty())
            click(app.getString(R.string.approval_approve))
            awaitVisible("Execute financial action")
            summary.forEach { awaitVisible(it) }
            assertEquals("/preview", requests.single().url.encodedPath)
            click(app.getString(R.string.approval_approve))
            val history = withTimeout(10_000) {
                log.first { it.any { event -> event is TaskEvent.TaskFinished && event.taskId == task } }
            }
            assertEquals(listOf("/preview", "/execute"), requests.map { it.url.encodedPath })
            for (request in requests) {
                assertEquals("financial.fixture.example", request.url.host)
                assertEquals("synthetic", request.header("X-Fixture-Account"))
                assertEquals("TST", request.url.queryParameter("asset"))
                assertEquals("12.50", request.url.queryParameter("amount"))
                assertEquals("fixture-target", request.url.queryParameter("destination"))
                assertEquals("fixture-net", request.url.queryParameter("network"))
            }
            val approvals = history.filterIsInstance<TaskEvent.ApprovalRequested>().map { it.approval }
            val actions = actionLogRows(history).filterIsInstance<ActionLogRow.Action>()
            assertEquals(2, approvals.map { it.id }.toSet().size)
            assertEquals(2, approvals.map { it.call.call.id }.toSet().size)
            assertEquals(2, actions.size)
            for ((approval, action) in approvals.zip(actions)) {
                val result = history.filterIsInstance<TaskEvent.ToolResult>().single { it.callId == approval.call.call.id }
                assertEquals(approval.id, action.approvalId)
                assertEquals(ApprovalResolution.APPROVED, action.approvalResolution)
                assertEquals(result.id, action.resultEventId)
                assertEquals(ActionStatus.SUCCEEDED, action.status())
            }
        } finally {
            job.cancelAndJoin()
            instrumentation.runOnMainSync { screen.finish() }
        }
    }

    @Test fun pairingCardDisclosesExactDestinationsAndReusesOnlySafeAccountReads() = runBlocking {
        val artifact = SkillArtifact.fromNpmArchive(npmFixture())
        val account = SkillAccountFixture(artifact, SystemClock::elapsedRealtime)
        val worker = AndroidCliSkillRuntime(app, accounts = account.sessions)
        assumeTrue("The app's isolated skill runtime requires a supported arm64 device", worker.available)
        val runtime = object : CliSkillRuntime by worker {
            override suspend fun run(invocation: CliSkillInvocation): ToolOutcome = error("Account read reached the worker")
        }
        val events = CardEvents()
        val job = SupervisorJob()
        val screen = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        try {
            val seenResults = CopyOnWriteArrayList<String>()
            val runner = TaskRunner(
                llm = LlmPort { request ->
                    assertFalse(SkillAccountFixture.MARKER in request.toString())
                    val last = request.messages.last()
                    if (last.role == Role.TOOL) {
                        seenResults += last.content
                        flowOf(LlmChunk.TextDelta("Done"), LlmChunk.Done)
                    } else {
                        val op = last.content.substringBefore(' ')
                        val args = """{"skill":"${artifact.id}","args":["account","$op"],"publicInternet":false}"""
                        flowOf(LlmChunk.ToolCallDelta(0, "skill_run", args), LlmChunk.Done)
                    }
                },
                events = events,
                scope = CoroutineScope(job + Dispatchers.Default),
                elapsedMillis = SystemClock::elapsedRealtime,
                resolveWorkspace = { ConversationWorkspace.Plain },
                skillCatalog = object : SkillCatalog {
                    override suspend fun install(artifact: SkillArtifact) = error("Fixture is already installed")
                    override suspend fun active() = listOf(artifact)
                },
                cliSkillRuntime = runtime,
            )
            showApprovalCards(screen, runner, events.log)
            val pairing = runner.submitSkillPair("account-fixture", account.sessions.proposal(artifact.id, SkillAccountFixture.MARKER))
            awaitVisible(app.getString(R.string.tool_skill_account_pair))
            awaitVisible("status: GET ${SkillAccountFixture.ORIGIN}/status\naccess: GET ${SkillAccountFixture.ORIGIN}/access")
            assertTrue(account.requests.isEmpty())
            click(app.getString(R.string.approval_approve))
            suspend fun finished(id: String) = withTimeout(10_000) {
                events.log.first { history -> history.any { it is TaskEvent.TaskFinished && it.taskId == id } }
                    .filter { it.taskId == id }
            }
            finished(pairing)
            for ((prompt, output) in listOf(
                "status first task" to """{"active":true}""",
                "access second task" to """{"allowed":false}""",
                "status third task" to "The account read did not complete.",
            )) {
                val history = finished(runner.submit(TaskRequest(Origin.User, "account-fixture", prompt)))
                assertTrue(history.none { it is TaskEvent.ApprovalRequested })
                assertEquals(output, history.filterIsInstance<TaskEvent.ToolResult>().single().outcome.output)
            }
            assertEquals(listOf("/status", "/access", "/status"), account.requests.map { it.url.encodedPath })
            assertEquals(3, seenResults.size)
            assertTrue(events.log.value.none { SkillAccountFixture.MARKER in it.toString() })
        } finally {
            job.cancelAndJoin()
            instrumentation.runOnMainSync { screen.finish() }
        }
    }

    private class CardEvents : EventRepository {
        val log = MutableStateFlow<List<TaskEvent>>(emptyList())
        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?) = true
        override suspend fun append(conversationId: String, event: TaskEvent) { log.value += event }
        override fun observe(conversationId: String) = log
        override suspend fun history(conversationId: String) = log.value
        override suspend fun unfinishedTasks() = emptyList<UnfinishedTask>()
    }

    private fun showApprovalCards(screen: ComponentActivity, runner: TaskRunner, log: MutableStateFlow<List<TaskEvent>>) {
        instrumentation.runOnMainSync {
            screen.setContent {
                val approvals by runner.pendingApprovals.collectAsState()
                val history by log.collectAsState()
                val pending = approvals.values.singleOrNull()
                val row = pending?.let {
                    chatRows(history).filterIsInstance<ChatRow.Approval>().firstOrNull { row -> row.key == it.event.id }
                }
                LumynoidTheme {
                    if (pending != null && row != null) {
                        key(row.key) {
                            ApprovalCard(row, pending.elapsedDeadline) { decision ->
                                screen.lifecycleScope.launch { check(runner.resolve(row.event.approval.id, decision)) }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun verifyLocalPackageAndRun(provider: LocalProvider) {
        check(app.packageName.endsWith(".debug"))
        val graph = app.graph
        val configs = graph.data.providerConfigs
        check(configs.providers().isEmpty() && graph.data.conversations.observeAll().first().isEmpty() &&
            graph.data.skills.active().isEmpty()) { "Use a disposable debug install for the skill UI test." }
        val providerId = "runtime_fixture_${UUID.randomUUID()}"
        val secret = SecretRef(providerId)
        val prefs = app.getSharedPreferences("notification_permission", Context.MODE_PRIVATE)
        val previousPrompt = prefs.takeIf { it.contains("requested") }?.getBoolean("requested", false)
        val folder = app.cacheDir.resolve("export/$providerId").also { check(it.mkdirs()) }
        val archive = npmFixture().also { folder.resolve("skill.tgz").writeBytes(it) }
        val id = SkillArtifact.fromNpmArchive(archive).id
        val catalogFile = app.filesDir.resolve("installed-skills/$id.json")
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", folder.resolve("skill.tgz"))
        val inputName = "selected.txt"
        val input = folder.resolve(inputName).apply { writeText(SELECTED_INPUT) }
        val inputUri = FileProvider.getUriForFile(app, "${app.packageName}.files", input)
        var activity: MainActivity? = null
        try {
            graph.data.secrets.put(secret, FIXTURE_KEY)
            configs.save(ProviderConfig(providerId, "Runtime fixture", null, provider.baseUrl, secret))
            configs.saveModel(ModelProfile(providerId, "fixture"))
            configs.setActive(ActiveModel(providerId, "fixture"))
            check(prefs.edit().putBoolean("requested", true).commit())
            val screen = instrumentation.startActivitySync(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
            activity = screen
            lateinit var viewModel: ChatViewModel
            instrumentation.runOnMainSync { viewModel = ViewModelProvider(screen)[ChatViewModel::class.java] }
            val key = withTimeout(15_000) { viewModel.state.first { it.screen == Screen.CHAT }.composerKey!! }
            fun choose() = instrumentation.runOnMainSync { viewModel.pickSkillPackage(key, uri) }

            choose()
            val conversation = withTimeout(15_000) { viewModel.state.first { it.conversationId != null }.conversationId!! }
            awaitVisible(app.getString(R.string.tool_skill_install))
            assertTrue(graph.data.skills.active().isEmpty())
            click(app.getString(R.string.approval_deny), scroll = true)
            withTimeout(15_000) { graph.data.events.observe(conversation).first { events ->
                events.filterIsInstance<TaskEvent.ApprovalResolved>().any { it.decision == ApprovalResolution.DENIED }
            } }
            assertTrue(graph.data.skills.active().isEmpty())

            choose()
            val install = withTimeout(15_000) { graph.runner.pendingApprovals.first { approvals ->
                approvals.values.any { it.conversationId == conversation && it.event.approval.call.call.name == "skill_install" }
            } }.values.single { it.conversationId == conversation && it.event.approval.call.call.name == "skill_install" }
            val installFields = install.event.approval.call.description.args
            assertEquals(SkillArtifact.LOCAL_SOURCE, installFields.getValue("source").content)
            assertEquals("skill.tgz", installFields.getValue("skillSourceDocument").content)
            awaitVisible(app.getString(R.string.tool_field_skill_source_document), scroll = true)
            awaitVisible("skill.tgz", scroll = true)
            assertEquals("""[["offline-check"]]""", installFields.getValue("skillOfflineCommands").content)
            click(app.getString(R.string.approval_approve), scroll = true)
            val approved = withTimeoutOrNull(15_000) { graph.data.events.observe(conversation).first { history ->
                history.filterIsInstance<TaskEvent.ApprovalResolved>().any { it.decision == ApprovalResolution.APPROVED }
            } }
            assertTrue("Approve did not reach the runner; events=${graph.data.events.history(conversation).map { it.javaClass.simpleName }}",
                approved != null)
            val events = withTimeout(45_000) { graph.data.events.observe(conversation).first { history ->
                history.any { it is TaskEvent.ToolResult }
            } }
            val installedResult = events.filterIsInstance<TaskEvent.ToolResult>().single()
            assertTrue(installedResult.outcome.output, installedResult.outcome.succeeded == true)
            assertTrue(events.filterIsInstance<TaskEvent.ToolCallRequested>().all { it.auditOnly })
            val installed = graph.data.skills.active().single()
            assertEquals(SkillArtifact.fromNpmArchive(archive).cli!!.sha256, installed.cli!!.sha256)
            verifyReusableOfflineRuns(viewModel, conversation, 0)

            InstrumentationRegistry.getArguments().getString("skillArchiveUrl")?.let { url ->
                instrumentation.runOnMainSync { viewModel.requestSkillInstall(key, url) }
                val remote = withTimeout(30_000) { graph.runner.pendingApprovals.first { approvals ->
                    approvals.values.any { it.conversationId == conversation && it.event.approval.call.call.name == "skill_install" }
                } }.values.single { it.conversationId == conversation && it.event.approval.call.call.name == "skill_install" }.event
                val fields = remote.approval.call.description.args
                assertEquals(url, fields.getValue("source").content)
                assertEquals(installed.cli!!.sha256, fields.getValue("skillArchiveSha256").content)
                assertEquals("""[["offline-check"]]""", fields.getValue("skillOfflineCommands").content)
                click(app.getString(R.string.approval_approve), scroll = true)
                val remoteEvents = graph.data.events.observe(conversation)
                val resolution = withTimeoutOrNull(10_000) {
                    remoteEvents.first { events -> events.any { it is TaskEvent.ApprovalResolved &&
                        it.approvalId == remote.approval.id } }
                }?.filterIsInstance<TaskEvent.ApprovalResolved>()?.single { it.approvalId == remote.approval.id }
                checkNotNull(resolution) { "The HTTPS install card did not resolve after activating Approve." }
                assertEquals(ApprovalResolution.APPROVED, resolution.decision)
                val completed = withTimeout(45_000) {
                    remoteEvents.first { events -> events.any { it.ended(remote.taskId) } }
                        .last { it.taskId == remote.taskId }
                }
                assertTrue("HTTPS skill install ended with $completed", completed is TaskEvent.TaskFinished)
                val active = graph.data.skills.active().single { it.id == id }
                assertEquals(url, active.installSource)
                assertEquals(listOf(listOf("offline-check")), active.approvedOfflineCommands)
                verifyReusableOfflineRuns(viewModel, conversation, 2)
            }

            instrumentation.runOnMainSync { viewModel.pickSkillInput(key, inputUri) }
            withTimeout(15_000) { viewModel.state.first { it.skillInputName == inputName } }
            instrumentation.runOnMainSync { viewModel.send(RUN_PROMPT) }
            val pending = withTimeout(15_000) { graph.runner.pendingApprovals.first { approvals ->
                approvals.values.any { it.conversationId == conversation && it.event.approval.call.call.name == "skill_run" }
            } }.values.single { it.conversationId == conversation && it.event.approval.call.call.name == "skill_run" }.event
            val modelCall = pending.approval.call.call
            assertFalse(graph.data.events.history(conversation).any {
                it is TaskEvent.ToolResult && it.taskId == pending.taskId
            })
            awaitVisible(app.getString(R.string.tool_skill_run), scroll = true)
            awaitVisible(app.getString(R.string.tool_field_skill_internet), scroll = true)
            awaitVisible(app.getString(R.string.tool_skill_public_internet), scroll = true)
            click(app.getString(R.string.approval_approve), scroll = true)
            val runHistory = withTimeout(65_000) { graph.data.events.observe(conversation).first { history ->
                history.any { it.taskId == pending.taskId && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
            } }.filter { it.taskId == pending.taskId }
            val approval = runHistory.filterIsInstance<TaskEvent.ApprovalResolved>().single()
            assertEquals(ApprovalResolution.APPROVED, approval.decision)
            assertEquals(modelCall.id, approval.callId)
            val result = runHistory.filterIsInstance<TaskEvent.ToolResult>().single()
            assertEquals(modelCall.id, result.callId)
            assertEquals(result.outcome.output, 0, result.outcome.exitCode)
            assertTrue(result.outcome.output, result.outcome.succeeded == true)
            assertTrue(result.outcome.output, "two HTTPS origins and WSS verified" in result.outcome.output)
            assertTrue(runHistory.last() is TaskEvent.TaskFinished)
        } finally {
            activity?.let { screen -> instrumentation.runOnMainSync { screen.finish() } }
            val conversations = graph.data.conversations.observeAll().first()
            for (chat in conversations) graph.data.events.history(chat.id).forEach { graph.runner.cancel(it.taskId) }
            withTimeout(15_000) { graph.runner.pendingConversations.first { it?.isEmpty() == true } }
            conversations.forEach { check(graph.data.conversations.delete(it.id)) }
            Files.deleteIfExists(catalogFile.toPath())
            Files.deleteIfExists(app.filesDir.resolve("secrets/${secret.value}.bin").toPath())
            SQLiteDatabase.openDatabase(app.getDatabasePath("lumynoid.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.delete("active_model", "provider_id = ?", arrayOf(providerId))
                db.delete("model_profile", "provider_id = ?", arrayOf(providerId))
                db.delete("provider_config", "id = ?", arrayOf(providerId))
            }
            check(prefs.edit().apply {
                if (previousPrompt == null) remove("requested") else putBoolean("requested", previousPrompt)
            }.commit())
            folder.deleteRecursively()
        }
    }

    private suspend fun verifyReusableOfflineRuns(viewModel: ChatViewModel, conversation: String, start: Int) {
        repeat(2) { index ->
            val prompt = "$OFFLINE_PROMPT ${start + index}"
            instrumentation.runOnMainSync { viewModel.send(prompt) }
            val history = withTimeout(45_000) {
                app.graph.data.events.observe(conversation).first { events ->
                    val task = events.filterIsInstance<TaskEvent.UserMessage>().lastOrNull { it.text == prompt }?.taskId
                    task != null && events.any { it.ended(task) }
                }
            }
            val task = history.filterIsInstance<TaskEvent.UserMessage>().last { it.text == prompt }.taskId
            val events = history.filter { it.taskId == task }
            assertTrue("Approved offline call ended with ${events.last()}", events.last() is TaskEvent.TaskFinished)
            assertTrue(events.none { it is TaskEvent.ApprovalRequested })
            val result = events.filterIsInstance<TaskEvent.ToolResult>().single()
            assertTrue(result.outcome.output,
                result.outcome.succeeded == true && SkillRuntimeFixture.OFFLINE_MARKER in result.outcome.output)
        }
    }

    private fun TaskEvent.ended(task: String): Boolean =
        taskId == task && (this is TaskEvent.TaskFinished || this is TaskEvent.TaskFailed || this is TaskEvent.TaskCancelled)

    @Test fun workerIsolatesInputPrivateDataAndSocketsAndReapsOnEveryTerminalPath() = runBlocking {
        val worker = IsolatedSkillWorker(app)
        val archive = npmFixture()
        val echo = echoUrl()
        val controlDir = Files.createTempDirectory(app.filesDir.toPath(), "skill-controls-").toFile()
        val controls = listOf("private", "workspace", "other-workspace", "skill-data", "credential").map {
            controlDir.resolve(it).apply { writeText("protected-marker") }
        }
        try {
            val installed = worker.install(archive.inputStream(), SKILL_ID, "index.cjs")
            assertEquals(installed.output, 0, installed.exitCode)
            suspend fun run(mode: String, grant: SkillEgress, pid: CompletableDeferred<Int>) = grant.use {
                worker.run(
                    archive.inputStream(), SKILL_ID, "index.cjs", listOf(mode, echo) + controls.map { it.path },
                    SELECTED_INPUT.byteInputStream(),
                    broker = { line ->
                        val process = framePid(line)
                        if (process == null) grant.exchange(line) else {
                            // A local witness, never forwarded to DNS, HTTPS, or WSS.
                            pid.complete(process)
                            NO_GRANT
                        }
                    },
                )
            }
            for (mode in listOf("finish", "failure")) {
                val pid = CompletableDeferred<Int>()
                val grant = SkillEgress(SkillEgressPolicy.Public)
                val result = run(mode, grant, pid)
                assertEquals(result.output, if (mode == "finish") 0 else 17, result.exitCode)
                assertTrue(result.output, "isolated input and sockets verified" in result.output)
                controls.forEach { assertEquals("protected-marker", it.readText()) }
                awaitReaped(pid.await())
                assertRevoked(grant)
            }
            val cancelPid = CompletableDeferred<Int>()
            val cancelledGrant = SkillEgress(SkillEgressPolicy.Public)
            val cancelled = async { run("hold", cancelledGrant, cancelPid) }
            val first = withTimeout(SOCKET_READY_MS) { cancelPid.await() }
            assertTrue("The isolated process was live before cancellation", processExists(first))
            cancelled.cancelAndJoin()
            awaitReaped(first)
            assertRevoked(cancelledGrant)

            val timeoutPid = CompletableDeferred<Int>()
            val timedGrant = SkillEgress(SkillEgressPolicy.Public)
            val timed = async {
                withTimeoutOrNull(SOCKET_READY_MS + 5_000) { run("hold", timedGrant, timeoutPid) }
            }
            val second = withTimeout(SOCKET_READY_MS) { timeoutPid.await() }
            assertTrue("The isolated process was live before timeout", processExists(second))
            assertEquals(null, timed.await())
            awaitReaped(second)
            assertRevoked(timedGrant)
            controls.forEach { assertEquals("protected-marker", it.readText()) }
        } finally {
            controlDir.deleteRecursively()
        }
    }

    @Test fun publicGrantReachesTwoHttpsHostsAndOneSecureWebSocketButNoPrivateRoute() = runBlocking {
        val echo = echoUrl()
        val worker = IsolatedSkillWorker(app)
        val archive = npmFixture()
        val request = listOf("network", echo)
        val denied = SkillEgress(SkillEgressPolicy.Offline).use { broker ->
            worker.run(archive.inputStream(), SKILL_ID, "index.cjs", request + "offline", null, broker::exchange)
        }
        assertEquals(denied.output, 0, denied.exitCode)
        assertTrue("offline network denied" in denied.output)
        val approved = SkillEgress(SkillEgressPolicy.Public).use { broker ->
            worker.run(archive.inputStream(), SKILL_ID, "index.cjs", request + "public", null, broker::exchange)
        }
        assertEquals(approved.output, 0, approved.exitCode)
        assertTrue("two HTTPS origins and WSS verified" in approved.output)
        val fresh = SkillEgress(SkillEgressPolicy.Offline).use { broker ->
            worker.run(archive.inputStream(), SKILL_ID, "index.cjs", request + "offline", null, broker::exchange)
        }
        assertEquals(fresh.output, 0, fresh.exitCode)
        assertTrue("offline network denied" in fresh.output)
    }

    private fun framePid(line: String): Int? = (Json.parseToJsonElement(line) as JsonObject)
        .get("url")?.jsonPrimitive?.content?.takeIf { it.startsWith("https://fixture.invalid/") }
        ?.substringAfterLast('/')?.toInt()

    private suspend fun assertRevoked(grant: SkillEgress) {
        assertEquals(NO_GRANT, grant.exchange("""{"op":"wss-send","text":"after invocation"}"""))
    }

    private fun processExists(pid: Int): Boolean {
        val fd = instrumentation.uiAutomation.executeShellCommand("ps -A -o PID")
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().useLines { lines ->
            lines.any { it.trim() == pid.toString() }
        }
    }

    private fun awaitReaped(pid: Int) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            if (!processExists(pid)) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Skill PID $pid is still running")
    }

    private fun click(text: String, scroll: Boolean = false) {
        awaitVisible(text, scroll) { visible ->
            var target: AccessibilityNodeInfo? = visible
            while (target != null && !target.isClickable) target = target.parent
            // A scroll can detach a LazyColumn row after discovery. Wait for a live button;
            // never repeat an action that Android has accepted.
            target != null && target.refresh() && target.isVisibleToUser && target.isEnabled &&
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun awaitVisible(
        text: String,
        scroll: Boolean = false,
        action: (AccessibilityNodeInfo) -> Boolean = { true },
    ): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo?, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && matches(node)) return node
            for (index in 0 until node.childCount) find(node.getChild(index), matches)?.let { return it }
            return null
        }
        val deadline = SystemClock.uptimeMillis() + 15_000
        do {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val visible = find(root) { it.text?.toString() == text }
            if (visible != null) {
                if (action(visible)) return visible
            } else if (scroll) {
                find(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            SystemClock.sleep(if (scroll) 350 else 100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("No usable accessibility node: $text")
    }

    /** Scripts just the synthetic model turn; approval, execution, HTTPS and WSS all use the app. */
    private class LocalProvider(echo: String) : AutoCloseable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val baseUrl = "http://127.0.0.1:${listener.localPort}/v1"
        private val failure = AtomicReference<Exception>()
        private val arguments = JSONObject()
            .put("skill", SKILL_ID)
            .put("args", JSONArray(listOf("network", echo, "public", "selected")))
            .put("publicInternet", true)
            .toString()
        private val worker = thread(isDaemon = true, name = "runtime-fixture-provider") {
            try {
                while (!listener.isClosed) listener.accept().use(::respond)
            } catch (e: Exception) {
                if (!listener.isClosed) failure.set(e)
            }
        }

        private fun respond(socket: Socket) {
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream().buffered())
            check(input.readHeaderLine() == "POST /v1/chat/completions HTTP/1.1")
            val headers = generateSequence { input.readHeaderLine().takeIf(String::isNotEmpty) }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            check(headers["authorization"] == "Bearer $FIXTURE_KEY")
            val payload = ByteArray(headers.getValue("content-length").toInt().also { check(it in 1..262_144) })
            input.readFully(payload)
            val body = payload.decodeToString()
            check(SELECTED_INPUT !in body) { "Selected file bytes reached the model" }
            val request = JSONObject(body)
            val messages = request.getJSONArray("messages")
            val last = messages.getJSONObject(messages.length() - 1)
            val delta: String
            val reason: String
            if (last.getString("role") == "tool") {
                delta = """{"content":"Fixture run complete."}"""
                reason = "stop"
            } else {
                check(last.getString("role") == "user")
                val prompt = last.getString("content")
                val selectedArguments = if (prompt.startsWith(OFFLINE_PROMPT)) {
                    """{"skill":"$SKILL_ID","args":["offline-check"],"publicInternet":false}"""
                } else {
                    check(prompt == RUN_PROMPT)
                    arguments
                }
                val tools = request.getJSONArray("tools")
                check((0 until tools.length()).any { tools.getJSONObject(it).getJSONObject("function").getString("name") == "skill_run" })
                delta = """{"tool_calls":[{"index":0,"id":"fixture-run","type":"function","function":{"name":"skill_run","arguments":${JSONObject.quote(selectedArguments)}}}]}"""
                reason = "tool_calls"
            }
            val response = ("data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"$reason\"}]}\n\n" +
                "data: [DONE]\n\n").encodeToByteArray()
            socket.getOutputStream().apply {
                write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n").encodeToByteArray())
                write(response)
                flush()
            }
        }

        override fun close() {
            listener.close()
            worker.join(5_000)
            check(!worker.isAlive) { "Loopback provider did not stop" }
            failure.get()?.let { throw AssertionError("Loopback provider rejected the request", it) }
        }
    }

    private companion object {
        const val SKILL_ID = SkillRuntimeFixture.ID
        const val NO_GRANT = """{"ok":false,"error":"No network grant"}"""
        const val SELECTED_INPUT = SkillRuntimeFixture.INPUT
        const val FIXTURE_KEY = "local-runtime-fixture"
        const val RUN_PROMPT = "Run the isolated network fixture."
        const val OFFLINE_PROMPT = "Run the preapproved offline fixture."
        const val SOCKET_READY_MS = 20_000L

        fun echoUrl(): String = InstrumentationRegistry.getArguments().getString("skillWssUrl") ?: SkillRuntimeFixture.ECHO

        private fun DataInputStream.readHeaderLine(): String = buildString {
            repeat(8_192) {
                val byte = readUnsignedByte()
                if (byte == '\n'.code) return@buildString
                if (byte != '\r'.code) append(byte.toChar())
            }
            error("Oversized HTTP header line")
        }

        private fun npmFixture(): ByteArray = SkillRuntimeFixture.archive()
    }
}
