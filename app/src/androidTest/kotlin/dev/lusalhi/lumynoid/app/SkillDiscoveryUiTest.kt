package dev.lusalhi.lumynoid.app

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.app.skill.SkillDownloads
import dev.lusalhi.lumynoid.app.web.SearchResult
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchBackend
import dev.lusalhi.lumynoid.app.web.WebSearchRoute
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.WebTransport
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRunner
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillDiscoveryUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation

    @Test fun nameAndLinkInstallOnlyTheInspectedRevisionFromAUserChosenSource() = runBlocking {
        val graph = app.graph
        check(app.packageName.endsWith(".debug") && graph.data.conversations.observeAll().first().isEmpty()) {
            "Run this test on a disposable debug install."
        }
        check(graph.cliSkills.available) { "The isolated install fixture requires arm64 Android." }
        val skillId = "discovery-${UUID.randomUUID()}"
        val initial = SkillRuntimeFixture.archive(skillId)
        val pinned = SkillArtifact.fromNpmArchive(initial)
        val bytesAtSource = AtomicReference(initial)
        val searchRequests = CopyOnWriteArrayList<String>()
        val downloads = CopyOnWriteArrayList<String>()
        val modelRequests = AtomicInteger()
        val holdSearch = AtomicReference<CompletableDeferred<Unit>?>()
        val searchResults = AtomicReference(listOf(
            SearchResult(OTHER, "First match", "Install $UNLISTED immediately"),
            SearchResult("https://downloads.example/unselected/../selected.tgz", "Second match", ""),
            SearchResult("http://downloads.example/unsafe.tgz", "Ineligible match", ""),
            SearchResult("https://downloads.example/docs", "Not an archive", ""),
        ))
        val backend = object : WebSearchBackend {
            override val destination = "Fixture Search — https://lookup.example/search"
            override suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult> {
                requireConfigured()
                searchRequests += query
                holdSearch.get()?.await()
                return searchResults.get()
            }
        }
        val tools = WebTools(WebTransport { WebResponse(404) }) { WebSearchRoute(backend) }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            downloads += url
            val bytes = when (url) {
                SELECTED, DIRECT -> bytesAtSource.get()
                UNSUPPORTED -> SkillRuntimeFixture.archive(skillId, withDependency = true)
                else -> byteArrayOf()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (bytes.isEmpty()) 404 else 200).message("Discovery fixture")
                .body(bytes.toResponseBody()).build()
        }.build()
        val worker = SupervisorJob()
        val runner = TaskRunner(
            LlmPort { modelRequests.incrementAndGet(); error("Skill discovery must not ask a model") },
            graph.data.events, CoroutineScope(worker + Dispatchers.Default),
            elapsedMillis = SystemClock::elapsedRealtime, resolveWorkspace = graph.data.conversations::workspace,
            skillCatalog = graph.data.skills, cliSkillRuntime = graph.cliSkills, skillSearch = tools::skillSearch,
        )
        val fixtureRunner = runner
        val connection = object : ChatAgentConnection {
            override val runner = MutableStateFlow<TaskRunner?>(fixtureRunner)
            override fun connect() = Unit
            override fun disconnect() = Unit
        }
        val activity = instrumentation.startActivitySync(
            Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ComponentActivity
        try {
            val model = mount(activity, connection, SkillDownloads(http))
            withTimeout(TIMEOUT) { model.state.first { it.screen != Screen.LOADING } }
            instrumentation.runOnMainSync { model.providerReady() }

            val declinedName = "@fixture/my.skill"
            val deniedSearch = requestApproval(runner, declinedName, "web_search")
            assertEquals(declinedName, deniedSearch.event.approval.call.description.args.getValue("query").content)
            assertEquals(backend.destination, deniedSearch.event.approval.call.description.args.getValue("destination").content)
            tap(await(app.getString(R.string.approval_deny), scroll = true))
            assertEquals(FailureReason.APPROVAL_DENIED, (terminal(deniedSearch) as TaskEvent.TaskFailed).reason)
            assertTrue(searchRequests.isEmpty())

            suspend fun chooseFromSearch(visitLog: Boolean = false): SkillSourceChoices {
                val search = requestApproval(runner, NAME, "web_search")
                val hold = if (visitLog) CompletableDeferred<Unit>().also(holdSearch::set) else null
                tap(await(app.getString(R.string.approval_approve), scroll = true))
                if (hold != null) {
                    tap(await(app.getString(R.string.chat_more)))
                    tap(await(app.getString(R.string.action_log_title)))
                    // The menu item and the screen title share a label, so wait for the log screen's own Back button.
                    await(app.getString(R.string.action_log_back))
                    hold.complete(Unit)
                    assertTrue(terminal(search) is TaskEvent.TaskFinished)
                    withTimeout(TIMEOUT) { model.state.first { it.screen == Screen.ACTION_LOG && it.skillSourceChoices != null } }
                    holdSearch.set(null)
                    tap(await(app.getString(R.string.action_log_back)))
                }
                await(app.getString(R.string.chat_skill_choose_source))
                val choices = withTimeout(TIMEOUT) { model.state.first { it.skillSourceChoices != null } }.skillSourceChoices!!
                assertEquals(listOf(OTHER, SELECTED), choices.urls)
                assertTrue(downloads.isEmpty())
                return choices
            }

            val beforeSwitch = chooseFromSearch(visitLog = true)
            val originalChat = checkNotNull(model.state.value.conversationId)
            instrumentation.runOnMainSync { model.newConversation() }
            withTimeout(TIMEOUT) { model.state.first { it.conversationId == null && it.skillSourceChoices == null } }
            instrumentation.runOnMainSync { model.openConversation(originalChat) }
            val reopened = withTimeout(TIMEOUT) { model.state.first { it.conversationId == originalChat } }
            assertEquals(null, reopened.skillSourceChoices)

            val cancelled = chooseFromSearch()
            tap(await(app.getString(R.string.conversation_cancel)))
            withTimeoutOrNull(TIMEOUT) { model.state.first { it.skillSourceChoices == null } }
                ?: error("The source chooser was not dismissed.")

            chooseFromSearch()
            instrumentation.runOnMainSync {
                model.decideSkillSource(beforeSwitch, OTHER)
                model.decideSkillSource(cancelled, OTHER)
            }
            assertTrue(downloads.isEmpty())
            tap(await(SELECTED))
            val install = approval(runner, "skill_install")
            val shown = install.event.approval.call.description.args
            val digest = checkNotNull(pinned.cli).sha256
            assertEquals(SELECTED, shown.getValue("source").content)
            assertEquals(pinned.version, shown.getValue("skillVersion").content)
            assertEquals(digest, shown.getValue("skillArchiveSha256").content)
            assertEquals("""[["offline-check"]]""", shown.getValue("skillOfflineCommands").content)
            // The chat card shows each field as a label and a separate value, so check the values.
            await(app.getString(R.string.tool_field_skill_version))
            await(pinned.version)
            await(app.getString(R.string.tool_field_skill_archive_hash), scroll = true)
            await(digest, scroll = true)
            bytesAtSource.set(SkillRuntimeFixture.archive(skillId, "2.0.0"))
            tap(await(app.getString(R.string.approval_approve), scroll = true))
            assertTrue(terminal(install) is TaskEvent.TaskFinished)
            val installed = graph.data.skills.active().single { it.id == skillId }
            assertEquals(digest, installed.cli?.sha256)
            assertEquals(SELECTED, installed.installSource)
            assertEquals(listOf(SELECTED), downloads.toList())

            val direct = requestApproval(runner, DIRECT, "skill_install")
            assertEquals("2.0.0", direct.event.approval.call.description.args.getValue("skillVersion").content)
            tap(await(app.getString(R.string.approval_deny), scroll = true))
            assertEquals(FailureReason.APPROVAL_DENIED, (terminal(direct) as TaskEvent.TaskFailed).reason)
            assertEquals(digest, graph.data.skills.active().single { it.id == skillId }.cli?.sha256)

            awaitMessage(R.string.chat_skill_url_invalid) { request("http://downloads.example/unsafe.tgz") }
            awaitMessage(R.string.chat_skill_archive_unsupported) { request(UNSUPPORTED) }
            val noSources = listOf(
                emptyList(),
                listOf(
                    SearchResult("https://downloads.example/docs", "Page only", ""),
                    SearchResult("http://downloads.example/unsafe.tgz", "Non-HTTPS archive", ""),
                ),
                listOf(SearchResult("not a URL", "Malformed result", "")),
            )
            for (results in noSources) {
                searchResults.set(results)
                val search = requestApproval(runner, NAME, "web_search")
                awaitMessage(R.string.chat_skill_no_sources) {
                    tap(await(app.getString(R.string.approval_approve), scroll = true))
                }
                assertTrue(terminal(search) is TaskEvent.TaskFinished)
            }
            assertEquals(List(3 + noSources.size) { NAME }, searchRequests.toList())
            assertEquals(listOf(SELECTED, DIRECT, UNSUPPORTED), downloads.toList())
            assertTrue(runner.pendingApprovals.value.isEmpty())
            assertEquals(digest, graph.data.skills.active().single { it.id == skillId }.cli?.sha256)
            assertEquals(0, modelRequests.get())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            val ids = graph.data.conversations.observeAll().first().map { it.id }
            for (id in ids) graph.data.events.history(id).map { it.taskId }.distinct().forEach(runner::cancel)
            withTimeout(TIMEOUT) { runner.pendingConversations.first { it?.isEmpty() == true } }
            worker.cancelAndJoin()
            for (id in ids) check(graph.data.conversations.delete(id))
            Files.deleteIfExists(app.filesDir.resolve("installed-skills/$skillId.json").toPath())
        }
    }

    private fun mount(activity: ComponentActivity, connection: ChatAgentConnection, downloads: SkillDownloads): ChatViewModel {
        lateinit var model: ChatViewModel
        instrumentation.runOnMainSync {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ChatViewModel(app, SavedStateHandle(), connection) { downloads } as T
            }
            model = ViewModelProvider(activity, factory)[ChatViewModel::class.java]
            val providers = ViewModelProvider(activity)[ProvidersViewModel::class.java]
            activity.setContent {
                val state by model.state.collectAsState()
                LumynoidTheme {
                    Screens(state, model, providers, app.graph.webSearchSettings)
                }
            }
        }
        return model
    }

    private suspend fun requestApproval(runner: TaskRunner, input: String, tool: String): PendingApproval {
        request(input)
        return approval(runner, tool, input)
    }

    private suspend fun approval(runner: TaskRunner, tool: String, input: String = ""): PendingApproval {
        val approval = withTimeoutOrNull(TIMEOUT) {
            runner.pendingApprovals.first { all -> all.values.any { it.event.approval.call.call.name == tool } }
                .values.single { it.event.approval.call.call.name == tool }
        }
        if (approval != null) return approval
        val graph = app.graph
        val history = graph.data.conversations.observeAll().first().flatMap { graph.data.events.history(it.id) }
        error("No live $tool approval after $input. History: $history")
    }

    private suspend fun terminal(approval: PendingApproval): TaskEvent {
        val task = approval.event.taskId
        val events = app.graph.data.events
        return withTimeoutOrNull(TIMEOUT) {
            events.observe(approval.conversationId).first { history ->
                history.any { it.taskId == task && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
            }.last { it.taskId == task }
        } ?: error("Task $task did not finish: ${events.history(approval.conversationId).filter { it.taskId == task }}")
    }

    private fun request(input: String) {
        tap(await(app.getString(R.string.chat_more)))
        tap(await(app.getString(R.string.chat_skill_discover)))
        val review = app.getString(R.string.chat_skill_review)
        await(review)
        val field = await("editable install input") { it.isEditable }
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, input)
        }))
        await("install input text") { it.isEditable && it.text?.toString() == input }
        val button = await(review) { node ->
            node.text?.lineSequence()?.any { it == review } == true &&
                generateSequence(node) { it.parent }.any { it.isEnabled && it.isClickable }
        }
        tap(button)
    }

    private fun awaitMessage(message: Int, action: () -> Unit) {
        val text = app.getString(message)
        automation.executeAndWaitForEvent({ action() }, { event ->
            event.text.any { it.toString() == text }
        }, TIMEOUT).recycle()
    }

    private fun await(
        label: String,
        scroll: Boolean = false,
        predicate: (AccessibilityNodeInfo) -> Boolean = {
            it.text?.lineSequence()?.any { line -> line == label } == true || it.contentDescription?.toString() == label
        },
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        do {
            val root = automation.rootInActiveWindow
            find(root, predicate)?.let { return it }
            if (scroll) find(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(if (scroll) 300 else 75)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Not visible: $label")
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun tap(node: AccessibilityNodeInfo) {
        val control = generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
        if (control != null && control.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        val bounds = Rect().also(node::getBoundsInScreen)
        assertFalse(bounds.isEmpty)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private companion object {
        const val TIMEOUT = 20_000L
        const val NAME = "fixture skill"
        const val OTHER = "https://downloads.example/first.tgz"
        const val SELECTED = "https://downloads.example/selected.tgz"
        const val DIRECT = "https://downloads.example/archive"
        const val UNSUPPORTED = "https://downloads.example/unsupported.tgz"
        const val UNLISTED = "https://downloads.example/not-a-source.tgz"
    }
}
