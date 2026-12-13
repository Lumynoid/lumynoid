package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.app.web.BRAVE_SEARCH_ENDPOINT
import dev.lusalhi.lumynoid.app.web.DuckDuckGoSearch
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchChoice
import dev.lusalhi.lumynoid.app.web.WebSearchConfig
import dev.lusalhi.lumynoid.app.web.WebSearchRoute
import dev.lusalhi.lumynoid.app.web.WebSearchSettingsSnapshot
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.WebTransport
import dev.lusalhi.lumynoid.app.web.configuredWebSearchRoutes
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.data.LumynoidData
import dev.lusalhi.lumynoid.userland.UserlandRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WebSourceConfirmationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation

    @Test
    fun automaticKeylessAnswerConfirmsSourceAndRelaunchedLogShowsOmittedText() {
        allowNotifications()
        val graph = app.graph
        val data = graph.data
        val conversation = runBlocking {
            ensureFixtureProvider()
            data.conversations.create("Offline browsing fixture")
        }
        val fixture = WebFixture(longPage = true)
        val exa = WebSearchChoice.EXA
        val endpoint = checkNotNull(exa.endpoint)
        val client = fixtureClient { request ->
            val url = request.url.toString()
            fixture.requests += url
            if (url == endpoint) {
                assertEquals("POST", request.method)
                assertEquals(null, request.header("Authorization"))
                val text = JsonPrimitive("""{"results":[{"url":"${WebFixture.SOURCE}","title":"Atlas"}]}""")
                jsonResponse("""{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":$text}]}}""")
            } else fixture.response(url)
        }
        val transport = PublicWebTransport(client)
        val settings = WebSearchSettingsSnapshot(WebSearchConfig())
        val tools = WebTools(transport, configuredWebSearchRoutes({ settings }, transport) { error("Unexpected key lookup") })
        var activity: MainActivity? = null
        try {
            runBlocking {
                graph.runner.withConversationLifecycle {} // Finish recovery before the fixture creates a task.
                // Only the fixture runner executes. The normal app observes its durable chat events.
                val events = object : EventRepository by data.events {
                    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
                }
                try {
                    withTimeout(30_000) {
                        val runner = TaskRunner(fixture.answerModel(), events, this@runBlocking,
                            tools = ToolRegistry(listOf(tools)), resolveWorkspace = data.conversations::workspace)
                        val id = runner.submit(TaskRequest(Origin.User, conversation.id, "Find the atlas marker."))
                        val card = runner.pendingApprovals.first { it.isNotEmpty() }.values.single().event.approval
                        assertTrue(fixture.requests.isEmpty())
                        activity = launchChat()
                        // The chat card shows each field as a label and a separate value, so check the values.
                        await(app.getString(R.string.tool_field_query))
                        await(WebFixture.QUERY)
                        await(app.getString(R.string.tool_field_search_destination))
                        await("${exa.label} — $endpoint")
                        assertTrue(runner.resolve(card.id, ApprovalDecision.APPROVE))
                        val log = events.observe(conversation.id).first { log ->
                            log.any { it.taskId == id && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
                        }
                        assertTrue(log.any { it is TaskEvent.TaskFinished && it.taskId == id })
                        assertEquals(listOf(endpoint, WebFixture.SOURCE), fixture.requests.toList())
                        val read = log.filterIsInstance<TaskEvent.ToolResult>().single {
                            it.taskId == id && it.outcome.sourceUrls == listOf(WebFixture.SOURCE)
                        }
                        val whole = data.event(conversation.id, read.id) as TaskEvent.ToolResult
                        assertTrue("Stored result lost its middle", WebFixture.LONG_BODY in whole.outcome.output)
                        assertTrue("Stored result lost the tail", WebFixture.PAGE_TAIL in whole.outcome.output)
                    }
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
            await(WebFixture.FACT)
            tap(await("Atlas source"))
            await(app.getString(R.string.link_dialog_title))
            assertEquals(WebFixture.SOURCE, await(WebFixture.SOURCE).text.toString())
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            tap(await(app.getString(R.string.link_cancel)))
            await(WebFixture.FACT)
            assertTrue(find(automation.rootInActiveWindow, app.getString(R.string.link_dialog_title)) == null)
            assertEquals(2, fixture.requests.size)

            instrumentation.runOnMainSync { requireNotNull(activity).finish() }
            instrumentation.waitForIdleSync()
            activity = launchChat()
            tap(await(app.getString(R.string.chat_more)))
            tap(await(app.getString(R.string.action_log_title)))
            tap(await(app.getString(R.string.tool_web_read)))
            await(app.getString(R.string.tool_field_value, app.getString(R.string.tool_field_source), WebFixture.SOURCE))
            tapOnDevice(await(app.getString(R.string.action_jump_end)))
            await(WebFixture.PAGE_TAIL, partialText = true)
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            runBlocking { check(data.conversations.delete(conversation.id)) }
        }
    }

    private fun tapOnDevice(node: AccessibilityNodeInfo) {
        // Some controls acknowledge accessibility clicks without acting on Redroid.
        val bounds = Rect().also(node::getBoundsInScreen)
        val command = "input tap ${bounds.centerX()} ${bounds.centerY()}"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    @Test
    fun reopenedWebSearchSettingsDriveAnApprovedSearxSuccess() = exerciseSavedRoute(searxSucceeds = true)

    @Test
    fun reopenedWebSearchSettingsDriveAnApprovedBraveSuccess() = exerciseSavedRoute(searxSucceeds = false)

    private fun exerciseSavedRoute(searxSucceeds: Boolean) {
        val endpoint = "https://search.fixture.example/search"
        val key = "offline-brave-test-key"
        val storage = Files.createTempDirectory(app.cacheDir.toPath(), "web-search-test").toFile()
        // Keep both credential files and their slot-selection preferences out of the real app's storage.
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = storage
            override fun getDatabasePath(name: String) = File(storage, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("${storage.name}-$name", mode)
        }
        val data = LumynoidData(
            context,
            deleteWhenIdle = { _, delete -> delete(); true },
            withLifecycle = { block -> block(emptySet()) },
            deleteWorkspace = {},
            chatWorkspaces = UserlandRuntime.chatWorkspaces(context),
        )
        val runnerJob = SupervisorJob()
        val scope = CoroutineScope(runnerJob + Dispatchers.Default)
        fun settings() = WebSearchSettings(context.getSharedPreferences("web_search", Context.MODE_PRIVATE), data.secrets)
        val fixture = WebFixture()
        val requests = CopyOnWriteArrayList<String>()
        val keyReads = AtomicInteger()
        val searx = "SearXNG — $endpoint"
        val brave = "Brave Search — $BRAVE_SEARCH_ENDPOINT"
        val result = """[{"url":"${WebFixture.SOURCE}","title":"Atlas"}]"""
        val client = fixtureClient { request ->
            val url = request.url.toString()
            when (url.substringBefore('?')) {
                WebFixture.SEARCH_ENDPOINT.substringBefore('?') -> {
                    assertEquals(WebFixture.QUERY, request.url.queryParameter("q"))
                    requests += fixture.backend.destination
                    WebResponse(503)
                }
                endpoint -> {
                    assertEquals(WebFixture.QUERY, request.url.queryParameter("q"))
                    assertEquals(null, request.header("X-Subscription-Token"))
                    assertEquals("json", request.url.queryParameter("format"))
                    requests += searx
                    if (searxSucceeds) jsonResponse("""{"results":$result}""") else WebResponse(503)
                }
                BRAVE_SEARCH_ENDPOINT -> {
                    assertEquals(WebFixture.QUERY, request.url.queryParameter("q"))
                    assertEquals(key, request.header("X-Subscription-Token"))
                    requests += brave
                    jsonResponse("""{"web":{"results":$result}}""")
                }
                else -> fixture.response(url).also { fixture.requests += url }
            }
        }
        var activity: ComponentActivity? = null
        try {
            val conversation = runBlocking { data.conversations.create("Offline fallback fixture") }
            val firstActivity = mountSearchChat(data.events, conversation.id, settings())
            activity = firstActivity
            openWebSearchSettings()
            tap(await(WebSearchChoice.AUTOMATIC.label))
            tap(await(WebSearchChoice.DUCKDUCKGO.label))
            setSwitch(R.string.web_search_searx_enable, true)
            setText(awaitNode(app.getString(R.string.web_search_searx_endpoint), scroll = true) {
                it.isEditable && !it.isPassword
            }, " https://SEARCH.fixture.example/search ")
            setSwitch(R.string.web_search_brave_enable, true)
            setText(braveKeyField(), key)
            tap(await(app.getString(R.string.web_search_settings_save), scroll = true))
            await(app.getString(R.string.chat_more))

            instrumentation.runOnMainSync { firstActivity.finish() }
            instrumentation.waitForIdleSync()
            activity = null

            val reopened = settings()
            val transport = PublicWebTransport(client)
            val routes = configuredWebSearchRoutes(reopened::snapshot, transport) {
                keyReads.incrementAndGet()
                reopened.braveKey()
            }
            val tools = WebTools(transport, routes)
            val runner = TaskRunner(
                fixture.answerModel { request -> assertTrue(key !in request.toString()) },
                data.events, scope,
                tools = ToolRegistry(listOf(tools)),
                elapsedMillis = SystemClock::elapsedRealtime,
                resolveWorkspace = data.conversations::workspace,
            )
            activity = mountSearchChat(data.events, conversation.id, reopened, runner)
            openWebSearchSettings()
            await(WebSearchChoice.DUCKDUCKGO.label)
            assertTrue(searchSwitch(R.string.web_search_searx_enable).isChecked)
            await(endpoint, scroll = true)
            assertTrue(searchSwitch(R.string.web_search_brave_enable).isChecked)
            assertTrue("Reopened credential field must be blank", braveKeyField().text.isNullOrEmpty())
            tap(await(app.getString(R.string.action_log_back)))
            await(app.getString(R.string.chat_more))

            setText(awaitNode(app.getString(R.string.chat_input_hint)) { it.isEditable }, "Find the atlas marker.")
            tap(await(app.getString(R.string.chat_send)))
            val destinations = listOf(fixture.backend.destination, searx) + if (searxSucceeds) emptyList() else listOf(brave)
            for ((index, destination) in destinations.withIndex()) {
                await(app.getString(R.string.tool_field_search_destination), scroll = true)
                await(destination, scroll = true)
                await(app.getString(R.string.tool_field_query))
                await(WebFixture.QUERY)
                val approve = await(app.getString(R.string.approval_approve), scroll = true)
                assertEquals(destinations.take(index), requests.toList())
                assertEquals(0, keyReads.get())
                tapOnDevice(approve)
            }
            val log = runBlocking {
                withTimeout(12_000) {
                    data.events.observe(conversation.id).first { events ->
                        events.any { it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed }
                    }
                }
            }
            assertTrue("Expected a completed search, got ${log.lastOrNull()}", log.any { it is TaskEvent.TaskFinished })
            await(WebFixture.FACT)
            assertEquals(destinations, requests.toList())
            assertEquals(if (searxSucceeds) 0 else 1, keyReads.get())
            assertEquals(listOf(WebFixture.SOURCE), fixture.requests.toList())
            assertTrue(log.none { key in it.toString() })
            val rows = actionLogRows(log).filterIsInstance<ActionLogRow.Action>().take(destinations.size)
            assertEquals(destinations, rows.map { actionTarget(it.call, it.outcome) })
            val expectedStatuses = List(destinations.size - 1) { ActionStatus.FAILED } + ActionStatus.SUCCEEDED
            assertEquals(expectedStatuses, rows.map { it.status() })
            tap(await(app.getString(R.string.chat_more)))
            tap(await(app.getString(R.string.action_log_title)))
            destinations.forEach { await(it, scroll = true) }
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            instrumentation.waitForIdleSync()
            runBlocking { runnerJob.cancelAndJoin() }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            data.close()
            listOf("web_search", "task_settings").forEach { app.deleteSharedPreferences("${storage.name}-$it") }
            check(storage.deleteRecursively())
        }
    }

    private fun mountSearchChat(
        events: EventRepository,
        conversationId: String,
        settings: WebSearchSettings,
        runner: TaskRunner? = null,
    ): ComponentActivity {
        val activity = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        instrumentation.runOnMainSync {
            activity.setContent {
                val log by remember(events, conversationId) { events.observe(conversationId) }.collectAsState(emptyList())
                val pending = runner?.pendingApprovals?.collectAsState()?.value.orEmpty()
                val active = runner?.active?.collectAsState()?.value
                var screen by remember { mutableStateOf(Screen.CHAT) }
                openSettingsScreen = { screen = Screen.WEB_SEARCH_SETTINGS }
                val focus = remember(pending) { pending.keys.singleOrNull()?.let(::ApprovalFocus) }
                LumynoidTheme {
                    when (screen) {
                        Screen.WEB_SEARCH_SETTINGS -> WebSearchSettingsScreen(settings) { screen = Screen.CHAT }
                        Screen.ACTION_LOG -> ActionLogScreen(
                            conversationId, log, "Offline fallback fixture", onBack = { screen = Screen.CHAT },
                            onOpenArtifact = {},
                        )
                        else -> ChatScreen(
                            ChatState(
                                providerConfigured = runner != null,
                                conversationId = conversationId,
                                events = log,
                                approvalDeadlines = pending.mapValues { it.value.elapsedDeadline },
                                approvalFocus = focus,
                                runningTaskId = active?.taskId,
                            ),
                            onSend = { text, done ->
                                activity.lifecycleScope.launch {
                                    checkNotNull(runner).submit(TaskRequest(Origin.User, conversationId, text))
                                    done(true)
                                }
                            },
                            onStop = { active?.let { runner?.cancel(it.taskId) } },
                            onOpenProvider = {},
                            onOpenWebSearchSettings = { screen = Screen.WEB_SEARCH_SETTINGS },
                            onOpenConversations = {},
                            onNewConversation = {},
                            onApprovalDecision = { eventId, decision ->
                                activity.lifecycleScope.launch {
                                    val current = checkNotNull(runner).pendingApprovals.value.getValue(eventId)
                                    check(runner.resolve(current.event.approval.id, decision))
                                }
                            },
                            onOpenActionLog = { screen = Screen.ACTION_LOG },
                            onOpenArtifact = {},
                        )
                    }
                }
            }
        }
        return activity
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) {
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    private fun braveKeyField() = awaitNode(app.getString(R.string.web_search_brave_key), scroll = true) {
        it.isEditable && it.isPassword
    }

    private fun jsonResponse(body: String) =
        WebResponse(200, contentType = "application/json", body = body.encodeToByteArray())

    private fun fixtureClient(reply: (Request) -> WebResponse): OkHttpClient =
        publicWebClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(response.status)
                .message("Fixture response").body(response.body.toResponseBody()).apply {
                    response.contentType?.let { header("Content-Type", it) }
                }.build()
        }.build()

    @Test
    fun typedSearchExhaustionOpensWebSearchSettingsDirectly() {
        allowNotifications()
        val graph = app.graph
        val data = graph.data
        val conversation = runBlocking {
            ensureFixtureProvider()
            data.conversations.create("Offline search exhaustion")
        }
        var activity: MainActivity? = null
        try {
            runBlocking {
                graph.runner.withConversationLifecycle {}
                val events = object : EventRepository by data.events {
                    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
                }
                val transport = WebTransport { WebResponse(503) }
                val model = LlmPort { request ->
                    check(request.messages.none { it.role == Role.TOOL })
                    flow {
                        emit(webCall("web_search", "query", WebFixture.QUERY))
                        emit(LlmChunk.Done())
                    }
                }
                try {
                    withTimeout(30_000) {
                        val runner = TaskRunner(
                            model, events, this@runBlocking,
                            tools = ToolRegistry(listOf(WebTools(transport) { WebSearchRoute(DuckDuckGoSearch(transport)) })),
                            resolveWorkspace = data.conversations::workspace,
                        )
                        val id = runner.submit(TaskRequest(Origin.User, conversation.id, "Find the atlas marker."))
                        val card = runner.pendingApprovals.first { it.isNotEmpty() }.values.single().event.approval
                        assertTrue(runner.resolve(card.id, ApprovalDecision.APPROVE))
                        val log = events.observe(conversation.id).first { log ->
                            log.any { it.taskId == id && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
                        }
                        assertEquals(FailureReason.WEB_SEARCH_EXHAUSTED,
                            log.filterIsInstance<TaskEvent.TaskFailed>().single { it.taskId == id }.reason)
                    }
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
            activity = launchChat()
            await(app.getString(R.string.web_search_exhausted))
            tap(await(app.getString(R.string.web_search_open_settings)))
            await(app.getString(R.string.web_search_settings_title))
            await(app.getString(R.string.web_search_searx_enable))
            tap(await(app.getString(R.string.action_log_back)))
            await(app.getString(R.string.web_search_open_settings))
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            runBlocking { check(data.conversations.delete(conversation.id)) }
        }
    }

    private fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            automation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private suspend fun ensureFixtureProvider() {
        val admin = app.graph.providerAdmin
        if (admin.overview().active == null) {
            assertEquals(ProviderSaveResult.SAVED, admin.save(ProviderDraft(
                id = null, presetId = null, name = "Web Fixture", baseUrl = "https://fixture.invalid/v1",
                apiKey = "offline-fixture", model = "web-fixture", makeActive = true,
            )))
        }
    }

    /** The fixture host has no Settings screen; the real route is Conversations > Settings > Web search. */
    private var openSettingsScreen: (() -> Unit)? = null

    private fun openWebSearchSettings() {
        instrumentation.runOnMainSync { checkNotNull(openSettingsScreen)() }
        await(app.getString(R.string.web_search_searx_enable))
    }

    private fun setSwitch(label: Int, checked: Boolean) {
        val node = searchSwitch(label)
        if (node.isChecked != checked) tap(node)
    }

    private fun searchSwitch(label: Int): AccessibilityNodeInfo {
        val name = app.getString(label)
        return awaitNode(name, scroll = true) { it.isCheckable && find(it, name) != null }
    }

    private fun launchChat() = instrumentation.startActivitySync(
        Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as MainActivity

    private fun tap(node: AccessibilityNodeInfo) {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        val bounds = Rect().also(node::getBoundsInScreen)
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun await(label: String, partialText: Boolean = false, scroll: Boolean = false) =
        awaitNode(label, scroll) { matches(it, label, partialText) }

    private fun awaitNode(
        label: String,
        scroll: Boolean = false,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            val root = automation.rootInActiveWindow
            findNode(root, predicate)?.let { return it }
            if (scroll) {
                findNode(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            SystemClock.sleep(if (scroll) 350 else 100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Not visible: $label")
    }

    private fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? =
        findNode(node) { matches(it, label, partialText = false) }

    private fun matches(node: AccessibilityNodeInfo, label: String, partialText: Boolean): Boolean =
        (if (partialText) node.text?.contains(label) == true else node.text?.toString() == label) ||
            node.contentDescription?.toString() == label

    private fun findNode(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && predicate(node)) return node
        for (index in 0 until node.childCount) findNode(node.getChild(index), predicate)?.let { return it }
        return null
    }
}
