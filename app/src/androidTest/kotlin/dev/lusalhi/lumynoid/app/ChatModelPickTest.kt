package dev.lusalhi.lumynoid.app

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Where a model picked in a chat is stored. Runs on a disposable debug install only, like [ProjectChatSubmissionTest]. */
class ChatModelPickTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as LumynoidApp
    private val graph = app.graph
    private lateinit var activity: MainActivity
    private lateinit var model: ChatViewModel
    private lateinit var picked: ModelRef

    @Before
    fun open() = runBlocking {
        if (graph.providerAdmin.overview().active == null) save("Projects fixture", "project-fixture", makeActive = true)
        val active = checkNotNull(graph.data.providerConfigs.active())
        check(graph.data.providerConfigs.provider(active.providerId)?.baseUrl == FIXTURE_URL) {
            "Run on a disposable debug install, never with a real provider."
        }
        save("Second fixture", "second-model", makeActive = false)
        picked = ModelRef(graph.providerAdmin.overview().providers.single { it.name == "Second fixture" }.id, "second-model")
        activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        instrumentation.runOnMainSync { model = ViewModelProvider(activity)[ChatViewModel::class.java] }
        withTimeout(WAIT) { model.state.first { it.screen == Screen.CHAT && it.providerConfigured && it.modelChoices.size >= 2 } }
        Unit
    }

    /** Also after a failed test, so the next run starts without its chats and second provider. */
    @After
    fun close() = runBlocking {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        val chats = graph.data.conversations.observeAll().first().filter { it.title in TITLES }.map { it.id }
        withTimeoutOrNull(WAIT) { graph.runner.pendingConversations.first { pending -> pending != null && chats.none { it in pending } } }
        val left = chats.filterNot { graph.data.conversations.delete(it) }
        if (::picked.isInitialized) graph.providerAdmin.delete(picked.providerId)
        assertEquals("Could not delete the chat fixtures.", emptyList<String>(), left)
    }

    @Test
    fun aPickStaysWithTheChatItWasMadeInWhenAnotherChatOpensRightAfter() = runBlocking {
        val first = graph.data.conversations.create(FIRST)
        val second = graph.data.conversations.create(SECOND)
        instrumentation.runOnMainSync {
            model.openConversation(first.id)
            // The pick reads the saved providers first, and that read cannot come back on the main thread before the next call.
            model.selectModel(picked.providerId, picked.modelId)
            model.openConversation(second.id)
        }
        withTimeout(WAIT) { graph.data.conversations.observeAll().first { chats -> chats.any { it.pickedModel == picked } } }
        assertEquals(picked, graph.data.conversations.pickedModel(first.id))
        assertNull(graph.data.conversations.pickedModel(second.id))
    }

    @Test
    fun aPickMadeAfterARefusedFirstMessageIsUsedByTheNextOne() = runBlocking {
        val source = File(app.cacheDir, "model-pick.txt").apply { writeText("fixture") }
        val before = model.state.value.composerKey
        instrumentation.runOnMainSync { model.newConversation() }
        val draft = withTimeout(WAIT) { model.state.first { it.composerKey != before && it.conversationId == null } }.composerKey
        instrumentation.runOnMainSync { model.attachFiles(listOf(Uri.fromFile(source)), launchedFor = draft) }
        val attached = withTimeout(WAIT) { model.state.first { it.attachments.isNotEmpty() && !it.addingFiles } }.attachments.single()
        // The staged copy is gone, so the message is refused after its chat was created.
        assertTrue(File(attached.location).delete())
        assertFalse(send(REFUSED))
        assertNull(chat().pickedModel)

        instrumentation.runOnMainSync {
            model.removeAttachment(attached)
            model.selectModel(picked.providerId, picked.modelId)
        }
        withTimeout(WAIT) { model.state.first { it.activeModel == picked && it.attachments.isEmpty() } }
        assertTrue(send("Second try"))
        assertEquals(picked, chat().pickedModel)
        assertEquals(picked, withTimeout(WAIT) { model.state.first { it.conversationId != null } }.activeModel)
    }

    private suspend fun chat() = graph.data.conversations.observeAll().first().single { it.title == REFUSED }

    private suspend fun send(text: String): Boolean {
        val accepted = CompletableDeferred<Boolean>()
        instrumentation.runOnMainSync { model.send(text) { accepted.complete(it) } }
        return withTimeout(WAIT) { accepted.await() }
    }

    private suspend fun save(name: String, modelId: String, makeActive: Boolean) = assertEquals(
        ProviderSaveResult.SAVED,
        graph.providerAdmin.save(
            ProviderDraft(
                id = null, presetId = null, name = name, baseUrl = FIXTURE_URL, apiKey = "local-fixture", model = modelId,
                makeActive = makeActive,
            ),
        ),
    )

    private companion object {
        const val FIXTURE_URL = "https://fixture.invalid/v1"
        const val FIRST = "Model pick: first"
        const val SECOND = "Model pick: second"
        const val REFUSED = "Model pick: refused"
        val TITLES = setOf(FIRST, SECOND, REFUSED)
        const val WAIT = 30_000L
    }
}
