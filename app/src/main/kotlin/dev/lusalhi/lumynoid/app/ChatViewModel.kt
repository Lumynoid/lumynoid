package dev.lusalhi.lumynoid.app

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.lusalhi.lumynoid.app.skill.SkillDownloads
import dev.lusalhi.lumynoid.app.skill.SkillInstallProposal
import dev.lusalhi.lumynoid.app.skill.UnsupportedSkillArchive
import dev.lusalhi.lumynoid.app.skill.discoveredArchiveUrl
import dev.lusalhi.lumynoid.app.skill.isSkillSearchName
import dev.lusalhi.lumynoid.app.skill.withSkillDocument
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalPort
import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.LiveAnswer
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillInput
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.TaskSchedule
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Screen { LOADING, CHAT, PROVIDER, CONVERSATIONS, PROJECTS, PROJECT, SCHEDULES, ACTION_LOG, WEB_SEARCH_SETTINGS }

/** Each notification tap requests a fresh scroll, even when its target has not changed. */
class ApprovalFocus(val eventId: String)

class SkillSourceChoices(val taskId: String, val urls: List<String>)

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
    /** Title of the open conversation; empty for a new or untitled one. */
    val title: String = "",
    /** Conversations with pending tasks cannot be deleted. Null until the runner is ready. */
    val pendingConversationIds: Set<String>? = null,
    /** The runner's active task when it belongs to the open conversation; the chat shows Stop while set. */
    val runningTaskId: String? = null,
    val approvalDeadlines: Map<String, Long> = emptyMap(),
    val approvalFocus: ApprovalFocus? = null,
    val skillInputName: String? = null,
    val skillSourceChoices: SkillSourceChoices? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel internal constructor(
    application: Application,
    private val savedState: SavedStateHandle,
    private val agent: ChatAgentConnection,
    private val skillDownloads: () -> SkillDownloads,
) : AndroidViewModel(application) {
    constructor(application: Application, savedState: SavedStateHandle) : this(
        application, savedState, AgentConnection(application), { (application as LumynoidApp).graph.skillDownloads },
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
    private val projectPageId = MutableStateFlow<String?>(null)
    private val deletingProjects = MutableStateFlow<Set<String>>(emptySet())
    private val approvalFocus = MutableStateFlow<ApprovalFocus?>(null)
    private val selectedSkillInput = MutableStateFlow<SkillSelection?>(null)
    private var pendingSkillInput: Job? = null
    private var discovery: SkillDiscovery? = null
    private val discoveredSources = MutableStateFlow<DiscoverySources?>(null)
    internal val cliSkillsAvailable: Boolean get() = graph.cliSkills.available
    internal val skillAccountIds: Set<String> get() = graph.skillAccounts.registrations.keys

    private data class SkillSelection(val composerKey: String, val input: SkillInput)
    private class SkillDiscovery(val chat: ChatSelection) {
        var job: Job? = null
    }
    private class DiscoverySources(val request: SkillDiscovery, val choices: SkillSourceChoices)

    private data class HeaderSelection(
        val chat: ChatSelection,
        val focus: ApprovalFocus?,
        val projectPageId: String?,
        val skillInputName: String?,
        val skillSources: SkillSourceChoices?,
    )

    private val events = conversation.map { it.id }.distinctUntilChanged().flatMapLatest { id ->
        // Tagged with its conversation so a stale list is never shown under another conversation.
        if (id == null) flowOf(null to emptyList()) else graph.data.events.observe(id).map { id to it }
    }
    private val live = agent.runner.flatMapLatest { it?.live ?: flowOf(null) }
    private val active = agent.runner.flatMapLatest { it?.active ?: flowOf(null) }
    // A notification can open the live approval before the activity binds to the service.
    private val approvals = agent.runner.flatMapLatest { it?.pendingApprovals ?: graph.runner.pendingApprovals }
    private val pending = agent.runner.flatMapLatest { it?.pendingConversations ?: flowOf(null) }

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

    private val selection = combine(conversation, approvalFocus, projectPageId, selectedSkillInput, discoveredSources) {
        chat, focus, page, input, sources ->
        HeaderSelection(
            chat, focus, page, input?.takeIf { it.composerKey == chat.composerKey }?.input?.name,
            sources?.takeIf { it.request.chat.pickerScope === chat.pickerScope }?.choices,
        )
    }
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
    ) { screen, configured, (chat, focus, projectPageId, skillInputName, skillSources), snapshot, approvals ->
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
            title = current?.title.orEmpty(),
            approvalDeadlines = buildMap {
                for ((eventId, approval) in approvals) {
                    if (approval.conversationId == id) put(eventId, approval.elapsedDeadline)
                }
            },
            approvalFocus = focus,
            skillInputName = skillInputName,
            skillSourceChoices = skillSources,
        )
    }

    val state: StateFlow<ChatState> =
        combine(header, events, live, active, pending) { header, tagged, live, active, pending ->
            val events = if (tagged.first == header.conversationId) tagged.second else emptyList()
            // The saved AssistantMessage can be observed a moment before the runner clears its live
            // copy; hide the live bubble then so the answer never shows twice. A live answer of
            // another conversation must never show here either.
            val visibleLive = live?.takeIf { l ->
                l.conversationId == header.conversationId &&
                    events.none { it is TaskEvent.AssistantMessage && it.taskId == l.taskId }
            }
            header.copy(
                events = events,
                live = visibleLive,
                pendingConversationIds = pending,
                runningTaskId = active?.takeIf { it.conversationId == header.conversationId }?.taskId,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatState())

    private val initialized = viewModelScope.launch {
        graph.data.conversations.latest()?.let { conversation.value = savedChat(it.id) }
        screen.value = if (refreshConfigured()) Screen.CHAT else Screen.PROVIDER
    }

    init {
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
            conversationLock.withLock {
                when (val navigation = resolveApprovalNavigation(target, graph.runner.pendingApprovals.value)) {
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
        val notifications = graph.scheduleResultNotifications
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

    fun openProvider() { screen.value = Screen.PROVIDER }

    internal fun openWebSearchSettings() { screen.value = Screen.WEB_SEARCH_SETTINGS }

    internal fun closeWebSearchSettings() { screen.value = Screen.CHAT }

    /** Leaves the provider screen for the chat, once the app has a provider and model to chat with. */
    fun closeProvider() {
        viewModelScope.launch {
            if (refreshConfigured()) screen.value = Screen.CHAT
        }
    }

    /** Re-reads whether the app has an active provider and model, and returns it. */
    private suspend fun refreshConfigured(): Boolean {
        val configured = graph.providerAdmin.overview().active != null
        providerConfigured.value = configured
        return configured
    }

    /** First run finished: the app has its first provider, so chat starts in an empty new conversation, not the latest old one. */
    fun providerReady() {
        providerConfigured.value = true
        newConversation()
    }

    fun openConversations() { screen.value = Screen.CONVERSATIONS }

    fun closeConversations() { screen.value = Screen.CHAT }

    fun openProjects() { screen.value = Screen.PROJECTS }

    fun openSchedules() {
        refreshScheduleReliabilityState()
        screen.value = Screen.SCHEDULES
    }

    fun createSchedule(
        prompt: String,
        schedule: TaskSchedule,
        projectId: String?,
        onResult: (ScheduleCreateResult?) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.create(
                    prompt = prompt,
                    schedule = schedule,
                    projectId = projectId,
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

    fun updateSchedule(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
        onResult: (ScheduleUpdateResult?) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                graph.scheduler.update(
                    id = id,
                    prompt = prompt,
                    schedule = schedule,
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
                if (screen.value == Screen.PROJECTS) openProject(project.id)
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
                        if (screen.value == Screen.PROJECT) screen.value = Screen.PROJECTS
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
        val composerKey = promotion?.takeIf { it.getString(PROMOTED_CHAT_ID) == id }?.getString(COMPOSER_KEY)
        return ChatSelection(id, composerKey = composerKey ?: id)
    }

    private fun startConversation(projectId: String?) {
        approvalFocus.value = null
        selectChat(newDraft(projectId))
        screen.value = Screen.CHAT
    }

    private fun selectChat(selection: ChatSelection) {
        clearSkillDiscovery()
        conversation.value = selection
    }

    fun renameConversation(id: String, title: String) {
        viewModelScope.launch { graph.data.conversations.rename(id, title) }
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
                    } else if (conversation.value.id == id) {
                        selectChat(newDraft())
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

    internal fun installSampleSkill() {
        if (screen.value != Screen.CHAT) return
        submitConversationAction(
            "",
            R.string.chat_sample_skill_request_failed,
        ) { runner, id ->
            runner.submitSkillInstall(id, graph.sampleSkill)
        }
    }

    internal fun pickSkillPackage(composerKey: String, uri: Uri) {
        val chat = pickerChat(composerKey) ?: return
        proposeSkillInstall(R.string.chat_skill_package_invalid, { isPickerCurrent(chat) }) {
            getApplication<Application>().contentResolver.withSkillDocument(
                uri, CliSkillPackage.MAX_ARCHIVE_BYTES,
            ) { bytes, name ->
                SkillInstallProposal(SkillArtifact.fromNpmArchive(bytes), SkillArtifact.LOCAL_SOURCE, name)
            }
        }
    }

    internal fun requestSkillInstall(composerKey: String, input: String) {
        val chat = pickerChat(composerKey) ?: return
        val value = input.trim()
        if (value.isEmpty()) return
        clearSkillDiscovery()
        val request = SkillDiscovery(chat)
        discovery = request
        if (!isSkillSearchName(value)) {
            downloadSkillSource(request, value)
            return
        }
        submitConversationAction("", R.string.chat_skill_search_failed, maySubmit = { isCurrent(request) }) { runner, id ->
            val taskId = runner.submitSkillSearch(id, value)
            if (isCurrent(request)) {
                request.job = viewModelScope.launch { collectSkillSources(request, runner, id, taskId) }
            } else {
                runner.cancel(taskId)
            }
        }
    }

    private suspend fun collectSkillSources(request: SkillDiscovery, runner: TaskRunner, id: String, taskId: String) {
        val history = try {
            graph.data.events.observe(id).first { events ->
                events.any { it.taskId == taskId &&
                    (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed || it is TaskEvent.TaskCancelled) }
            }
        } catch (e: CancellationException) {
            runner.cancel(taskId)
            throw e
        } catch (_: Exception) {
            if (isCurrent(request)) showSkillMessage(R.string.chat_skill_search_failed)
            return
        }
        if (!isCurrent(request) || history.last { it.taskId == taskId } !is TaskEvent.TaskFinished) return
        val result = history.lastOrNull { it.taskId == taskId && it is TaskEvent.ToolResult } as? TaskEvent.ToolResult
        val urls = buildList {
            for (raw in result?.outcome?.sourceUrls.orEmpty()) {
                val url = discoveredArchiveUrl(raw) ?: continue
                if (url !in this) add(url)
            }
        }
        if (urls.isEmpty()) {
            showSkillMessage(R.string.chat_skill_no_sources)
        } else {
            discoveredSources.value = DiscoverySources(request, SkillSourceChoices(taskId, urls))
        }
    }

    internal fun decideSkillSource(choices: SkillSourceChoices, url: String?) {
        val offered = discoveredSources.value ?: return
        if (screen.value != Screen.CHAT || offered.choices !== choices || !isCurrent(offered.request)) return
        if (url == null) {
            clearSkillDiscovery()
        } else if (url in offered.choices.urls) {
            discoveredSources.value = null
            downloadSkillSource(offered.request, url)
        }
    }

    private fun downloadSkillSource(request: SkillDiscovery, url: String) {
        request.job = proposeSkillInstall(R.string.chat_skill_url_invalid, { isCurrent(request) }) {
            skillDownloads().proposal(url)
        }
    }

    private fun clearSkillDiscovery() {
        val job = discovery?.job
        discovery = null
        discoveredSources.value = null
        job?.cancel()
    }

    private fun isCurrent(request: SkillDiscovery) =
        discovery === request && isSameChat(request.chat)

    private fun showSkillMessage(message: Int) =
        Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()

    private fun proposeSkillInstall(
        failure: Int,
        stillAllowed: () -> Boolean,
        read: suspend () -> SkillInstallProposal,
    ): Job = readSkillSelection(failure, stillAllowed, read) { proposal ->
        submitConversationAction(
            "", R.string.chat_skill_package_install_failed, maySubmit = stillAllowed,
        ) { runner, id ->
            val taskId = runner.submitSkillInstall(id, proposal.artifact, proposal.source, proposal.localDocumentName)
            if (!stillAllowed()) runner.cancel(taskId)
        }
    }

    internal fun connectSkillAccount(skillId: String, credential: String) {
        if (screen.value != Screen.CHAT || skillId !in skillAccountIds) return
        submitConversationAction("", R.string.chat_skill_pair_failed) { runner, id ->
            runner.submitSkillPair(id, graph.skillAccounts.proposal(skillId, credential))
        }
    }

    internal fun revokeSkillAccount(skillId: String) {
        if (skillId !in skillAccountIds) return
        graph.skillAccounts.revoke(skillId)
        Toast.makeText(getApplication(), R.string.chat_skill_account_revoked, Toast.LENGTH_SHORT).show()
    }

    internal fun pickSkillInput(composerKey: String, uri: Uri) {
        val chat = pickerChat(composerKey) ?: return
        cancelSkillInputRead()
        val app = getApplication<Application>()
        pendingSkillInput = readSkillSelection(R.string.chat_skill_input_invalid, { isPickerCurrent(chat) }, read = {
            app.contentResolver.withSkillDocument(uri, SkillInput.MAX_BYTES) { bytes, name ->
                SkillInput.snapshot(name ?: app.getString(R.string.chat_skill_input_default), bytes)
            }
        }) { selectedSkillInput.value = SkillSelection(composerKey, it) }
    }

    internal fun clearSkillInput() {
        cancelSkillInputRead()
        selectedSkillInput.value = null
    }

    private fun cancelSkillInputRead() {
        pendingSkillInput?.cancel()
        pendingSkillInput = null
    }

    private fun pickerChat(composerKey: String): ChatSelection? =
        conversation.value.takeIf { cliSkillsAvailable && screen.value == Screen.CHAT && it.composerKey == composerKey }

    private fun isSameChat(chat: ChatSelection) = conversation.value.pickerScope === chat.pickerScope

    private fun isPickerCurrent(chat: ChatSelection) = screen.value == Screen.CHAT && isSameChat(chat)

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
            val message = if (e is UnsupportedSkillArchive) R.string.chat_skill_archive_unsupported else failure
            if (isCurrent()) showSkillMessage(message)
        }
    }

    fun send(text: String, onComplete: (Boolean) -> Unit = {}) {
        val input = text.trim()
        if (input.isEmpty() || !providerConfigured.value) {
            onComplete(false)
            return
        }
        cancelSkillInputRead()
        val selected = selectedSkillInput.value?.takeIf { it.composerKey == conversation.value.composerKey }
        submitConversationAction(input, R.string.chat_send_failed, onComplete = { accepted ->
            if (accepted && selected != null) selectedSkillInput.compareAndSet(selected, null)
            onComplete(accepted)
        }) { runner, id ->
            runner.submit(TaskRequest(Origin.User, id, input), selected?.input)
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
                    val id = existingId ?: graph.data.conversations.create(title, selection.draftProjectId).id.also {
                        selection.savedId = it
                    }
                    if (!maySubmit()) {
                        if (existingId == null && conversation.value.id != id && graph.data.conversations.delete(id)) {
                            selection.savedId = null
                        }
                        return@withLock onComplete(false)
                    }
                    if (conversation.value.id == id) approvalFocus.value = null
                    submit(runner, id)
                    if (conversation.value === selection && selection.id == null) {
                        // Only the current composer's text is saveable; retain its draft key
                        // in case startup selects this same saved chat after state restoration.
                        savedState[PROMOTED_COMPOSER] = Bundle().apply {
                            putString(PROMOTED_CHAT_ID, id)
                            putString(COMPOSER_KEY, selection.composerKey)
                        }
                        conversation.value = ChatSelection(id, composerKey = selection.composerKey, pickerScope = selection.pickerScope)
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Toast.makeText(getApplication(), failureMessage, Toast.LENGTH_SHORT).show()
                    false
                }
                onComplete(accepted)
            }
        }
    }

    override fun onCleared() {
        agent.disconnect()
        super.onCleared()
    }

    private companion object {
        const val PROMOTED_COMPOSER = "promoted_composer"
        const val PROMOTED_CHAT_ID = "chat_id"
        const val COMPOSER_KEY = "composer_key"
    }
}
