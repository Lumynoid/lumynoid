package dev.lusalhi.lumynoid.app

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.UnfinishedTask
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSourceConfirmationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation

    @Test
    fun htmlOnlyAnswerConfirmsSourceAndRelaunchedLogShowsOmittedText() {
        if (Build.VERSION.SDK_INT >= 33) {
            automation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val graph = app.graph
        val data = graph.data
        val conversation = runBlocking {
            if (graph.providerAdmin.overview().active == null) {
                assertEquals(ProviderSaveResult.SAVED, graph.providerAdmin.save(ProviderDraft(
                    id = null, presetId = null, name = "Web Fixture", baseUrl = "https://fixture.invalid/v1",
                    apiKey = "offline-fixture", model = "web-fixture", makeActive = true,
                )))
            }
            data.conversations.create("Offline browsing fixture")
        }
        var activity: MainActivity? = null
        try {
            val fixture = WebFixture(longPage = true)
            runBlocking {
                graph.runner.withConversationLifecycle {} // Finish recovery before the fixture creates a task.
                // Only the fixture runner executes. The normal app observes its durable chat events.
                val events = object : EventRepository by data.events {
                    override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
                }
                try {
                    withTimeout(30_000) {
                        val runner = TaskRunner(fixture.answerModel(), events, this@runBlocking,
                            tools = ToolRegistry(listOf(fixture.tools)), resolveWorkspace = data.conversations::workspace)
                        val id = runner.submit(TaskRequest(Origin.User, conversation.id, "Find the atlas marker."))
                        val card = runner.pendingApprovals.first { it.isNotEmpty() }.values.single().event.approval
                        assertTrue(fixture.requests.isEmpty())
                        activity = launchChat()
                        fun field(label: Int, value: String) =
                            app.getString(R.string.tool_field_value, app.getString(label), value)
                        await(field(R.string.tool_field_query, WebFixture.QUERY))
                        await(field(R.string.tool_field_search_destination, fixture.backend.destination))
                        assertTrue(runner.resolve(card.id, ApprovalDecision.APPROVE))
                        val log = events.observe(conversation.id).first { log ->
                            log.any { it.taskId == id && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) }
                        }
                        assertTrue(log.any { it is TaskEvent.TaskFinished && it.taskId == id })
                        assertEquals(WebFixture.SOURCE, fixture.requests.last())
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
            val cancel = await(app.getString(R.string.link_cancel))
            check(cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await(WebFixture.FACT)
            assertTrue(find(automation.rootInActiveWindow, app.getString(R.string.link_dialog_title)) == null)
            assertEquals(2, fixture.requests.size)

            instrumentation.runOnMainSync { requireNotNull(activity).finish() }
            instrumentation.waitForIdleSync()
            activity = launchChat()
            tap(await(app.getString(R.string.chat_action_log)))
            tap(await(app.getString(R.string.tool_web_read)))
            await(app.getString(R.string.tool_field_value, app.getString(R.string.tool_field_source), WebFixture.SOURCE))
            tap(await(app.getString(R.string.action_jump_end)))
            await(WebFixture.PAGE_TAIL, partialText = true)
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            runBlocking { check(data.conversations.delete(conversation.id)) }
        }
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

    private fun await(label: String, partialText: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            find(automation.rootInActiveWindow, label, partialText)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Not visible: $label")
    }

    private fun find(node: AccessibilityNodeInfo?, label: String, partialText: Boolean = false): AccessibilityNodeInfo? {
        if (node == null) return null
        val textMatches = if (partialText) node.text?.contains(label) == true else node.text?.toString() == label
        if (node.isVisibleToUser && (textMatches || node.contentDescription?.toString() == label)) {
            return node
        }
        for (index in 0 until node.childCount) find(node.getChild(index), label, partialText)?.let { return it }
        return null
    }
}
