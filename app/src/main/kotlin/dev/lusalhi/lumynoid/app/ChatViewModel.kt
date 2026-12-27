package dev.lusalhi.lumynoid.app

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.lusalhi.lumynoid.app.connector.ConnectState
import dev.lusalhi.lumynoid.app.connector.Connector
import dev.lusalhi.lumynoid.app.connector.ConnectorDraft
import dev.lusalhi.lumynoid.app.skill.withSkillDocument
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalPort
import dev.lusalhi.lumynoid.core.AttachmentException
import dev.lusalhi.lumynoid.core.AttachmentFailure
import dev.lusalhi.lumynoid.core.AttachmentLimits
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.ContinueTask
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.LiveAnswer
import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.MemoryRefusal
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.GoalStart
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectMemory
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectToolRule
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.ProviderSummary
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleRun
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.app.skill.skillRejectionMessage
import dev.lusalhi.lumynoid.core.InstalledSkill
import dev.lusalhi.lumynoid.core.SkillArchiveRejected
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.TaskSchedule
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Screen { LOADING, CHAT, PROVIDER, CONVERSATIONS, PROJECT, SCHEDULES, ACTION_LOG, WEB_SEARCH_SETTINGS, SETTINGS, SKILLS, CONNECTORS }

/** Each notification tap requests a fresh scroll, even when its target has not changed. */
class ApprovalFocus(val eventId: String)

data class ChatState(
    val screen: Screen = Screen.LOADING,
    val providerConfigured: Boolean = false,
    val events: List<TaskEvent> = emptyList(),
    val live: LiveAnswer? = null,
    val conversations: List<Conversation> = emptyList(),
    val projects: List<Project> = emptyList(),
    val schedules: List<ScheduledTask> = emptyList(),
    val canScheduleExactAlarms: Boolean = true,
    val ignoringBatteryOptimizations: Boolean = false,
    val notificationsGranted: Boolean = true,
    val showScheduleOnboarding: Boolean = false,
    val pendingScheduleNotificationRequest: Boolean = false,
    val projectPage: Project? = null,
    /** Projects whose cleanup call is running in this session; their Resume deletion action is disabled. */
    val deletingProjectIds: Set<String> = emptySet(),
    val conversationId: String? = null,
    val composerKey: String? = conversationId,
    val chatProjectName: String? = null,
    /** The project the open chat belongs to, or will belong to when it is a draft; null for a plain chat. */
    val chatProjectId: String? = null,
    /** Title of the open conversation; empty for a new or untitled one. */
    val title: String = "",
    /** Conversations with pending tasks cannot be deleted. Null until the runner is ready. */
    val pendingConversationIds: Set<String>? = null,
    /** The runner's active task when it belongs to the open conversation; the chat shows Stop while set. */
    val runningTaskId: String? = null,
    val approvalDeadlines: Map<String, Long> = emptyMap(),
    val approvalFocus: ApprovalFocus? = null,
    /** Conversations with an approval the user can still decide; they are listed under "Needs you". */
    val waitingConversationIds: Set<String> = emptySet(),
    /** Active installed skills, read when Settings or Skills opens; null until then. */
    val skills: List<InstalledSkill>? = null,
    /** The saved maximum of AI calls per task, read when Settings opens; null until then. */
    val taskLimit: Int? = null,
    /** The open conversation's background processes in start order, running and ended (AD-29). */
    val processes: List<BackgroundProcess> = emptyList(),
    /** The user allowed all shell commands in the open conversation; the chat shows it with Revoke (AD-29). */
    val shellGrant: Boolean = false,
    /** The picked files waiting in the open composer; they go with the next message (AD-33). */
    val attachments: List<StagedAttachment> = emptyList(),
    /** False until the Linux runtime is known to exist: without it the agent has no tool to read a file, so the chat offers none. */
    val canAttach: Boolean = false,
    /** Picked files are still being copied for the open composer; Send waits until they are all in. */
    val addingFiles: Boolean = false,
    /** The model the next message uses: this chat's pick while it is offered, otherwise the app-wide default. */
    val activeModel: ModelRef? = null,
    /** The app-wide default model a chat follows when it has no pick. */
    val defaultModel: ModelRef? = null,
    /** The model the user picked for this chat; null follows the app-wide default. */
    val pickedModel: ModelRef? = null,
    /** Set when this chat's pick is no longer offered and the next message falls back to the default. */
    val withdrawnModel: ModelWithdrawn? = null,
    /** Every saved provider with its saved models, for the chat's model picker. */
    val modelChoices: List<ProviderSummary> = emptyList(),
    /** The full model lists the open picker asked for, by provider ID. */
    val modelLists: Map<String, ModelsState> = emptyMap(),
)

/** A chat's picked model that is gone, and the default model now used in its place. */
data class ModelWithdrawn(val picked: ModelRef, val fallback: ModelRef)

/** What the chat shows and uses for the next message, resolved from the saved providers. */
internal data class ChatModelState(
    val activeModel: ModelRef?,
    val defaultModel: ModelRef?,
    val pickedModel: ModelRef?,
    val withdrawnModel: ModelWithdrawn?,
    val choices: List<ProviderSummary>,
)

/**
 * Resolves the next message's model: the chat's pick while it is still saved, else the app-wide default.
 * A pick that is gone is reported so the composer can say that the chat fell back to the default.
 */
internal fun resolveChatModel(
    choices: List<ProviderSummary>,
    defaultModel: ModelRef?,
    pickedModel: ModelRef?,
): ChatModelState {
    val providers = modelPickerProviders(choices)
    fun offered(model: ModelRef) = providers.any { it.id == model.providerId && model.modelId in it.models }
    val default = defaultModel?.takeIf(::offered)
    if (pickedModel != null) {
        if (offered(pickedModel)) return ChatModelState(pickedModel, default, pickedModel, null, choices)
        val fallback = default ?: return ChatModelState(null, null, pickedModel, null, choices)
        return ChatModelState(fallback, default, pickedModel, ModelWithdrawn(pickedModel, fallback), choices)
    }
    return ChatModelState(default, default, null, null, choices)
}

/** The provider groups the chat model picker lists: only providers with a saved model, in saved order. */
internal fun modelPickerProviders(choices: List<ProviderSummary>): List<ProviderSummary> =
    choices.filter { it.models.isNotEmpty() }

/**
 * Checks fresh provider data that [modelId] of [providerId] is still saved, so a provider or model deleted while the picker was
 * open is never picked for the chat. Returns false when it is gone or the read failed.
 */
