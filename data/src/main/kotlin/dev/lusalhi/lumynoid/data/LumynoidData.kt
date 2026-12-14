package dev.lusalhi.lumynoid.data

import android.content.Context
import android.content.SharedPreferences
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.lusalhi.lumynoid.core.AttachmentBlobPort
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.DEFAULT_MAX_LLM_CALLS
import dev.lusalhi.lumynoid.core.EmptyBackgroundProcessPort
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.ProjectPort
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ScheduledTaskStore
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SkillCatalog
import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.SkillPlanPort
import dev.lusalhi.lumynoid.core.SpillPort
import dev.lusalhi.lumynoid.core.StoredCanvas
import dev.lusalhi.lumynoid.core.StoredForm
import dev.lusalhi.lumynoid.core.SystemClock
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskSettings
import dev.lusalhi.lumynoid.core.UuidV7
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Entry point of `:data`: opens the single database and exposes its ports.
 *
 * Both lifecycle callbacks share the runner's admission gate. Workspace cleanup is supplied by userland.
 */
class LumynoidData(
    context: Context,
    ids: IdGenerator = UuidV7,
    clock: Clock = SystemClock,
    deleteWhenIdle: suspend (String, suspend () -> Unit) -> Boolean,
    withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit,
    deleteWorkspace: suspend (String) -> Unit,
    /** Plain chats' scratch workspaces, deleted with their chat (AD-27). */
    chatWorkspaces: ChatWorkspacePort,
    /** The files of a project chat's large outputs, deleted with the chat (AD-31). Null in fixtures that write none. */
    spills: SpillPort? = null,
    deleteProjectSchedules: (suspend (String) -> Unit)? = null,
    /** Background processes stop with their chat or project (AD-29). Called when needed, so the Linux runtime is not built early. */
    processes: () -> BackgroundProcessPort = { EmptyBackgroundProcessPort },
    /** A deleted chat loses its shell grant (AD-29). Must only reach a runner that already exists. */
    revokeConversationGrant: (String) -> Unit = {},
    /** Where file, secret and preference work runs; the app passes its one value down. */
    io: CoroutineDispatcher = Dispatchers.IO,
    /** Ends the goals of chats about to be deleted and awaits their rounds, outside the admission gate (AD-35). */
    endGoals: suspend (Set<String>) -> Unit = {},
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val database: LumynoidDatabase =
        Room.databaseBuilder(appContext, LumynoidDatabase::class.java, "lumynoid.db")
            .setDriver(AndroidSQLiteDriver())
            .withLumynoidMigrations()
            .withDurableCommits()
            .build()
    private val blobs = EventBlobStore(File(appContext.filesDir, "event-blobs"))

    private val eventRepository = RoomEventRepository(database.dao(), blobs, io)
    val events: EventRepository = eventRepository

    /** The copies of attached pictures that models get, stored with the chat's blobs and deleted with it (AD-19, AD-33). */
    val attachmentBlobs: AttachmentBlobPort = AttachmentBlobStore(blobs, io)
    private val skillStore = InstalledSkillStore(
        File(appContext.filesDir, "installed-skills"), File(appContext.filesDir, "skills"),
        plans = File(appContext.filesDir, "skill-plans"), io = io,
    )
    private val conversationRepository = RoomConversationPort(
        database.dao(), ids, clock, blobs, withLifecycle, deleteWhenIdle, chatWorkspaces, spills, skillStore::deletePlan, processes,
        revokeConversationGrant, io, endGoals,
    )
    val conversations: ConversationPort = conversationRepository
    val projects: ProjectPort = RoomProjectPort(
        database.dao(), ids, conversationRepository, withLifecycle, deleteWorkspace, deleteProjectSchedules, processes, clock, io, endGoals,
    )
    val providerConfigs: ProviderConfigStore = RoomProviderConfigStore(database.dao())
    val scheduledTasks: ScheduledTaskStore = RoomScheduledTaskStore(database.dao())
    val secrets: SecretPort = KeystoreSecretStore(appContext, io)
    val skills: SkillCatalog = skillStore

    /** One pending skill install plan per conversation (AD-21), deleted with its conversation. */
    val skillPlans: SkillPlanPort = skillStore

    /** The installed skills' immutable copies, for `:userland` working copies (AD-21). */
    val skillFolders: SkillFolderPort = skillStore
    val taskSettings: TaskSettings = PreferenceTaskSettings(appContext.getSharedPreferences("task_settings", Context.MODE_PRIVATE), io)

    /** Only the main process supplies the read-only probe. Null leaves that chat pending. */
    suspend fun adoptLegacyWorkspaces(untitledProject: String, hasData: suspend (String) -> Boolean?) =
        conversationRepository.adoptLegacyWorkspaces(untitledProject, hasData)

    /** Every existing conversation ID, for the start sweep of plain chats' scratch workspaces (AD-27). */
    suspend fun liveConversationIds(): Set<String> = conversationRepository.liveConversationIds()

    /**
     * Opens a single persisted event without reading unrelated conversation blobs, with the whole of a large tool output. When that
     * copy is missing the event has the excerpt, as [events] gives it.
     */
    suspend fun event(conversationId: String, eventId: String): TaskEvent? = eventRepository.event(conversationId, eventId)

    /** A shown canvas by its ID alone; its conversation is the one it was stored in (AD-36). Reads only. */
    suspend fun canvas(canvasId: String): StoredCanvas? = eventRepository.canvas(canvasId)

    /** A shown form by its ID alone; its conversation is the one it was stored in (AD-37). Reads only. */
    suspend fun form(formId: String): StoredForm? = eventRepository.form(formId)

    /** Frees the run key of a canvas answer whose message was never stored, so it can be sent again (AD-36, AD-37). Main process only. */
    suspend fun releaseRunKey(runKey: String) = eventRepository.releaseRunKey(runKey)

    /** True while [id] exists and has not been marked deleting (AD-16, AD-27). */
    suspend fun isProjectActive(id: String): Boolean = database.dao().isProjectActive(id)

    /** The workspace ID of project [id] while it exists and is not being deleted; null otherwise (AD-27, AD-35). */
    suspend fun activeWorkspaceId(id: String): String? = database.dao().activeWorkspaceId(id)

    override fun close() = database.close()
}

private class PreferenceTaskSettings(
    private val preferences: SharedPreferences,
    private val io: CoroutineDispatcher,
) : TaskSettings {
    private val lock = Mutex()
    @Volatile
    private var savedLimit: Int? = null

    override suspend fun maxLlmCalls(): Int = savedLimit ?: withContext(io) {
        lock.withLock { savedLimit ?: readLimit().also { savedLimit = it } }
    }

    override suspend fun saveMaxLlmCalls(limit: Int): Boolean {
        require(limit > 0) { "The LLM call limit must be positive" }
        return withContext(io) {
            lock.withLock {
                // SharedPreferences changes its in-memory value even if commit fails to write to disk.
                if (savedLimit == null) savedLimit = readLimit()
                val committed = preferences.edit().putInt(MAX_LLM_CALLS, limit).commit()
                if (committed) savedLimit = limit
                committed
            }
        }
    }

    private fun readLimit(): Int =
        preferences.getInt(MAX_LLM_CALLS, DEFAULT_MAX_LLM_CALLS).takeIf { it > 0 } ?: DEFAULT_MAX_LLM_CALLS

    private companion object {
        const val MAX_LLM_CALLS = "max_llm_calls"
    }
}
