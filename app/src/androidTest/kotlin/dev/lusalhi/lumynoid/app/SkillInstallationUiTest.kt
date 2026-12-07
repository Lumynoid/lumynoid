package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.SkillArtifact
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillInstallationUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val automation = instrumentation.uiAutomation
    private val graph get() = app.graph

    @Test
    fun declineThenApprovePersistsSkillAndOriginalLogAcrossRelaunch() {
        runBlocking {
            check(app.packageName.endsWith(".debug")) { "Run only against the Debug APK." }
            val sample = graph.sampleSkill
            assertEquals("lumynoid-sample", sample.id)
            assertEquals("1.0.0", sample.version)
            val installDirectory = app.filesDir.resolve("installed-skills").toPath()
            val record = installDirectory.resolve("${sample.id}.json")
            val configs = graph.data.providerConfigs
            val previousModel = configs.active()
            check(configs.providers().all { it.baseUrl == "https://fixture.invalid/v1" } &&
                graph.data.conversations.observeAll().first().isEmpty() &&
                graph.data.projects.observeAll().first().isEmpty() && graph.data.skills.active().isEmpty() &&
                !Files.exists(record, NOFOLLOW_LINKS)
            ) { "Run on a disposable debug install; this test will not replace existing user data." }
            val hadInstallDirectory = Files.exists(installDirectory, NOFOLLOW_LINKS)
            val id = "skill_fixture_${UUID.randomUUID()}"
            val secret = SecretRef(id)
            val permission = app.getSharedPreferences("notification_permission", Context.MODE_PRIVATE)
            val requested = permission.takeIf { it.contains("requested") }?.getBoolean("requested", false)
            LocalProvider(sample.instructions).use { provider ->
                var activity: MainActivity? = null
                var testFailure: Throwable? = null
                try {
                    graph.data.secrets.put(secret, DUMMY_KEY)
                    configs.save(ProviderConfig(id, "Local skill fixture", null, provider.baseUrl, secret))
                    configs.saveModel(ModelProfile(id, FIXTURE_MODEL))
                    configs.setActive(ActiveModel(id, FIXTURE_MODEL))
                    // Suppress the unrelated first-run prompt without changing the actual permission.
                    check(permission.edit().putBoolean("requested", true).commit())

                    val opened = launchChat().also { activity = it }
                    await(app.getString(R.string.chat_empty))
                    val model = modelOf(opened)
                    val draft = withTimeout(TIMEOUT) { model.state.first { it.screen == Screen.CHAT } }
                    assertNull(draft.conversationId)
                    setInput(PROBE)
                    requestInstall(sample)
                    awaitInput(PROBE)
                    val promoted = withTimeout(TIMEOUT) { model.state.first { it.conversationId != null } }
                    assertEquals(draft.composerKey, promoted.composerKey)
                    tap(await(app.getString(R.string.approval_deny), scroll = true))
                    openLog()
                    await(app.getString(R.string.action_status_approval_denied))
                    assertTrue(graph.data.skills.active().isEmpty())
                    assertTrue(provider.requests.isEmpty())
                    backFromLog()
                    awaitInput(PROBE)

                    val recreated = recreateWithFreshViewModel(opened).also { activity = it }
                    val restoredModel = modelOf(recreated)
                    assertNotSame(model, restoredModel)
                    val restored = withTimeout(TIMEOUT) { restoredModel.state.first { it.screen == Screen.CHAT } }
                    assertEquals(promoted.conversationId, restored.conversationId)
                    assertEquals(promoted.composerKey, restored.composerKey)
                    awaitInput(PROBE)
                    tap(await(app.getString(R.string.chat_send)))
                    await(SKILL_ABSENT)
                    assertTrue(MARKER !in provider.requests.single().toString())

                    requestInstall(sample)
                    tap(await(app.getString(R.string.approval_approve), scroll = true))
                    assertApprovedRevision(sample)
                    assertEquals(1, provider.requests.size)
                    closeApprovedRevision()
                    setInput("Unsent text for the restored conversation.")
                    val restoredDraft = startDraft(restoredModel)
                    assertNotEquals(restored.composerKey, restoredDraft.composerKey)

                    finishChat(recreated)
                    val relaunched = launchChat().also { activity = it }
                    assertApprovedRevision(sample)
                    val installed = graph.data.skills.active().single()
                    assertEquals(sample.document, installed.document)
                    assertEquals(sample.sha256, installed.sha256)
                    closeApprovedRevision()
                    val newModel = modelOf(relaunched)
                    val newDraft = startDraft(newModel)
                    setInput(PROBE)
                    tap(await(app.getString(R.string.chat_send)))
                    await(MARKER)
                    awaitInput("")
                    val newSaved = withTimeout(TIMEOUT) { newModel.state.first { it.conversationId != null } }
                    assertNotEquals(restored.conversationId, newSaved.conversationId)
                    assertEquals(newDraft.composerKey, newSaved.composerKey)
                    assertEquals(2, provider.requests.size)
                    assertTrue(provider.requests.last().includesSkill(sample.instructions))
                } catch (failure: Throwable) {
                    testFailure = failure
                    throw failure
                } finally {
                    runCatching {
                        activity?.let(::finishChat)
                        removeFixtureConversations()
                        removeFixtureProvider(id)
                        previousModel?.let { configs.setActive(it) }
                        Files.deleteIfExists(app.filesDir.resolve("secrets/${secret.value}.bin").toPath())
                        Files.deleteIfExists(record)
                        if (!hadInstallDirectory) Files.deleteIfExists(installDirectory)
                        check(permission.edit().apply {
                            if (requested == null) remove("requested") else putBoolean("requested", requested)
                        }.commit())
                    }.onFailure { cleanupFailure ->
                        val original = testFailure ?: throw cleanupFailure
                        original.addSuppressed(cleanupFailure)
                    }
                }
            }
        }
    }

    private fun launchChat(): MainActivity = instrumentation.startActivitySync(
        Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as MainActivity

    private fun finishChat(activity: MainActivity) {
        instrumentation.runOnMainSync { activity.finish() }
        instrumentation.waitForIdleSync()
    }

    private fun modelOf(activity: MainActivity): ChatViewModel {
        lateinit var model: ChatViewModel
        instrumentation.runOnMainSync { model = ViewModelProvider(activity)[ChatViewModel::class.java] }
        return model
    }

    private fun recreateWithFreshViewModel(activity: MainActivity): MainActivity {
        instrumentation.runOnMainSync {
            // Keep the real Activity's saved-state Bundle, but discard retained ViewModels after it is saved.
            activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) activity.viewModelStore.clear()
            })
            activity.recreate()
        }
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        do {
            var replacement: MainActivity? = null
            instrumentation.runOnMainSync {
                replacement = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull { it !== activity }
            }
            replacement?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("MainActivity did not resume after recreation")
    }

    private suspend fun removeFixtureConversations() {
        // The guard required an empty database before exercising the production UI.
        val ids = graph.data.conversations.observeAll().first().map { it.id }
        for (id in ids) {
            graph.data.events.observe(id).first().forEach { graph.runner.cancel(it.taskId) }
        }
        withTimeout(TIMEOUT) { graph.runner.pendingConversations.first { it?.isEmpty() == true } }
        ids.forEach { check(graph.data.conversations.delete(it)) }
    }

    private fun removeFixtureProvider(id: String) {
        // There is no provider removal API. Delete only the rows identified by this run's fixture ID.
        SQLiteDatabase.openDatabase(app.getDatabasePath("lumynoid.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.beginTransaction()
            try {
                db.delete("active_model", "provider_id = ?", arrayOf(id))
                db.delete("model_profile", "provider_id = ?", arrayOf(id))
                db.delete("provider_config", "id = ?", arrayOf(id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun requestInstall(sample: SkillArtifact) {
        tap(await(app.getString(R.string.chat_more)))
        tap(await(app.getString(R.string.chat_sample_skill)))
        await(app.getString(R.string.approval_required).uppercase(Locale.getDefault()), scroll = true)
        // The chat card shows each field as a label and a separate value, so check the values.
        await(app.getString(R.string.tool_field_skill))
        await(sample.id)
        await(app.getString(R.string.tool_field_skill_version))
        await(sample.version)
    }

    private fun assertApprovedRevision(sample: SkillArtifact) {
        openLog()
        await(app.getString(R.string.action_status_approval_denied))
        tap(await(app.getString(R.string.action_status_succeeded), scroll = true))
        await(field(R.string.tool_field_skill, sample.id))
        await(field(R.string.tool_field_skill_version, sample.version))
        await(field(R.string.tool_field_skill_hash, sample.sha256), scroll = true)
        await(field(R.string.action_field_approval, app.getString(R.string.approval_approved)), scroll = true)
    }

    private suspend fun startDraft(model: ChatViewModel): ChatState {
        tap(await(app.getString(R.string.chat_more)))
        tap(await(app.getString(R.string.chat_menu_new)))
        await(app.getString(R.string.chat_empty))
        awaitInput("")
        return withTimeout(TIMEOUT) {
            model.state.first { it.screen == Screen.CHAT && it.conversationId == null }
        }
    }

    private fun openLog() {
        tap(await(app.getString(R.string.chat_more)))
        tap(await(app.getString(R.string.action_log_title)))
        // The menu item and the screen title share a label, so wait for the log screen's own Back button.
        await(app.getString(R.string.action_log_back))
    }

    private fun closeApprovedRevision() {
        backFromLog()
        await(app.getString(R.string.action_log_title))
        backFromLog()
        await(app.getString(R.string.chat_more))
    }

    private fun backFromLog() = tap(await(app.getString(R.string.action_log_back)))

    private fun setInput(text: String) {
        val input = await("editable composer") { it.isEditable }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
        awaitInput(text)
    }

    private fun awaitInput(expected: String) = await("composer text: '$expected'") {
        it.isEditable && (it.text?.toString().orEmpty() == expected ||
            expected.isEmpty() && it.isShowingHintText)
    }

    private fun field(label: Int, value: String) = app.getString(R.string.tool_field_value, app.getString(label), value)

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

    private class LocalProvider(private val instructions: String) : AutoCloseable {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val failure = AtomicReference<Exception>()
        val requests = CopyOnWriteArrayList<JSONObject>()
        val baseUrl = "http://127.0.0.1:${listener.localPort}/v1"
        private val worker = thread(isDaemon = true, name = "local-skill-provider") {
            try {
                while (!listener.isClosed) listener.accept().use(::respond)
            } catch (e: Exception) {
                if (!listener.isClosed) failure.set(e)
            }
        }

        private fun respond(socket: Socket) {
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream().buffered())
            check(input.readAsciiLine() == "POST /v1/chat/completions HTTP/1.1")
            val headers = generateSequence { input.readAsciiLine().takeIf(String::isNotEmpty) }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            check(headers["authorization"] == "Bearer $DUMMY_KEY")
            val body = ByteArray(checkNotNull(headers["content-length"]).toInt())
            input.readFully(body)
            val request = JSONObject(body.decodeToString())
            check(request.getString("model") == FIXTURE_MODEL)
            requests += request
            val reply = if (request.includesSkill(instructions)) MARKER else SKILL_ABSENT
            val response = (
                "data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(reply)}},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n"
            ).encodeToByteArray()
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
            check(!worker.isAlive) { "Loopback server did not stop" }
            failure.get()?.let { throw AssertionError("Loopback provider could not handle the request", it) }
        }
    }

    private companion object {
        const val TIMEOUT = 12_000L
        const val MARKER = "LUMYNOID_SAMPLE_SKILL_OK"
        const val SKILL_ABSENT = "Sample skill is not installed."
        const val PROBE = "Return the configured sample marker."
        const val DUMMY_KEY = "local-skill-fixture"
        const val FIXTURE_MODEL = "skill-fixture"

        fun JSONObject.includesSkill(instructions: String): Boolean {
            val messages = getJSONArray("messages")
            return (0 until messages.length()).any {
                val message = messages.getJSONObject(it)
                message.optString("role") == "system" && instructions in message.optString("content")
            }
        }

        fun InputStream.readAsciiLine(): String = buildString {
            while (true) {
                val byte = read()
                check(byte >= 0) { "Unexpected end of HTTP headers" }
                if (byte == '\n'.code) break
                if (byte != '\r'.code) append(byte.toChar())
            }
        }
    }
}
