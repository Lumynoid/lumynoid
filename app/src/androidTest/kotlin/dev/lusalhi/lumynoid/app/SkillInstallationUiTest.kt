package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.ContextWrapper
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.data.LumynoidData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillInstallationUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation

    @Test
    fun declineThenApprovePersistsSkillAndOriginalLogAcrossRelaunch() {
        val sample = app.graph.sampleSkill
        assertEquals("lumynoid-sample", sample.id)
        assertEquals("1.0.0", sample.version)
        val storage = Files.createTempDirectory(app.cacheDir.toPath(), "skill-install-test").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = storage
            override fun getDatabasePath(name: String) = File(storage, name)
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("${storage.name}-$name", mode)
        }
        val requests = CopyOnWriteArrayList<LlmRequest>()
        val model = LlmPort { request ->
            flow {
                requests += request
                val pinned = request.messages.filter { it.role == Role.SYSTEM }
                    .firstOrNull { sample.instructions in it.content }
                val marker = pinned?.let { Regex("LUMYNOID_[A-Z_]+_OK").find(it.content)?.value }
                emit(LlmChunk.Routed("local-skill-fixture", "fixture"))
                emit(LlmChunk.TextDelta(marker ?: SKILL_ABSENT))
                emit(LlmChunk.Done)
            }
        }
        try {
            val conversationId = openData(context).use { data ->
                val id = runBlocking { data.conversations.create("Skill installation fixture").id }
                withChat(data, model, sample, id) {
                    requestInstall(sample)
                    tap(await(app.getString(R.string.approval_deny), scroll = true))
                    tap(await(app.getString(R.string.chat_action_log)))
                    await(app.getString(R.string.action_status_approval_denied))
                    assertTrue(runBlocking { data.skills.active().isEmpty() })
                    assertTrue(requests.isEmpty())
                    tap(await(app.getString(R.string.action_log_back)))

                    sendProbe()
                    await(SKILL_ABSENT)
                    assertEquals(1, requests.size)
                    assertTrue(requests.single().messages.none { MARKER in it.content })

                    requestInstall(sample)
                    tap(await(app.getString(R.string.approval_approve), scroll = true))
                    tap(await(app.getString(R.string.chat_action_log)))
                    await(app.getString(R.string.action_status_succeeded), scroll = true)
                    assertEquals(1, requests.size)
                }
                id
            }

            // Reopen both the database and the on-disk catalog with a fresh runner and activity.
            openData(context).use { data ->
                val installed = runBlocking { data.skills.active().single() }
                assertEquals(sample.id, installed.id)
                assertEquals(sample.version, installed.version)
                assertEquals(sample.document, installed.document)
                assertEquals(sample.sha256, installed.sha256)
                withChat(data, model, sample, conversationId) {
                    tap(await(app.getString(R.string.chat_action_log)))
                    await(app.getString(R.string.action_status_approval_denied))
                    tap(await(app.getString(R.string.action_status_succeeded), scroll = true))
                    await(field(R.string.tool_field_skill, sample.id), scroll = true)
                    await(field(R.string.tool_field_skill_version, sample.version), scroll = true)
                    tap(await(app.getString(R.string.action_log_back)))
                    tap(await(app.getString(R.string.action_log_back)))
                    tap(await(app.getString(R.string.chat_new)))
                    await(app.getString(R.string.chat_empty))
                    sendProbe()
                    await(MARKER)
                    assertEquals(2, requests.size)
                    assertTrue(requests.last().messages.any { it.role == Role.SYSTEM && sample.instructions in it.content })
                }
            }
        } finally {
            app.deleteSharedPreferences("${storage.name}-task_settings")
            check(storage.deleteRecursively())
        }
    }

    private fun openData(context: Context) = LumynoidData(
        context,
        deleteWhenIdle = { _, delete -> delete(); true },
        withLifecycle = { block -> block(emptySet()) },
        deleteWorkspace = {},
    )

    private fun withChat(
        data: LumynoidData,
        model: LlmPort,
        sample: SkillArtifact,
        initialId: String,
        exercise: () -> Unit,
    ) {
        val job = SupervisorJob()
        var activity: ComponentActivity? = null
        try {
            val runner = TaskRunner(
                model, data.events, CoroutineScope(job + Dispatchers.Default),
                elapsedMillis = SystemClock::elapsedRealtime,
                resolveWorkspace = data.conversations::workspace,
                skillCatalog = data.skills,
            )
            val opened = instrumentation.startActivitySync(
                Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as ComponentActivity
            activity = opened
            instrumentation.runOnMainSync {
                opened.setContent {
                    var conversationId by remember { mutableStateOf(initialId) }
                    var showLog by remember { mutableStateOf(false) }
                    val log by remember(conversationId) { data.events.observe(conversationId) }.collectAsState(emptyList())
                    val pending by runner.pendingApprovals.collectAsState()
                    val active by runner.active.collectAsState()
                    val focus = remember(pending) { pending.keys.singleOrNull()?.let(::ApprovalFocus) }
                    LumynoidTheme {
                        if (showLog) {
                            ActionLogScreen(conversationId, log, "Skill installation fixture", { showLog = false }, {})
                        } else {
                            ChatScreen(
                                ChatState(
                                    providerConfigured = true,
                                    conversationId = conversationId,
                                    events = log,
                                    approvalDeadlines = pending.mapValues { it.value.elapsedDeadline },
                                    runningTaskId = active?.taskId,
                                    approvalFocus = focus,
                                ),
                                onSend = { text, done ->
                                    opened.lifecycleScope.launch {
                                        runner.submit(TaskRequest(Origin.User, conversationId, text))
                                        done(true)
                                    }
                                },
                                onStop = { active?.let { runner.cancel(it.taskId) } },
                                onOpenProvider = {},
                                onOpenWebSearchSettings = {},
                                onInstallSampleSkill = {
                                    opened.lifecycleScope.launch { runner.submitSkillInstall(conversationId, sample) }
                                },
                                onOpenConversations = {},
                                onNewConversation = {
                                    opened.lifecycleScope.launch {
                                        conversationId = data.conversations.create("Skill use fixture").id
                                    }
                                },
                                onApprovalDecision = { eventId, decision ->
                                    opened.lifecycleScope.launch {
                                        val approval = runner.pendingApprovals.value.getValue(eventId).event.approval
                                        check(runner.resolve(approval.id, decision))
                                    }
                                },
                                onOpenActionLog = { showLog = true },
                                onOpenArtifact = {},
                            )
                        }
                    }
                }
            }
            exercise()
            runBlocking {
                withTimeout(12_000) { runner.pendingConversations.first { it?.isEmpty() == true } }
            }
        } finally {
            activity?.let { instrumentation.runOnMainSync { it.finish() } }
            instrumentation.waitForIdleSync()
            runBlocking { job.cancelAndJoin() }
        }
    }

    private fun requestInstall(sample: SkillArtifact) {
        tap(await(app.getString(R.string.chat_settings_menu)))
        tap(await(app.getString(R.string.chat_sample_skill)))
        await(app.getString(R.string.approval_required))
        await(field(R.string.tool_field_skill, sample.id))
        await(field(R.string.tool_field_skill_version, sample.version))
    }

    private fun sendProbe() {
        val input = await(app.getString(R.string.chat_input_hint)) { it.isEditable }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Return the configured sample marker.")
        }))
        tap(await(app.getString(R.string.chat_send)))
    }

    private fun field(label: Int, value: String) = app.getString(R.string.tool_field_value, app.getString(label), value)

    private fun await(
        label: String,
        scroll: Boolean = false,
        predicate: (AccessibilityNodeInfo) -> Boolean = {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        },
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            val root = automation.rootInActiveWindow
            find(root, predicate)?.let { return it }
            if (scroll) find(root) { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(if (scroll) 350 else 100)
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
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        val bounds = Rect().also(node::getBoundsInScreen)
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private companion object {
        const val MARKER = "LUMYNOID_SAMPLE_SKILL_OK"
        const val SKILL_ABSENT = "Sample skill is not installed."
    }
}
