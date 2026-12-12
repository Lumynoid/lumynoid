package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.CANDIDATE
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.MARKETPLACE_LINK
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.TREE_LINK
import dev.lusalhi.lumynoid.app.skill.SkillSourceTools
import dev.lusalhi.lumynoid.app.skill.SkillSources
import dev.lusalhi.lumynoid.app.web.DuckDuckGoSearch
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.WebSearchRoute
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.data.LumynoidData
import dev.lusalhi.lumynoid.userland.UserlandRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.ArrayDeque

/**
 * Story 6.14 on a device, offline: skills.sh, GitHub's API and raw files are served by [SkillSourceFixture] through an
 * interceptor on the real [PublicWebTransport] client, and the chat shows the real cards.
 */
class SkillSourceConfirmationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation

    @Test
    fun aSearchCardShowsTheQueryAndSkillsShAndDeclineSendsNothing() = withChat { chat ->
        chat.reply(call("skill_search", """{"query":"pdf"}"""), text("Not searched."))
        val declined = chat.submit("pasang skill pdf")
        await(app.getString(R.string.tool_skill_search))
        await(app.getString(R.string.tool_field_query))
        await("pdf")
        await("skills.sh")
        chat.resolve(chat.approval(), ApprovalDecision.DENY)
        chat.finished(declined)
        assertTrue(chat.fixture.requests.isEmpty())

        chat.reply(call("skill_search", """{"query":"pdf"}"""), text("Found $CANDIDATE."))
        val approved = chat.submit("pasang skill pdf")
        chat.resolve(chat.approval(), ApprovalDecision.APPROVE)
        chat.finished(approved)
        assertEquals(listOf("https://skills.sh/api/search?q=pdf"), chat.fixture.requests.toList())
        await("Found $CANDIDATE.")
    }

    @Test
    fun aTypedTreeLinkShowsTheCommitAndAMovedBranchIsNotDownloadedAgain() = withChat { chat ->
        val repo = chat.fixture.repo("acme/skills")
        val sha = repo.commit("main", SkillSourceFixture.skillsRepo())
        chat.reply(
            call("skill_install_plan", """{"locator":"$TREE_LINK"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val id = chat.submit("install $TREE_LINK")
        val card = chat.approval()
        assertEquals("skill_install", card.call.description.key)
        await(app.getString(R.string.tool_field_skill_commit), scroll = true)
        await(sha, scroll = true)
        assertTrue(chat.fixture.requests.none { "skills.sh" in it })

        repo.commit("main", SkillSourceFixture.skillsRepo(body = "Changed upstream.\n"))
        val before = chat.fixture.requests.toList()
        tap(await(app.getString(R.string.approval_approve), scroll = true))
        chat.finished(id)
        assertEquals(before, chat.fixture.requests.toList())
        val installed = runBlocking { chat.data.skills.active() }.single()
        assertEquals(card.call.description.args.getValue("skillRevision").content, installed.digest)
    }

    @Test
    fun aMissingRepositoryShowsItsReasonAndMakesNoPlan() = withChat { chat ->
        chat.fixture.search = { SkillSourceFixture.searchReply("gone/repo/pdf") }
        chat.reply(
            call("skill_search", """{"query":"pdf"}"""),
            call("skill_install_plan", """{"locator":"gone/repo/pdf"}"""),
            { request -> text(request.messages.last { it.role == Role.TOOL }.content)(request) },
        )
        val id = chat.submit("pasang skill pdf")
        chat.resolve(chat.approval(), ApprovalDecision.APPROVE)
        val result = chat.finished(id).filterIsInstance<TaskEvent.ToolResult>().last().outcome
        assertEquals("No plan was made: repository not found.", result.output)
        assertEquals(null, chat.data.skillPlans.plan(chat.conversationId))
        await("No plan was made: repository not found.")
    }

    /**
     * Story 6.15, main path: one message gives a marketplace link and a skill name. The listing and the download run without
     * a card; the `skill_marketplace` row's output lists both plugins' skills, and the only card is the install card, which
     * names the plugin, the marketplace and the plugin parts that are not installed.
     */
    @Test
    fun aMarketplaceLinkAndASkillNameInOneMessageShowOnlyTheInstallCard() = withChat { chat ->
        val market = chat.fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo())
        val beta = chat.fixture.repo("acme/beta-plugin").commit("main", SkillSourceFixture.betaPluginRepo())
        val pick = "marketplace:acme/market@$market/beta/docx"
        chat.reply(
            call("skill_marketplace", """{"locator":"$MARKETPLACE_LINK"}"""),
            call("skill_install_plan", """{"locator":"$pick"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed docx."),
        )
        val id = chat.submit("pasang skill docx dari $MARKETPLACE_LINK")
        val card = chat.approval()
        assertEquals("skill_install", card.call.call.name)
        assertEquals(beta, card.call.description.args.getValue("skillCommit").content)

        // The one card: plugin, marketplace and skipped parts on its face.
        await(app.getString(R.string.tool_field_skill_skipped_parts), scroll = true)
        val skipped = listOf(R.string.tool_skill_part_agents, R.string.tool_skill_part_hooks, R.string.tool_skill_part_mcp_servers)
            .joinToString(", ") { app.getString(it) }
        await(skipped, scroll = true)
        await(app.getString(R.string.tool_field_skill_marketplace), scroll = true)
        await(SkillSourceFixture.MARKETPLACE_NAME, scroll = true)
        tap(await(app.getString(R.string.approval_approve), scroll = true))
        val log = chat.finished(id)
        assertEquals(listOf("skill_install"), log.filterIsInstance<TaskEvent.ApprovalRequested>().map { it.approval.call.call.name })
        val installed = runBlocking { chat.data.skills.active() }.single()
        assertEquals("docx", installed.id)
        assertEquals(card.call.description.args.getValue("skillRevision").content, installed.digest)

        // The approved card is one line now; the listing row above it opens to an output preview of both plugins' skills.
        tap(clickableAncestor(awaitContaining(app.getString(R.string.tool_skill_marketplace), backward = true)))
        for (skill in listOf("alpha/csv", "alpha/pdf", "beta/docx")) {
            awaitContaining("\"id\":\"marketplace:acme/market@$market/$skill\"", backward = true)
        }
        assertEquals(null, chat.data.skillPlans.plan(chat.conversationId))
    }

    private inner class Chat(val data: LumynoidData, val conversationId: String, scope: CoroutineScope) {
        val fixture = SkillSourceFixture()
        private val replies = ArrayDeque<(LlmRequest) -> List<LlmChunk>>()
        val client: OkHttpClient = publicWebClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = fixture.respond(request.url.toString())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(response.status)
                .message("Fixture response").body(response.body.toResponseBody()).apply {
                    response.contentType?.let { header("Content-Type", it) }
                    response.location?.let { header("Location", it) }
                    response.rateLimitRemaining?.let { header("x-ratelimit-remaining", it) }
                }.build()
        }.build()
        private val transport = PublicWebTransport(client)
        val runner = TaskRunner(
            LlmPort { request -> flow { synchronized(replies) { replies.removeFirst() }(request).forEach { emit(it) } } },
            data.events, scope,
            tools = ToolRegistry(listOf(WebTools(
                transport, { WebSearchRoute(DuckDuckGoSearch(transport)) }, SkillSourceTools(SkillSources(transport), data.skillPlans),
            ))),
            elapsedMillis = SystemClock::elapsedRealtime,
            resolveWorkspace = data.conversations::workspace,
            skillCatalog = data.skills,
            skillPlans = data.skillPlans,
        )

        fun reply(vararg steps: (LlmRequest) -> List<LlmChunk>) = synchronized(replies) { steps.forEach { replies.addLast(it) } }

        fun submit(text: String): String = runBlocking { runner.submit(TaskRequest(Origin.User, conversationId, text)) }

        fun approval(): ToolApproval = runBlocking {
            withTimeout(12_000) { runner.pendingApprovals.first { it.isNotEmpty() }.values.single().event.approval }
        }

        fun resolve(approval: ToolApproval, decision: ApprovalDecision) {
            assertTrue(runBlocking { runner.resolve(approval.id, decision) })
        }

        fun finished(id: String): List<TaskEvent> = runBlocking {
            withTimeout(12_000) {
                data.events.observe(conversationId).first { log ->
                    log.any { it.taskId == id && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
                }
            }.filter { it.taskId == id }.also { log -> assertTrue("$log", log.last() is TaskEvent.TaskFinished) }
        }
    }

    /** A fresh data store in its own folder, so nothing touches the app's real chats, plans or skills. */
    private fun withChat(block: (Chat) -> Unit) {
        val storage = Files.createTempDirectory(app.cacheDir.toPath(), "skill-source-test").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = storage
            override fun getDatabasePath(name: String) = storage.resolve(name)
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("${storage.name}-$name", mode)
        }
        val data = LumynoidData(
            context,
            deleteWhenIdle = { _, delete -> delete(); true },
            withLifecycle = { action -> action(emptySet()) },
            deleteWorkspace = {},
            chatWorkspaces = UserlandRuntime.chatWorkspaces(context),
        )
        val runnerJob = SupervisorJob()
        var activity: ComponentActivity? = null
        try {
            val conversation = runBlocking { data.conversations.create("Offline skill source fixture") }
            val chat = Chat(data, conversation.id, CoroutineScope(runnerJob + Dispatchers.Default))
            activity = mount(chat)
            try {
                block(chat)
            } finally {
                chat.client.connectionPool.evictAll()
                chat.client.dispatcher.executorService.shutdown()
            }
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            instrumentation.waitForIdleSync()
            runBlocking { runnerJob.cancelAndJoin() }
            data.close()
            listOf("task_settings").forEach { app.deleteSharedPreferences("${storage.name}-$it") }
            check(storage.deleteRecursively())
        }
    }

    private fun mount(chat: Chat): ComponentActivity {
        val activity = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        instrumentation.runOnMainSync {
            activity.setContent {
                val log by remember { chat.data.events.observe(chat.conversationId) }.collectAsState(emptyList())
                val pending by chat.runner.pendingApprovals.collectAsState()
                val active by chat.runner.active.collectAsState()
                val focus = remember(pending) { pending.keys.singleOrNull()?.let(::ApprovalFocus) }
                LumynoidTheme {
                    ChatScreen(
                        ChatState(
                            providerConfigured = true,
                            conversationId = chat.conversationId,
                            events = log,
                            approvalDeadlines = pending.mapValues { it.value.elapsedDeadline },
                            approvalFocus = focus,
                            runningTaskId = active?.taskId,
                        ),
                        onSend = { _, done -> done(false) },
                        onStop = {},
                        onOpenProvider = {},
                        onOpenWebSearchSettings = {},
                        onOpenConversations = {},
                        onNewConversation = {},
                        onApprovalDecision = { eventId, decision ->
                            val current = chat.runner.pendingApprovals.value.getValue(eventId)
                            chat.resolve(current.event.approval, decision)
                        },
                        onOpenActionLog = {},
                        onOpenArtifact = {},
                    )
                }
            }
        }
        return activity
    }

    private fun call(name: String, json: String): (LlmRequest) -> List<LlmChunk> =
        { listOf(LlmChunk.ToolCallDelta(0, name, json), LlmChunk.Done()) }

    private fun text(text: String): (LlmRequest) -> List<LlmChunk> = { listOf(LlmChunk.TextDelta(text), LlmChunk.Done()) }

    private fun planDigest(request: LlmRequest): String {
        val output = request.messages.last { it.role == Role.TOOL }.content
        return checkNotNull(Regex("\"plan\":\"([0-9a-f]{64})\"").find(output)) { output }.groupValues[1]
    }

    private fun tap(node: AccessibilityNodeInfo) {
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not tap ${node.text}" }
    }

    private fun await(label: String, scroll: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            val root = automation.rootInActiveWindow
            find(root) { it.text?.toString() == label || it.contentDescription?.toString() == label }?.let { return it }
            if (scroll) find(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(if (scroll) 350 else 100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Not visible: $label")
    }

    /** Waits for a node whose text holds [part], such as one line of a tool's output preview. */
    private fun awaitContaining(part: String, backward: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            val root = automation.rootInActiveWindow
            find(root) { it.text?.toString()?.contains(part) == true }?.let { return it }
            if (backward) find(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            SystemClock.sleep(if (backward) 350 else 100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Not visible: $part")
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null && !current.isClickable) current = current.parent
        return checkNotNull(current) { "No clickable row around ${node.text}" }
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }
}