internal suspend fun savedModelExists(admin: ProviderAdminPort, providerId: String, modelId: String): Boolean = try {
    val overview = admin.overview()
    overview.providers.any { it.id == providerId && modelId in it.models }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    false
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel internal constructor(
    application: Application,
    private val savedState: SavedStateHandle,
    private val agent: ChatAgentConnection,
) : AndroidViewModel(application) {
    constructor(application: Application, savedState: SavedStateHandle) : this(
        application, savedState, AgentConnection(application),
    )

    private val graph = (application as LumynoidApp).graph

    private val screen = MutableStateFlow(Screen.LOADING)
    private val providerConfigured = MutableStateFlow(false)
    private class ChatSelection(
        val id: String? = null,
        val draftProjectId: String? = null,
        val composerKey: String,
        val pickerScope: Any = Any(),
    ) {
        // Under conversationLock. Actions queued for a draft share its eventual saved ID.
        var savedId: String? = id
    }

    private val conversation = MutableStateFlow(newDraft())
    /** Every composer this run has shown, so a picker result is only given to one that is still alive here. */
    private val openedComposers = mutableSetOf(conversation.value.composerKey)
    /** Chats promoted from a draft in this run, by saved ID: each keeps the composer key of its draft, so its waiting files stay with it. */
    private val promotedComposers = mutableMapOf<String, String>()
    private val projectPageId = MutableStateFlow<String?>(null)
    private val deletingProjects = MutableStateFlow<Set<String>>(emptySet())
    private val approvalFocus = MutableStateFlow<ApprovalFocus?>(null)
    private val skills = MutableStateFlow<List<InstalledSkill>?>(null)
    private val taskLimit = MutableStateFlow<Int?>(null)
    private val activeModel = MutableStateFlow<ActiveModel?>(null)
    private val modelChoices = MutableStateFlow<List<ProviderSummary>>(emptyList())
    /** Kept only while the picker is open, so a list is never older than that. */
    private val modelLists = MutableStateFlow<Map<String, ModelsState>>(emptyMap())
    private val modelListLoads = mutableListOf<Job>()
    /** The model picked in each unsaved draft composer, by composer key; saved chats keep theirs in storage. */
    private val draftPicks = MutableStateFlow<Map<String, ModelRef>>(emptyMap())
    /** Where Back from the provider, Web Search and Connectors screens goes: Settings when it opened them, the chat otherwise. */
    private var settingsReturn = Screen.CHAT

    private data class HeaderSelection(
        val chat: ChatSelection,
        val focus: ApprovalFocus?,
        val projectPageId: String?,
    )

    private val events = conversation.map { it.id }.distinctUntilChanged().flatMapLatest { id ->
        // Tagged with its conversation so a stale list is never shown under another conversation.
        if (id == null) flowOf(null to emptyList()) else graph.data.events.observe(id).map { id to it }
    }
    private val live = agent.runner.flatMapLatest { it?.live ?: flowOf(null) }.keepingEnded()
    private val active = agent.runner.flatMapLatest { it?.active ?: flowOf(null) }
    // A notification can open the live approval before the activity binds to the service.
    private val approvals = agent.runner.flatMapLatest { it?.pendingApprovals ?: graph.runner.pendingApprovals }
    // A chat whose only pending tasks are rounds of its goal can still be deleted: the deletion ends the goal first (AD-35).
    private val pending = agent.runner.flatMapLatest { runner ->
        if (runner == null) flowOf(null) else combine(runner.pendingConversations, runner.goalOnlyConversations) { all, goalOnly -> all?.minus(goalOnly) }
    }
    private val grants = agent.runner.flatMapLatest { it?.conversationGrants ?: graph.runner.conversationGrants }
    private val ruleNotStored = agent.runner.flatMapLatest { it?.ruleNotStored ?: graph.runner.ruleNotStored }

    private val conversations = graph.data.conversations.observeAll()
    private val projects = graph.data.projects.observeAll()
    private val schedules = graph.scheduler.observeAll()
    private val canScheduleExactAlarms = MutableStateFlow(graph.scheduler.canScheduleExactAlarms())
    private val ignoringBatteryOptimizations = MutableStateFlow(isIgnoringBatteryOptimizations(application))
    private val notificationsGranted = MutableStateFlow(areNotificationsGranted(application))
    private val showScheduleOnboarding = MutableStateFlow(false)
    private val pendingScheduleNotificationRequest = MutableStateFlow(false)
    // Serialize conversation changes and durable task handoffs with unbinding from the service.
    private val conversationLock = Mutex()
    private var activityStarted = false

    private data class ScheduleReliabilityState(
        val canScheduleExactAlarms: Boolean,
        val ignoringBatteryOptimizations: Boolean,
        val notificationsGranted: Boolean,
        val showScheduleOnboarding: Boolean,
        val pendingScheduleNotificationRequest: Boolean,
    )

    private data class ListsSnapshot(
        val conversations: List<Conversation>,
        val projects: List<Project>,
        val deletingProjects: Set<String>,
        val schedules: List<ScheduledTask>,
        val reliability: ScheduleReliabilityState,
    )

    private val selection = combine(conversation, approvalFocus, projectPageId, ::HeaderSelection)
    private val reliability = combine(
        canScheduleExactAlarms,
        ignoringBatteryOptimizations,
        notificationsGranted,
        showScheduleOnboarding,
        pendingScheduleNotificationRequest,
        ::ScheduleReliabilityState,
    )
    private val lists = combine(
        conversations, projects, deletingProjects, schedules, reliability, ::ListsSnapshot,
    )
    private val header = combine(
        screen, providerConfigured, selection, lists, approvals,
    ) { screen, configured, (chat, focus, projectPageId), snapshot, approvals ->
        val all = snapshot.conversations
        val projects = snapshot.projects
        val deleting = snapshot.deletingProjects
        val id = chat.id
        val current = all.firstOrNull { it.id == id }
        val chatProjectId = current?.projectId ?: chat.draftProjectId
        ChatState(
            screen = screen,
            providerConfigured = configured,
            conversations = all,
            projects = projects,
            schedules = snapshot.schedules,
            canScheduleExactAlarms = snapshot.reliability.canScheduleExactAlarms,
            ignoringBatteryOptimizations = snapshot.reliability.ignoringBatteryOptimizations,
            notificationsGranted = snapshot.reliability.notificationsGranted,
            showScheduleOnboarding = snapshot.reliability.showScheduleOnboarding,
            pendingScheduleNotificationRequest = snapshot.reliability.pendingScheduleNotificationRequest,
            projectPage = projects.firstOrNull { it.id == projectPageId },
            deletingProjectIds = deleting,
            conversationId = id,
            composerKey = chat.composerKey,
            chatProjectName = projects.firstOrNull { it.id == chatProjectId }?.name,
            chatProjectId = chatProjectId,
            title = current?.title.orEmpty(),
            approvalDeadlines = buildMap {
                for ((eventId, approval) in approvals) {
                    if (approval.conversationId == id) put(eventId, approval.elapsedDeadline)
                }
            },
            approvalFocus = focus,
            waitingConversationIds = waitingConversationIds(approvals.values, SystemClock.elapsedRealtime()),
            pickedModel = current?.pickedModel,
        )
    }

    private val chatState = combine(header, events, live, active, pending) { header, tagged, live, active, pending ->
        val events = if (tagged.first == header.conversationId) tagged.second else emptyList()
        // The live copy and the saved one overlap for a moment; only one of them shows. A live answer of
        // another conversation must never show here either.
        val visibleLive = live?.takeIf { it.answer.conversationId == header.conversationId && !it.isIn(events) }?.answer
        header.copy(
            events = events,
            live = visibleLive,
            pendingConversationIds = pending,
            runningTaskId = active?.takeIf { it.conversationId == header.conversationId }?.taskId,
        )
    }

    /** The registry port, read off the main thread: the first read may build the Linux runtime. Null when that fails. */
    private val processPort: Deferred<BackgroundProcessPort?> = viewModelScope.async(graph.io) {
        try {
            graph.backgroundProcesses
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    private val openChatId = conversation.map { it.id }.distinctUntilChanged()

    // Starts empty, so the chat state never waits for the runtime to be built.
    private val allProcesses = flow { processPort.await()?.let { emitAll(it.processes) } }
        .onStart { emit(emptyList()) }
    private val chatProcesses = combine(openChatId, allProcesses) { id, all -> processesOf(all, id) }.distinctUntilChanged()

    /**
     * The last ended run of each schedule, by schedule ID (AD-34). Each log is read whole, so this reads only while Scheduled tasks is
     * open, and again when a schedule's chat starts or ends work, not at every event. A log that cannot be read gives no entry.
     */
    internal val scheduleRuns: StateFlow<Map<String, ScheduleRun>> = combine(screen, schedules, pending) { screen, schedules, pending ->
        if (screen != Screen.SCHEDULES) return@combine null
        val chats = schedules.map { it.id to it.conversationId }
        ScheduleRunsKey(chats, working = pending.orEmpty().intersect(chats.map { it.second }.toSet()))
    }.distinctUntilChanged().flatMapLatest { key ->
        if (key == null) emptyFlow() else flow { emit(readLastRuns(key.chats, graph.data.events::history)) }
    }.flowOn(graph.io).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private data class ScheduleRunsKey(val chats: List<Pair<String, String>>, val working: Set<String>)

    /** The process whose output is open in the list; null while no row is open. */
    private val watchedProcess = MutableStateFlow<String?>(null)

    /** The latest output of the open row, read about once a second while the row is open and nowhere else. */
    internal val processLog: StateFlow<ProcessLogTail?> = combine(openChatId, watchedProcess, ::Pair).flatMapLatest { (chatId, processId) ->
        if (chatId == null || processId == null) {
            flowOf<ProcessLogTail?>(null)
        } else {
            flow<ProcessLogTail?> {
                val port = processPort.await()
                if (port == null) {
                    emit(ProcessLogTail(processId, ""))
                    return@flow
                }
                while (true) {
                    emit(ProcessLogTail(processId, port.logTail(chatId, processId).orEmpty()))
                    delay(LOG_REFRESH_MILLIS)
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), null)

    /** Whether the Linux runtime exists, read off the main thread because the first read may build it. */
    private val runtimeAvailable: Deferred<Boolean> = viewModelScope.async(graph.io) {
        try {
            graph.userland != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
    private val canAttach = flow { emit(runtimeAvailable.await()) }.onStart { emit(false) }

    /** Picked files per composer, in the order they were picked. Kept only in memory: they are lost with the app (AD-33). */
    private val stagedFiles = MutableStateFlow<ComposerFiles>(emptyMap())
    private val stagingLock = Mutex()
    private val chatAttachments = combine(conversation, stagedFiles) { chat, all -> all[chat.composerKey].orEmpty() }.distinctUntilChanged()
    /** Composer keys with files being copied, with how many picks are copying: Send is refused for them. */
    private val copyingFiles = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val addingFiles = combine(conversation, copyingFiles) { chat, copying -> chat.composerKey in copying }.distinctUntilChanged()

    // Read against the same state's conversationId, so the strip and Revoke always speak about the chat in the header.
    private val chatExtras = combine(chatState, skills, taskLimit, chatProcesses, grants) { chat, skills, taskLimit, processes, grants ->
        chat.copy(
            skills = skills, taskLimit = taskLimit, processes = processes,
            shellGrant = chat.conversationId?.let { it in grants } == true,
        )
    }
    private val modelPicker = combine(activeModel, modelChoices, header, draftPicks) { active, choices, chat, drafts ->
        val picked = if (chat.conversationId != null) chat.pickedModel else drafts[chat.composerKey]
        resolveChatModel(choices, active?.let { ModelRef(it.providerId, it.modelId) }, picked)
    }
    private val composerFiles = combine(chatAttachments, canAttach, addingFiles, ::Triple)
    val state: StateFlow<ChatState> = combine(chatExtras, composerFiles, modelPicker, modelLists) {
            chat, (attachments, canAttach, adding), model, lists ->
        chat.copy(
            attachments = attachments, canAttach = canAttach, addingFiles = adding, modelLists = lists,
            activeModel = model.activeModel, defaultModel = model.defaultModel, pickedModel = model.pickedModel,
            withdrawnModel = model.withdrawnModel, modelChoices = model.choices,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatState())

    private val initialized = viewModelScope.launch {
        launch { graph.connectors.load() }
        graph.data.conversations.latest()?.let { selectChat(savedChat(it.id)) }
        screen.value = if (refreshConfigured()) Screen.CHAT else Screen.PROVIDER
        reloadModelChoices()
    }

    init {
        // A rule chosen on a card decides that card either way; the user hears when it was not kept (AD-32).
        viewModelScope.launch {
            ruleNotStored.collect {
                Toast.makeText(getApplication(), R.string.approval_rule_not_stored, Toast.LENGTH_LONG).show()
            }
        }
        viewModelScope.launch {
            graph.pendingFirstScheduleOnboarding.collect { pending ->
                if (pending && graph.consumeFirstScheduleOnboarding()) {
                    refreshScheduleReliabilityState()
                    if (!notificationsGranted.value) {
                        pendingScheduleNotificationRequest.value = true
                    }
                    showScheduleOnboarding.value = true
                }
            }
        }
    }

    internal fun refreshNotificationPermission() {
        graph.approvalNotifications.refreshPermission()
        notificationsGranted.value = areNotificationsGranted(getApplication())
    }

    internal fun refreshExactAlarmPermission(forceReconcile: Boolean = false) {
        val allowed = graph.scheduler.canScheduleExactAlarms()
        val changed = canScheduleExactAlarms.value != allowed
        canScheduleExactAlarms.value = allowed
        val hasUnarmedEnabled = allowed && state.value.schedules.any { it.enabled && it.nextFireAtMillis == null }
        if (changed || hasUnarmedEnabled || (allowed && forceReconcile)) {
            graph.reconcileSchedulesInBackground()
        }
    }

    internal fun refreshBatteryOptimizationStatus() {
        ignoringBatteryOptimizations.value = isIgnoringBatteryOptimizations(getApplication())
    }

    internal fun refreshScheduleReliabilityState() {
        refreshNotificationPermission()
        refreshExactAlarmPermission()
        refreshBatteryOptimizationStatus()
    }

    /** Re-reads the model the next message uses and the models the chat picker lists. Called on resume. */
    internal fun refreshActiveModel() {
        viewModelScope.launch { reloadModelChoices() }
    }

    private suspend fun reloadModelChoices() {
        try {
            val overview = graph.providerAdmin.overview()
            activeModel.value = overview.active
            modelChoices.value = overview.providers
            providerConfigured.value = overview.active != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the last known list: a failed read must not hide the model in use.
        }
    }

    /** The user searches in the picker: asks every provider for its full list, once per opening of the picker. */
    internal fun loadModelLists() {
        modelPickerProviders(modelChoices.value).filter { it.id !in modelLists.value }.forEach { loadModelList(it.id) }
    }

    /** Asks [providerId] for its full list, also again after it failed. */
    internal fun loadModelList(providerId: String) {
        val loading = ModelsState.Loading()
        modelLists.update { it + (providerId to loading) }
        modelListLoads += viewModelScope.launch {
            val loaded = fullModelList(graph.providerAdmin, providerId)
            modelLists.update { lists -> if (lists[providerId] === loading) lists + (providerId to loaded) else lists }
        }
    }

    /** The picker closed: stops what is still loading and drops the lists. */
    internal fun forgetModelLists() {
        modelListLoads.forEach { it.cancel() }
        modelListLoads.clear()
        modelLists.value = emptyMap()
    }

    /**
     * Picks [modelId] of [providerId] for the open chat from the next message on. A model the user found in the provider's full
     * list is saved first; the app-wide default stays.
     */
    fun selectModel(providerId: String, modelId: String) {
        val chat = conversation.value
        val list = modelLists.value[providerId]
        viewModelScope.launch {
            val available = savedModelExists(graph.providerAdmin, providerId, modelId) ||
                addOfferedModel(graph.providerAdmin, providerId, modelId, list)
            // Before the pick is stored: a pick the picker does not know yet would show as no longer available.
            reloadModelChoices()
            if (!available) {
                Toast.makeText(getApplication(), R.string.chat_model_select_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            applyChatModel(chat, ModelRef(providerId, modelId))
        }
    }

    /** Makes the open chat follow the app-wide default model again. */
    fun useDefaultModel() {
        val chat = conversation.value
        viewModelScope.launch { applyChatModel(chat, null) }
    }

    /** Stores the pick for [chat], the one that was open when the user chose, also when another chat is open by now. */
    private suspend fun applyChatModel(chat: ChatSelection, model: ModelRef?) {
        val stored = conversationLock.withLock {
            // A draft already has a saved chat when its first message was refused after the chat was created; the next send uses it.
            val savedId = chat.savedId
            val saved = try {
                savedId == null || graph.data.conversations.setPickedModel(savedId, model)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (saved && chat.id == null) {
                draftPicks.update { picks -> if (model == null) picks - chat.composerKey else picks + (chat.composerKey to model) }
            }
            saved
        }
        if (!stored) Toast.makeText(getApplication(), R.string.chat_model_select_failed, Toast.LENGTH_SHORT).show()
        reloadModelChoices()
    }

    fun openScheduleOnboarding() {
        refreshScheduleReliabilityState()
        showScheduleOnboarding.value = true
    }

    fun dismissScheduleOnboarding() {
        showScheduleOnboarding.value = false
    }

    internal fun consumeScheduleNotificationRequest() {
        pendingScheduleNotificationRequest.value = false
    }

    internal fun connectAgent() {
        activityStarted = true
        agent.connect()
    }

    internal fun disconnectAgent() {
        activityStarted = false
        viewModelScope.launch {
            conversationLock.withLock {
                if (!activityStarted) agent.disconnect()
            }
        }
    }

    internal fun openApprovalNotification() {
        val notifications = graph.approvalNotifications
        val target = notifications.openedTarget ?: return
        notifications.openedTarget = null
        viewModelScope.launch {
            initialized.join()
            // A notification can be tapped before the runner has rebuilt the cards of the previous run (AD-22).
            val navigation = resolveTappedApproval(graph.runner, target)
            conversationLock.withLock {
                when (navigation) {
                    is ApprovalNavigation.FocusCard -> {
                        openConversation(navigation.conversationId)
                        approvalFocus.value = ApprovalFocus(navigation.eventId)
                    }
                    is ApprovalNavigation.OpenConversation -> {
                        if (graph.data.conversations.workspace(navigation.conversationId) != null) {
                            openConversation(navigation.conversationId)
                        }
                    }
                    null -> Unit
                }
            }
        }
    }

    internal fun openResultNotification() {
        val notifications = graph.taskResultNotifications
        val conversationId = notifications.openedConversationId ?: return
        notifications.openedConversationId = null
        viewModelScope.launch {
            initialized.join()
            conversationLock.withLock {
                if (graph.data.conversations.workspace(conversationId) != null) {
                    openConversation(conversationId)
                }
            }
        }
    }

    internal fun resolveApproval(eventId: String, decision: ApprovalDecision) {
        viewModelScope.launch {
            conversationLock.withLock {
                val runner = agent.runner.filterNotNull().first()
                val approval = runner.pendingApprovals.value[eventId] ?: return@withLock
                if (screen.value != Screen.CHAT || approval.conversationId != conversation.value.id) return@withLock
                val port: ApprovalPort = runner
                try {
                    if (port.resolve(approval.event.approval.id, decision) && approvalFocus.value?.eventId == eventId) {
                        approvalFocus.value = null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(getApplication<Application>(), R.string.approval_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun openProvider() {
        settingsReturn = if (screen.value == Screen.SETTINGS) Screen.SETTINGS else Screen.CHAT
        screen.value = Screen.PROVIDER
    }

    internal fun openWebSearchSettings() {
        settingsReturn = if (screen.value == Screen.SETTINGS) Screen.SETTINGS else Screen.CHAT
        screen.value = Screen.WEB_SEARCH_SETTINGS
    }

    internal fun closeWebSearchSettings() {
        screen.value = settingsReturn
        if (settingsReturn == Screen.SETTINGS) loadSettingsData()
    }

    /** The services the user connected (AD-38); null until they are read. */
    internal val connectors: StateFlow<List<Connector>?> get() = graph.connectors.list
    internal val connectState: StateFlow<ConnectState?> get() = graph.connectors.state

    /** Pages of services to sign in on. The activity opens each one once. */
    private val _signInPages = Channel<String>(Channel.CONFLATED)
    internal val signInPages: Flow<String> = _signInPages.receiveAsFlow()

    internal val connectorActions = ConnectorActions(
        connect = { draft -> connectService { draft } },
        signInAgain = { connector -> connectService { graph.connectors.draftOf(connector) } },
        setEnabled = { id, enabled -> changeConnector { graph.connectors.setEnabled(id, enabled) } },
        setAccess = { id, group, access -> changeConnector { graph.connectors.setAccess(id, group, access) } },
        disconnect = { id -> changeConnector { graph.connectors.disconnect(id) } },
        refresh = { id ->
            viewModelScope.launch {
                try {
                    graph.connectors.refreshed(id)
                } catch (_: IOException) {
                    // The page shows what the service offered last time, or that it needs a sign-in.
                }
            }
        },
        clearState = { graph.connectors.clearState() },
    )

    private fun connectService(draft: suspend () -> ConnectorDraft) {
        viewModelScope.launch { graph.connectors.connect(draft())?.let { _signInPages.send(it) } }
    }

    private fun changeConnector(change: suspend () -> Boolean) {
        viewModelScope.launch {
            if (!change()) Toast.makeText(getApplication<Application>(), R.string.connector_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    internal fun openConnectors() {
        settingsReturn = if (screen.value == Screen.SETTINGS) Screen.SETTINGS else Screen.CHAT
        screen.value = Screen.CONNECTORS
    }

    internal fun closeConnectors() {
        screen.value = settingsReturn
        if (settingsReturn == Screen.SETTINGS) loadSettingsData()
    }

    /** After a sign-in in the browser: Android may have stopped the app meanwhile, so the screen is opened again if need be. */
    internal fun openConnectorReturn() {
        if (!graph.connectorReturned) return
        graph.connectorReturned = false
        viewModelScope.launch {
            initialized.join()
            if (screen.value != Screen.CONNECTORS && screen.value != Screen.PROVIDER) openConnectors()
        }
    }

    /** Leaves the provider screen, once the app has a provider and model to chat with. Back returns to where it was opened. */
    fun closeProvider() {
        viewModelScope.launch {
            if (refreshConfigured()) {
                screen.value = settingsReturn
                if (settingsReturn == Screen.SETTINGS) loadSettingsData()
                reloadModelChoices()
            }
        }
    }

    internal fun openSettings() {
        refreshScheduleReliabilityState()
        loadSettingsData()
        screen.value = Screen.SETTINGS
    }

    internal fun closeSettings() { screen.value = Screen.CONVERSATIONS }

    internal fun openSkills() {
        loadSettingsData()
        screen.value = Screen.SKILLS
    }

    internal fun closeSkills() { screen.value = Screen.SETTINGS }

    private suspend fun reloadSkills() {
        skills.value = try {
            graph.data.skills.active()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Skills screen ⋮ → Remove, after the confirm dialog: deletes the record and the stored folder. Safe to retry. */
    internal fun removeSkill(id: String) {
        viewModelScope.launch {
            val removed = try {
                graph.data.skills.remove(id)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!removed) Toast.makeText(getApplication(), R.string.skills_remove_failed, Toast.LENGTH_SHORT).show()
            reloadSkills()
        }
    }

    /** Reads the values Settings and Skills show. An unreadable catalog shows as empty rather than failing the screen. */
    private fun loadSettingsData() {
        viewModelScope.launch {
            reloadSkills()
            taskLimit.value = try {
                graph.data.taskSettings.maxLlmCalls()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Re-reads whether the app has an active provider and model, and returns it. */
    private suspend fun refreshConfigured(): Boolean {
        val configured = graph.providerAdmin.overview().active != null
        providerConfigured.value = configured
        return configured
    }

    /** The saved providers changed (one was deleted): re-reads whether chat still has a provider to use. */
    fun providersChanged() {
        viewModelScope.launch { reloadModelChoices() }
    }

    /** First run finished: the app has its first provider, so chat starts in an empty new conversation, not the latest old one. */
    fun providerReady() {
        providerConfigured.value = true
        viewModelScope.launch { reloadModelChoices() }
        newConversation()
    }

    fun openConversations() { screen.value = Screen.CONVERSATIONS }

    fun closeConversations() { screen.value = Screen.CHAT }

    fun openSchedules() {
        refreshScheduleReliabilityState()
        screen.value = Screen.SCHEDULES
    }

    fun createSchedule(
        prompt: String,
        schedule: TaskSchedule,
        projectId: String?,
        allowShell: Boolean,
        onResult: (ScheduleCreateResult?) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.create(
                    prompt = prompt,
                    schedule = schedule,
                    projectId = projectId,
                    allowShell = allowShell,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(getApplication(), R.string.schedule_create_failed, Toast.LENGTH_SHORT).show()
                null
            }
            refreshExactAlarmPermission(
                forceReconcile = result is ScheduleCreateResult.Created && result.pausedForPermission,
            )
            onResult(result)
        }
    }

    /** A null [allowShell] keeps the schedule's stored shell permission. */
    fun updateSchedule(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
        allowShell: Boolean?,
        onResult: (ScheduleUpdateResult?) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.update(
                    id = id,
                    prompt = prompt,
                    schedule = schedule,
                    allowShell = allowShell,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(getApplication(), R.string.schedule_update_failed, Toast.LENGTH_SHORT).show()
                null
            }
            refreshExactAlarmPermission(
                forceReconcile = result is ScheduleUpdateResult.Updated && result.pausedForPermission,
            )
            onResult(result)
        }
    }

    fun setScheduleEnabled(
        id: String,
        enabled: Boolean,
        onResult: (ScheduleUpdateResult?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.setEnabled(
                    id = id,
                    enabled = enabled,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(getApplication(), R.string.schedule_toggle_failed, Toast.LENGTH_SHORT).show()
                null
            }
            refreshExactAlarmPermission(
                forceReconcile = result is ScheduleUpdateResult.Updated && result.pausedForPermission,
            )
            onResult(result)
        }
    }

    /** Call it only after the user confirmed the change (AD-34); null in [onResult] means it could not be saved. */
    fun setScheduleAllowShell(
        id: String,
        allowShell: Boolean,
        onResult: (ScheduleUpdateResult?) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.setAllowShell(id, allowShell)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            onResult(result)
        }
    }

    fun deleteSchedule(
        id: String,
        onResult: (Boolean?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val deleted = try {
                graph.scheduler.delete(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            onResult(deleted)
        }
    }

    fun openProject(id: String) {
        if (id in deletingProjects.value) return
        if (state.value.projects.firstOrNull { it.id == id }?.deleting == true) return
        projectPageId.value = id
        screen.value = Screen.PROJECT
    }

    fun createProject(name: String) {
        viewModelScope.launch {
            try {
                val project = graph.data.projects.create(name) ?: return@launch
                if (screen.value == Screen.CONVERSATIONS) openProject(project.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(getApplication(), R.string.project_create_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Saves the open project's instructions verbatim; empty clears them. The editor stays open when saving fails. */
    fun saveProjectInstructions(id: String, instructions: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = try {
                graph.data.projects.saveInstructions(id, instructions)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            onComplete(saved)
        }
    }

    /** The stored rules of one project. */
    internal class ProjectRulesState(val projectId: String, val rules: List<ProjectToolRule>)

    /**
     * The tool rules of the project page that is open (AD-32). Null means not known: no page is open, the first read is not
     * done, or a read failed and is being tried again, so the page must not show Ask for a tool that may be allowed.
     */
    internal val projectRules: StateFlow<ProjectRulesState?> = projectPageId.flatMapLatest { id ->
        if (id == null) {
            flowOf<ProjectRulesState?>(null)
        } else {
            flow<ProjectRulesState?> {
                emit(null)
                while (true) {
                    try {
                        graph.data.projects.observeRules(id).collect { emit(ProjectRulesState(id, it)) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Fall through: not known until the next read works.
                    }
                    emit(null)
                    delay(RULES_RETRY_MILLIS)
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Taken in the order the choices were tapped, so the last tap is the one that stays stored.
    private val ruleWrites = Mutex()

    /** The two notes of one project as last read (AD-35); [files] is null when they could not be read. */
    internal class MemoryView(val projectId: String, val files: ProjectMemory?)

    private val memoryTick = MutableStateFlow(0)

    /**
     * What the open screen watches: the project whose notes it needs (the open chat's or the open project page's) with the screen and
     * the chat, so going from the project page to a chat of the same project reads the notes again.
     */
    private data class Watch(val screen: Screen, val conversationId: String?, val projectId: String?)

    private val watched = combine(screen, conversation, projectPageId, conversations) { screen, chat, page, all ->
        when (screen) {
            Screen.PROJECT -> Watch(screen, null, page)
            Screen.CHAT -> Watch(screen, chat.id, all.firstOrNull { it.id == chat.id }?.projectId ?: chat.draftProjectId)
            else -> Watch(screen, null, null)
        }
    }.distinctUntilChanged()

    /**
     * How many tool results the open chat's log holds: a new one may be a command that changed a note, which the result does not
     * say, so the notes are read again after each.
     */
    private val toolResults = events.map { (_, list) -> list.count { it is TaskEvent.ToolResult } }.distinctUntilChanged()

    /**
     * The notes of the open chat's project or project page, read when the screen opens, when a tool result arrives, after
     * an app write and when the app resumes (AD-35). The file decides: nothing here is remembered.
     */
    internal val projectMemory: StateFlow<MemoryView?> = combine(watched, memoryTick, toolResults) { watch, _, _ -> watch.projectId }
        .mapLatest { id -> id?.let { MemoryView(it, readMemory(it)) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The goal of a chat or a project as last read (AD-35); [goal] is null when it has none or cannot be read. */
    internal class GoalView(val ownerId: String, val goal: ProjectGoal?)

    /** The newest goal of the open chat, kept current by the store (AD-35). */
    internal val chatGoal: StateFlow<GoalView?> = goalFlow({ it.conversationId }, graph.data.projects::observeGoal)

    /** The goal the open project page's or chat's project is busy with, in whichever of its chats (AD-35). */
    internal val projectGoal: StateFlow<GoalView?> = goalFlow({ it.projectId }, graph.data.projects::observeOpenGoal)

    private fun goalFlow(ownerId: (Watch) -> String?, observe: (String) -> Flow<ProjectGoal?>): StateFlow<GoalView?> =
        watched.map(ownerId).distinctUntilChanged().flatMapLatest { id ->
            if (id == null) {
                flowOf<GoalView?>(null)
            } else {
                flow<GoalView?> {
                    emit(GoalView(id, null))
                    try {
                        observe(id).collect { emit(GoalView(id, it)) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emit(GoalView(id, null))
                    }
                }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Runs a change of a goal; [onResult] gets its answer, or null after a failure. */
    private fun changeGoal(change: suspend TaskRunner.() -> Boolean, onResult: (Boolean?) -> Unit) {
        viewModelScope.launch {
            val changed = try {
                (agent.runner.value ?: graph.runner).change()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            onResult(changed)
        }
    }

    private fun goalToast(@StringRes message: Int) = Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()

    /** Resume of a paused or blocked goal: the next round starts at once, or the user is told why it did not (AD-35). */
    internal fun resumeGoal(goalId: String) = changeGoal({ resumeGoal(goalId) }) { resumed ->
        if (resumed != true) {
            val other = projectGoal.value?.goal?.takeIf { it.status == GoalStatus.ACTIVE && it.id != goalId }
            goalToast(if (other == null) R.string.goal_resume_failed else R.string.goal_already_active)
        }
    }

    /** Pause: what Lumy does in the goal's chat stops, and no later round starts until Resume (AD-35). A goal that just ended needs no word. */
    internal fun pauseGoal(goalId: String) = changeGoal({ pauseGoal(goalId) }) { if (it == null) goalToast(R.string.goal_pause_failed) }

    /** End goal: the goal is over and its round is cancelled; no later round runs (AD-35). */
    internal fun endGoal(goalId: String) = changeGoal({ stopGoal(goalId) }) { if (it == null) goalToast(R.string.goal_end_failed) }

    /** Changes the goal's text for the rounds from the next one on (AD-35). */
    internal fun editGoal(goalId: String, text: String, onResult: (Boolean) -> Unit) = changeGoal({ editGoal(goalId, text) }) { changed ->
        if (changed != true) goalToast(R.string.goal_edit_failed)
        onResult(changed == true)
    }

    private suspend fun readMemory(projectId: String): ProjectMemory? = try {
        graph.projectMemory.read(projectId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal fun refreshMemory() {
        memoryTick.update { it + 1 }
    }

    /** Undo of an update the agent made: the file is written back only if it is still what the card wrote. */
    internal fun undoMemory(projectId: String, change: MemoryChange) {
        viewModelScope.launch {
            val outcome = try {
                undoMemoryChange(graph.projectMemory, projectId, change)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MemoryOutcome.Refused(MemoryRefusal.FAILED)
            }
            refreshMemory()
            val message = when (outcome) {
                is MemoryOutcome.Saved -> R.string.memory_undone
                is MemoryOutcome.Changed -> R.string.memory_undo_changed
                is MemoryOutcome.Refused -> outcome.reason.reasonRes() ?: R.string.memory_undo_failed
            }
            Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()
        }
    }

    /** Saves a note the user edited in the Memory tab, against the file as the editor opened it. */
    internal fun saveMemory(
        projectId: String, file: MemoryFile, draft: String, opened: MemoryFileState, onResult: (MemoryOutcome) -> Unit,
    ) {
        viewModelScope.launch {
            val outcome = try {
                saveMemoryNote(graph.projectMemory, projectId, file, draft, opened)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MemoryOutcome.Refused(MemoryRefusal.FAILED)
            }
            refreshMemory()
            onResult(outcome)
        }
    }

    /** Stores the project's rule for [key], or with a null [effect] removes it so the tool asks again. The page shows what is stored. */
    internal fun setProjectRule(projectId: String, key: String, effect: ProjectRuleEffect?) {
        viewModelScope.launch {
            val stored = ruleWrites.withLock { storeProjectRule(graph.data.projects, projectId, key, effect) }
            if (!stored) Toast.makeText(getApplication(), R.string.project_rule_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** The selection a deletion may stale, captured before the mark hides member rows. */
    private class DeletionCapture(val selection: ChatSelection, val projectId: String?)

    /** Deletes the project and its owned data, or resumes an interrupted deletion. The marked row
     * keeps its resume action until cleanup succeeds; busy and failed cleanups are reported separately. */
    fun deleteProject(id: String) {
        if (id in deletingProjects.value) return
        deletingProjects.value = deletingProjects.value + id
        viewModelScope.launch {
            var removed = false
            try {
                val captured = captureDeletion()
                var busy = false
                try {
                    removed = graph.data.projects.delete(id)
                    busy = !removed
                    if (busy) {
                        Toast.makeText(getApplication(), R.string.project_delete_busy, Toast.LENGTH_SHORT).show()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(getApplication(), R.string.project_delete_failed, Toast.LENGTH_SHORT).show()
                }
                if (busy) return@launch
                if (removed) forgetServerPreviewData()
                // Reconcile against persisted state, not list emissions: Room can conflate the mark
                // and removal into one missing-project emission, so fast success never shows deleting=true.
                val intact = !removed &&
                    graph.data.projects.observeAll().first().any { it.id == id && !it.deleting }
                if (intact) return@launch
                conversationLock.withLock {
                    val current = conversation.value
                    val capturedIsOpen = current.id == captured.selection.id &&
                        current.draftProjectId == captured.selection.draftProjectId
                    if ((captured.projectId == id && capturedIsOpen) || current.draftProjectId == id) {
                        selectChat(newDraft())
                    }
                    if (projectPageId.value == id) {
                        projectPageId.value = null
                        if (screen.value == Screen.PROJECT) screen.value = Screen.CONVERSATIONS
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!removed) Toast.makeText(getApplication(), R.string.project_delete_failed, Toast.LENGTH_SHORT).show()
            } finally {
                deletingProjects.value = deletingProjects.value - id
            }
        }
    }

    /** Captures the open selection and its project under the lock, so a concurrent send settles first. */
    private suspend fun captureDeletion(): DeletionCapture = conversationLock.withLock {
        val selection = conversation.value
        val projectId = selection.draftProjectId
            ?: graph.data.conversations.observeAll().first().firstOrNull { it.id == selection.id }?.projectId
        DeletionCapture(selection, projectId)
    }

    /** Opens the read-only action log of the open conversation; a new unsaved conversation has none. */
    fun openActionLog() {
        if (conversation.value.id != null) screen.value = Screen.ACTION_LOG
    }

    fun closeActionLog() { screen.value = Screen.CHAT }

    /** One event with its whole output, for the opened entry of the log (AD-31). */
    internal suspend fun event(conversationId: String, eventId: String): TaskEvent? = graph.data.event(conversationId, eventId)

    fun openConversation(id: String) {
        approvalFocus.value = null
        if (conversation.value.id != id) selectChat(savedChat(id))
        screen.value = Screen.CHAT
    }

    /** The draft is persisted only when its first action is submitted. */
    fun newConversation() = startConversation(null)

    fun newProjectConversation(projectId: String) = startConversation(projectId)

    private fun newDraft(projectId: String? = null) =
        ChatSelection(draftProjectId = projectId, composerKey = "draft:${UUID.randomUUID()}")

    private fun savedChat(id: String): ChatSelection {
        val promotion = savedState.get<Bundle>(PROMOTED_COMPOSER)
        val restored = promotion?.takeIf { it.getString(PROMOTED_CHAT_ID) == id }?.getString(COMPOSER_KEY)
        return ChatSelection(id, composerKey = composerKeyFor(promotedComposers, id, restored))
    }

    private fun startConversation(projectId: String?) {
        approvalFocus.value = null
        selectChat(newDraft(projectId))
        screen.value = Screen.CHAT
    }

    private fun selectChat(selection: ChatSelection) {
        openedComposers += selection.composerKey
        conversation.value = selection
    }

    fun renameConversation(id: String, title: String) {
        viewModelScope.launch { graph.data.conversations.rename(id, title) }
    }

    fun renameProject(id: String, name: String) {
        viewModelScope.launch { graph.data.projects.rename(id, name) }
    }

    /** A deleted chat or project leaves no web data of a local server preview. Off the caller's path; its result is ignored. */
    private fun forgetServerPreviewData() {
        viewModelScope.launch { ServerPreviewData(getApplication(), io = graph.io).afterDelete() }
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch {
            conversationLock.withLock {
                try {
                    if (!graph.data.conversations.delete(id)) {
                        val blockedBySchedule = graph.scheduler.observeAll().first().any { it.conversationId == id }
                        val messageRes = if (blockedBySchedule) {
                            R.string.conversation_delete_scheduled
                        } else {
                            R.string.conversation_delete_busy
                        }
                        Toast.makeText(getApplication(), messageRes, Toast.LENGTH_SHORT).show()
                    } else {
                        forgetServerPreviewData()
                        if (conversation.value.id == id) selectChat(newDraft())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(getApplication(), R.string.conversation_delete_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Stops the answer of the open conversation; does nothing when it already finished. */
    fun stop() {
        val taskId = state.value.runningTaskId ?: return
        agent.runner.value?.cancel(taskId)
    }

    /** The strip's Revoke: the open chat's next shell command shows a card again, at once (AD-29). */
    fun revokeShellGrant() {
        val current = state.value
        val chatId = current.conversationId?.takeIf { current.shellGrant } ?: return
        val port: ApprovalPort = agent.runner.value ?: graph.runner
        port.revokeConversationGrant(chatId)
    }

    /** The list's Stop: ends one of the open chat's processes. It takes up to the grace period, so it holds no lock. */
    fun stopProcess(processId: String) {
        val chatId = conversation.value.id ?: return
        if (state.value.processes.none { it.processId == processId && it.conversationId == chatId }) return
        viewModelScope.launch { processPort.await()?.stop(processId, StopReason.USER) }
    }

    /**
     * Whether the list's Preview may open [processId] now: one of the open chat's processes, RUNNING, with a declared port
     * (AD-29). The activity asks the main process again, so this only decides whether to launch it.
     */
    fun canPreviewProcess(processId: String): Boolean =
        serverPreviewPort(state.value.processes, state.value.conversationId, processId) != null

    /** Names the row of the process list that is open, or null when none is; only then is its output read. */
    fun watchProcessLog(processId: String?) {
        watchedProcess.value = processId
    }

    /**
     * Skills screen: reads and checks the picked zip, `.skill` or npm archive, then opens a new chat titled after the file,
     * stages the folder as that chat's install plan, and queues the `skill_install` card for the user's decision. A rejected
     * archive shows its reason and creates no chat, task, plan or record.
     */
    internal fun installSkillPackage(uri: Uri) {
        if (screen.value != Screen.SKILLS) return
        readSkillSelection(R.string.chat_skill_package_invalid, { screen.value == Screen.SKILLS }, read = {
            getApplication<Application>().contentResolver.withSkillDocument(uri, SkillFolder.MAX_ARCHIVE_BYTES, graph.io) { bytes, name ->
                SkillArtifact.fromArchive(bytes, name)
            }
        }) { artifact ->
            startConversation(null)
            val chat = conversation.value
            submitConversationAction(
                artifact.localDocumentName ?: artifact.id,
                R.string.chat_skill_package_install_failed,
                maySubmit = { isSameChat(chat) },
            ) { runner, id ->
                // The same plan and the same skill_install card as an install the agent plans from chat (AD-21).
                val plan = graph.data.skillPlans.stage(id, artifact, SkillArtifact.LOCAL_SOURCE)
                val taskId = runner.submitSkillInstall(id, plan.digest)
                if (!isSameChat(chat)) runner.cancel(taskId)
            }
        }
    }

    private fun isSameChat(chat: ChatSelection) = conversation.value.pickerScope === chat.pickerScope

    private fun <T> readSkillSelection(
        failure: Int,
        isCurrent: () -> Boolean,
        read: suspend () -> T,
        accept: (T) -> Unit,
    ): Job = viewModelScope.launch {
        try {
            val snapshot = read()
            currentCoroutineContext().ensureActive()
            if (isCurrent()) accept(snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val message = if (e is SkillArchiveRejected) skillRejectionMessage(e.reason) else failure
            if (isCurrent()) Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Sends the text with the files waiting in this composer. A message may be files only. The files are forgotten only when the
     * message is accepted; when it is not, the runner has put them back in the staging folder, so the chips stay valid.
     */
    fun send(text: String, onComplete: (Boolean) -> Unit = {}) = sendComposer(text, R.string.chat_send_failed, onComplete) { id, input, files ->
        submit(TaskRequest(Origin.User, id, input, attachments = files))
    }

    /** Sends the text as the goal of the open chat, or of the new chat it opens; the files go with its first round (AD-35). */
    internal fun startGoal(text: String, onComplete: (Boolean) -> Unit) {
        if (!goalDraftValid(text)) return onComplete(false)
        sendComposer(text, R.string.goal_start_failed, onComplete) { id, input, files ->
            when (startGoal(id, input, files)) {
                is GoalStart.Started -> Unit
                GoalStart.AlreadyActive -> throw GoalRefused(R.string.goal_already_active)
                GoalStart.Unavailable -> throw GoalRefused(R.string.goal_unavailable)
            }
        }
    }

    /** The goal was not stored; [messageRes] tells the user why. */
    private class GoalRefused(@param:StringRes val messageRes: Int) : Exception()

    private fun sendComposer(
        text: String,
        failureMessage: Int,
        onComplete: (Boolean) -> Unit,
        submit: suspend TaskRunner.(conversationId: String, input: String, files: List<StagedAttachment>) -> Unit,
    ) {
        val input = text.trim()
        val key = conversation.value.composerKey
        val files = stagedFiles.value[key].orEmpty()
        // Files still being copied would be left out of the message without a word.
        if ((input.isEmpty() && files.isEmpty()) || !providerConfigured.value || key in copyingFiles.value) {
            onComplete(false)
            return
        }
        val title = input.ifEmpty { files.first().name }
        val done: (Boolean) -> Unit = { accepted ->
            if (accepted) {
                forgetStaged(key, files)
                // The runner stored the copies of pictures that models get; the staged ones are no use any more.
                viewModelScope.launch(graph.io) { runCatching { files.forEach(graph.attachmentStaging::deleteImage) } }
            }
            onComplete(accepted)
        }
        submitConversationAction(title, failureMessage, onComplete = done) { runner, id -> runner.submit(id, input, files) }
    }

    /** Takes [files] out of the composer [key]'s list, without deleting them: the runner moved them into the workspace. */
    private fun forgetStaged(key: String, files: List<StagedAttachment>) {
        stagedFiles.update { it.without(key, files) }
    }

    /**
     * The files the user picked for the open composer. Each is copied into the staging folder with the limits of AD-33 (25 MiB
     * counted while copying, 10 per message with the waiting ones), and one that does not fit is refused with a message.
     * [launchedFor] is the composer that opened the picker: after Android closed the app behind it, that chat may be gone.
     */
    internal fun attachFiles(uris: List<Uri>, launchedFor: String?) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            // After Android closed the app behind the picker, the result arrives before the start has chosen the open chat.
            initialized.join()
            val key = pickerTarget(launchedFor, conversation.value.composerKey, openedComposers)
            if (key == null) {
                Toast.makeText(getApplication(), R.string.chat_attach_chat_closed, Toast.LENGTH_LONG).show()
                return@launch
            }
            copyingFiles.update { it + (key to ((it[key] ?: 0) + 1)) }
            try {
                copyPicked(uris, key)
            } finally {
                copyingFiles.update { copying ->
                    val left = (copying[key] ?: 1) - 1
                    if (left <= 0) copying - key else copying + (key to left)
                }
            }
        }
    }

    private suspend fun copyPicked(uris: List<Uri>, key: String) {
        stagingLock.withLock {
            val resolver = getApplication<Application>().contentResolver
            val room = attachmentRoom(stagedFiles.value[key].orEmpty().size, uris.size)
            if (room < uris.size) {
                Toast.makeText(
                    getApplication(), getApplication<Application>().getString(R.string.chat_attach_too_many, AttachmentLimits.MAX_FILES),
                    Toast.LENGTH_LONG,
                ).show()
            }
            for (uri in uris.take(room)) {
                val name = withContext(graph.io) { pickedName(resolver, uri) }
                try {
                    val staged = withContext(graph.io) {
                        resolver.openInputStream(uri)?.use { graph.attachmentStaging.copy(it, name, resolver.getType(uri)) }
                            ?: throw IOException("The provider gave no stream")
                    }
                    stagedFiles.update { it.with(key, staged) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = if (e is StagingRefused && e.tooBig) {
                        getApplication<Application>().getString(
                            R.string.chat_attach_too_big, name, AttachmentLimits.MAX_FILE_BYTES / (1024 * 1024),
                        )
                    } else {
                        getApplication<Application>().getString(R.string.chat_attach_unreadable, name)
                    }
                    Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** The picked document's own name, or a plain one; it is only ever shown and cleaned later, never used as a path here. */
    private fun pickedName(resolver: ContentResolver, uri: Uri): String {
        val shown = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        return shown?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "attachment"
    }

    /** The chip's remove: drops the file from the open composer and deletes it from the staging folder. */
    internal fun removeAttachment(file: StagedAttachment) {
        val key = conversation.value.composerKey
        forgetStaged(key, listOf(file))
        viewModelScope.launch(graph.io) { runCatching { graph.attachmentStaging.delete(file) } }
    }

    /** Where the send of each form stands, by form ID. A form nobody sent has no entry. */
    private val _formSends = MutableStateFlow<Map<String, FormSendState>>(emptyMap())
    internal val formSends: StateFlow<Map<String, FormSendState>> = _formSends.asStateFlow()

    /** Sends the answer of the form [formId]; [formSends] tells what became of it. The conversation comes from the form's stored event (AD-37). */
    fun sendForm(formId: String, json: String) {
        if (_formSends.value[formId] == FormSendState.SENDING) return
        // Without a provider no turn could run, and the one answer would be used up.
        if (!providerConfigured.value) {
            _formSends.update { it + (formId to FormSendState.NOT_SENT) }
            return
        }
        _formSends.update { it + (formId to FormSendState.SENDING) }
        viewModelScope.launch {
            agent.runner.filterNotNull().first()
            val result = graph.sendForm(formId, json)
            _formSends.update { it + (formId to FormSendState.of(result)) }
        }
    }

    /** The Continue button: a new task that starts from the one that stopped at its limit. A double tap finds the run key taken. */
    fun continueTask(taskId: String) {
        if (!providerConfigured.value) return
        submitConversationAction(ContinueTask.TEXT, R.string.chat_send_failed) { runner, id ->
            runner.submit(TaskRequest(Origin.Continue(taskId), id, ContinueTask.TEXT), ContinueTask.runKey(taskId))
        }
    }

    private fun submitConversationAction(
        title: String,
        failureMessage: Int,
        onComplete: (Boolean) -> Unit = {},
        maySubmit: () -> Boolean = { true },
        submit: suspend (TaskRunner, String) -> Unit,
    ) {
        val selection = conversation.value
        viewModelScope.launch {
            conversationLock.withLock {
                if (!maySubmit()) return@withLock onComplete(false)
                val accepted = try {
                    val runner = agent.runner.filterNotNull().first()
                    if (!maySubmit()) return@withLock onComplete(false)
                    val existingId = selection.savedId
                    val picked = draftPicks.value[selection.composerKey]
                    val id = existingId ?: graph.data.conversations.create(title, selection.draftProjectId, picked).id.also {
                        selection.savedId = it
                    }
                    if (!maySubmit()) {
                        if (existingId == null) discardNewChat(selection, id)
                        return@withLock onComplete(false)
                    }
                    if (conversation.value.id == id) approvalFocus.value = null
                    try {
                        submit(runner, id)
                    } catch (e: GoalRefused) {
                        if (existingId == null) discardNewChat(selection, id)
                        throw e
                    }
                    if (conversation.value === selection && selection.id == null) {
                        // Only the current composer's text is saveable; retain its draft key
                        // in case startup selects this same saved chat after state restoration.
                        promotedComposers[id] = selection.composerKey
                        savedState[PROMOTED_COMPOSER] = Bundle().apply {
                            putString(PROMOTED_CHAT_ID, id)
                            putString(COMPOSER_KEY, selection.composerKey)
                        }
                        selectChat(ChatSelection(id, composerKey = selection.composerKey, pickerScope = selection.pickerScope))
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = when (e) {
                        is AttachmentException -> attachmentFailureMessage(e.failure)
                        is GoalRefused -> e.messageRes
                        else -> failureMessage
                    }
                    Toast.makeText(getApplication(), message, if (message == failureMessage) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                    false
                }
                onComplete(accepted)
            }
        }
    }

    /** Deletes the chat [id] that was just made for [selection] and stayed empty, unless the user is in it by now. */
    private suspend fun discardNewChat(selection: ChatSelection, id: String) {
        if (conversation.value.id != id && graph.data.conversations.delete(id)) selection.savedId = null
    }

    private fun attachmentFailureMessage(failure: AttachmentFailure): Int = when (failure) {
        AttachmentFailure.NOT_A_FOLDER -> R.string.chat_attach_folder
        AttachmentFailure.TOO_BIG, AttachmentFailure.TOO_MANY, AttachmentFailure.UNREADABLE, AttachmentFailure.FAILED ->
            R.string.chat_attach_failed
    }

    override fun onCleared() {
        agent.disconnect()
        super.onCleared()
    }

    private companion object {
        const val PROMOTED_COMPOSER = "promoted_composer"
        const val PROMOTED_CHAT_ID = "chat_id"
        const val COMPOSER_KEY = "composer_key"
        const val LOG_REFRESH_MILLIS = 1_000L
        const val RULES_RETRY_MILLIS = 2_000L
    }
}
