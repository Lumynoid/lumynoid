package dev.lusalhi.lumynoid.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.repeatOnLifecycle
import dev.lusalhi.lumynoid.app.connector.openSignInPage
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: ChatViewModel by viewModels()
    private val providers: ProvidersViewModel by viewModels()
    private val webSearchSettings get() = (application as LumynoidApp).graph.webSearchSettings
    private val themeMode get() = (application as LumynoidApp).graph.themeMode

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        themeOverrideFor(newBase)?.let(::applyOverrideConfiguration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Both are one-shot (they clear their target), so a theme recreate does not reopen a card.
        viewModel.openApprovalNotification()
        viewModel.openResultNotification()
        viewModel.openConnectorReturn()
        setContent {
            LumynoidTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val mode by themeMode.mode.collectAsState()
                    Root(viewModel, providers, webSearchSettings, mode, ::chooseThemeMode)
                }
            }
        }
    }

    /** API 31+ the system relaunches the activity when its night mode changes; before that it is recreated here. */
    private fun chooseThemeMode(mode: ThemeMode) {
        if (themeMode.choose(mode)) recreate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.openApprovalNotification()
        viewModel.openResultNotification()
        viewModel.openConnectorReturn()
    }

    override fun onStart() {
        super.onStart()
        val graph = (application as LumynoidApp).graph
        graph.adoptLegacyWorkspaces()
        graph.removeLegacyUserlandData()
        graph.reconcileSchedulesInBackground()
        graph.sweepTransientFiles()
        viewModel.connectAgent()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshScheduleReliabilityState()
        viewModel.refreshActiveModel()
    }

    override fun onStop() {
        viewModel.disconnectAgent()
        super.onStop()
    }
}

@Composable
private fun Root(
    viewModel: ChatViewModel,
    providers: ProvidersViewModel,
    webSearchSettings: WebSearchSettings,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.refreshNotificationPermission()
    }
    // Onboarding offers notifications explicitly. Skipping it must not prompt again on entry to chat.
    LaunchedEffect(state.pendingScheduleNotificationRequest) {
        if (state.pendingScheduleNotificationRequest) {
            viewModel.consumeScheduleNotificationRequest()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                val prefs = context.getSharedPreferences(PREFS_NOTIFICATION_PERMISSION, Context.MODE_PRIVATE)
                prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
                notificationPermission.launch(POST_NOTIFICATIONS)
            }
        }
    }
    val requestOrOpenNotifications: () -> Unit = {
        val activity = context as? ComponentActivity
        val prefs = context.getSharedPreferences(PREFS_NOTIFICATION_PERMISSION, Context.MODE_PRIVATE)
        val askedBefore = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!askedBefore || activity?.shouldShowRequestPermissionRationale(POST_NOTIFICATIONS) == true)
        ) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
            notificationPermission.launch(POST_NOTIFICATIONS)
        } else {
            openNotificationSettings(context)
        }
    }
    val crashStore = remember { CrashHandler.store(context) }
    // One directory listing on first composition; Dismiss and a successful relaunch are the only ways it changes.
    var crashReport by remember { mutableStateOf(crashStore.newest()) }
    val report = crashReport
    val graph = (context.applicationContext as LumynoidApp).graph
    val memoryKill by graph.memoryKillNotice.collectAsState()

    Column(Modifier.fillMaxSize()) {
        if (report != null) {
            // The banner takes the status bar inset; the screen below consumes it so it is neither doubled nor lost.
            CrashBanner(
                onShare = {
                    try {
                        context.startActivity(CrashHandler.shareIntent(context, report))
                    } catch (_: Exception) {
                        Toast.makeText(context, R.string.crash_share_failed, Toast.LENGTH_SHORT).show()
                    }
                },
                onDismiss = {
                    crashStore.clear()
                    crashReport = null
                },
                modifier = Modifier.statusBarsPadding(),
            )
        }
        memoryKill?.let { count ->
            MemoryKillBanner(
                processCount = count,
                onDismiss = graph::dismissMemoryKillNotice,
                modifier = if (report == null) Modifier.statusBarsPadding() else Modifier,
            )
        }
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .then(if (report != null || memoryKill != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier),
        ) {
            // Share and Save of every file card and preview below find a file through the open chat's stored events (AD-33).
            val export = rememberArtifactExport { artifact -> artifact.publishedIndex(state.conversationId, state.events) }
            CompositionLocalProvider(LocalArtifactExport provides export) {
                Screens(state, viewModel, providers, webSearchSettings, themeMode, onThemeMode, requestOrOpenNotifications)
            }
        }
    }

    if (state.showScheduleOnboarding) {
        ScheduleOnboardingDialog(
            notificationsGranted = state.notificationsGranted,
            canScheduleExactAlarms = state.canScheduleExactAlarms,
            ignoringBatteryOptimizations = state.ignoringBatteryOptimizations,
            onRequestNotifications = requestOrOpenNotifications,
            onDismiss = viewModel::dismissScheduleOnboarding,
        )
    }
}

@Composable
internal fun Screens(
    state: ChatState,
    viewModel: ChatViewModel,
    providers: ProvidersViewModel,
    webSearchSettings: WebSearchSettings,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onRequestNotifications: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val processLog by viewModel.processLog.collectAsStateWithLifecycle()
    val formSends by viewModel.formSends.collectAsStateWithLifecycle()
    val scheduleRuns by viewModel.scheduleRuns.collectAsStateWithLifecycle()
    val projectRules by viewModel.projectRules.collectAsStateWithLifecycle()
    val projectMemory by viewModel.projectMemory.collectAsStateWithLifecycle()
    val chatGoal by viewModel.chatGoal.collectAsStateWithLifecycle()
    val projectGoal by viewModel.projectGoal.collectAsStateWithLifecycle()
    val connectors by viewModel.connectors.collectAsStateWithLifecycle()
    val connectState by viewModel.connectState.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle) {
        // Only while the app is in front: Android opens nothing for an app in the background.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.signInPages.collect { page ->
                if (!openSignInPage(context, page)) (context.applicationContext as LumynoidApp).graph.connectors.browserMissing()
            }
        }
    }
    val goalControls = remember(viewModel) {
        GoalControls(viewModel::startGoal, viewModel::pauseGoal, viewModel::resumeGoal, viewModel::editGoal, viewModel::endGoal)
    }
    // The notes are read again whenever the app comes back: the shell may have changed them meanwhile (AD-35).
    LifecycleResumeEffect(Unit) {
        viewModel.refreshMemory()
        onPauseOrDispose {}
    }
    // Kept here, above the screen switch, so leaving the chat and coming back does not offer the same setup sheet again.
    var shownSetupSheets by rememberSaveable { mutableStateOf(ArrayList<String>()) }
    // Keeps the unsent draft while the action log, Web Search settings or Connectors is open. Above the animated switch so the
    // chat and the screen it opened can both be on screen during the transition; dropped once the chat group is left.
    val chatSaveable = rememberSaveableStateHolder()
    LaunchedEffect(state.screen) {
        if (state.screen !in ChatGroup) chatSaveable.removeState(CHAT_STATE_KEY)
    }
    var selected by remember(state.conversationId, state.screen, state.approvalFocus) {
        mutableStateOf<IndexedValue<ArtifactIdentity>?>(null)
    }
    val openArtifact: (ArtifactIdentity) -> Unit = { artifact ->
        artifact.publishedIndex(state.conversationId, state.events)?.let { index ->
            if (artifact.isHtml()) {
                context.startActivity(ArtifactHtmlActivity.intent(context, artifact, index))
            } else {
                selected = IndexedValue(index, artifact)
            }
        }
    }
    // The composer that opened the picker: Android may close the app behind it, and the chat open on return may be another.
    var pickerFor by rememberSaveable { mutableStateOf<String?>(null) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.attachFiles(uris, pickerFor)
    }
    val pickPhotos = rememberLauncherForActivityResult(PickPhotos()) { uris -> viewModel.attachFiles(uris, pickerFor) }
    // Here and not in the chat, so a Save still gets its document when Android recreated the activity behind the picker.
    val chatExport = rememberChatExport(state.conversationId)
    // The last project page, so the project screen keeps its content while it animates away.
    var lastProject by remember { mutableStateOf(state.projectPage) }
    if (state.projectPage != null && state.projectPage != lastProject) lastProject = state.projectPage

    AnimatedContent(
        targetState = state.screen,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = { depthTransition(initialState.depth, targetState.depth) },
        label = "screen",
    ) { screen ->
        // Opaque, so the two screens of a transition never show through each other.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).blockTouches()) {
            when (screen) {
                Screen.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                Screen.PROVIDER -> {
                    LaunchedEffect(Unit) { providers.refresh() }
                    ProvidersRoute(
                        providers,
                        canLeave = state.providerConfigured,
                        onLeave = viewModel::closeProvider,
                        onProviderDeleted = viewModel::providersChanged,
                    ) { form, startStep ->
                        FirstRunFlow(
                            form, providers, onFirstRunDone = viewModel::providerReady,
                            themeMode = themeMode, onThemeMode = onThemeMode,
                            phone = state, onRequestNotifications = onRequestNotifications,
                            webSearchSettings = webSearchSettings,
                            startStep = startStep,
                        )
                    }
                }
                Screen.CHAT, Screen.ACTION_LOG, Screen.WEB_SEARCH_SETTINGS, Screen.CONNECTORS -> {
                    if (screen == Screen.CHAT) {
                        chatSaveable.SaveableStateProvider(CHAT_STATE_KEY) {
                            ChatScreen(
                                state = state,
                                onSend = viewModel::send,
                                onStop = viewModel::stop,
                                onOpenProvider = viewModel::openProvider,
                                onOpenWebSearchSettings = viewModel::openWebSearchSettings,
                                onOpenConversations = viewModel::openConversations,
                                onNewConversation = viewModel::newConversation,
                                onApprovalDecision = viewModel::resolveApproval,
                                onOpenActionLog = viewModel::openActionLog,
                                onOpenArtifact = openArtifact,
                                onOpenCanvas = { canvasId -> context.startActivity(CanvasActivity.intent(context, canvasId)) },
                                onSendForm = viewModel::sendForm,
                                formSends = formSends,
                                shownSetupSheetIds = shownSetupSheets,
                                onSetupSheetShown = { id -> shownSetupSheets = ArrayList(shownSetupSheets + id) },
                                processLog = processLog,
                                onStopProcess = viewModel::stopProcess,
                                onPreviewProcess = { id ->
                                    if (viewModel.canPreviewProcess(id)) {
                                        scope.launch {
                                            val graph = (context.applicationContext as LumynoidApp).graph
                                            val clearInProcess = ServerPreviewData(context, io = graph.io).prepareOpen(id)
                                            context.startActivity(ServerPreviewActivity.intent(context, id, clearInProcess))
                                        }
                                    }
                                },
                                onRevokeShellGrant = viewModel::revokeShellGrant,
                                onWatchProcessLog = viewModel::watchProcessLog,
                                onContinue = viewModel::continueTask,
                                onAttach = {
                                    try {
                                        pickerFor = state.composerKey
                                        pickFiles.launch(arrayOf("*/*"))
                                    } catch (_: ActivityNotFoundException) {
                                        Toast.makeText(context, R.string.chat_attach_no_picker, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onAttachPhotos = {
                                    pickerFor = state.composerKey
                                    try {
                                        pickPhotos.launch(PickPhotos.MAX_PHOTOS)
                                    } catch (_: ActivityNotFoundException) {
                                        // A system without the photo picker gets the document picker, for images only.
                                        try {
                                            pickFiles.launch(arrayOf("image/*"))
                                        } catch (_: ActivityNotFoundException) {
                                            Toast.makeText(context, R.string.chat_attach_no_picker, Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onRemoveAttachment = viewModel::removeAttachment,
                                memory = state.chatProjectId?.let { projectId ->
                                    MemoryUi(projectMemory?.takeIf { it.projectId == projectId }?.files) { change ->
                                        viewModel.undoMemory(projectId, change)
                                    }
                                },
                                goal = chatGoal?.takeIf { it.ownerId == state.conversationId }?.goal,
                                projectGoal = projectGoal?.takeIf { it.ownerId == state.chatProjectId }?.goal,
                                goalControls = goalControls,
                                onSelectModel = viewModel::selectModel,
                                onUseDefaultModel = viewModel::useDefaultModel,
                                modelListActions = ModelListActions(
                                    onSearch = viewModel::loadModelLists,
                                    onRetry = viewModel::loadModelList,
                                    onClosed = viewModel::forgetModelLists,
                                ),
                                chatExport = chatExport,
                                connectors = connectors.orEmpty().filter { it.enabled }.map { it.name },
                                onOpenConnectors = viewModel::openConnectors,
                            )
                        }
                    } else if (screen == Screen.WEB_SEARCH_SETTINGS) {
                        WebSearchSettingsScreen(webSearchSettings, onBack = viewModel::closeWebSearchSettings)
                    } else if (screen == Screen.CONNECTORS) {
                        ConnectorsScreen(connectors, connectState, viewModel.connectorActions, onBack = viewModel::closeConnectors)
                    } else {
                        state.conversationId?.let { id ->
                            ActionLogScreen(
                                conversationId = id,
                                events = state.events,
                                title = state.title,
                                onBack = viewModel::closeActionLog,
                                onOpenArtifact = openArtifact,
                                loadEvent = { eventId -> viewModel.event(id, eventId) },
                            )
                        }
                    }
                }
                Screen.CONVERSATIONS -> {
                    val marks = rememberConversationMarks(state)
                    ConversationsScreen(
                        conversations = state.conversations,
                        projects = state.projects,
                        marks = marks,
                        deletingProjectIds = state.deletingProjectIds,
                        providerConfigured = state.providerConfigured,
                        onOpenProvider = viewModel::openProvider,
                        onOpen = viewModel::openConversation,
                        onOpenProject = viewModel::openProject,
                        onNew = viewModel::newConversation,
                        onRename = viewModel::renameConversation,
                        onDelete = viewModel::deleteConversation,
                        onCreateProject = viewModel::createProject,
                        onRenameProject = viewModel::renameProject,
                        onDeleteProject = viewModel::deleteProject,
                        onSchedules = viewModel::openSchedules,
                        onSettings = viewModel::openSettings,
                        onBack = viewModel::closeConversations,
                    )
                }
                Screen.SCHEDULES -> ScheduleScreen(
                    schedules = state.schedules,
                    lastRuns = scheduleRuns,
                    projects = state.projects,
                    canScheduleExactAlarms = state.canScheduleExactAlarms,
                    providerConfigured = state.providerConfigured,
                    setupStepsDone = setupStepsDone(
                        state.notificationsGranted, state.canScheduleExactAlarms, state.ignoringBatteryOptimizations,
                    ),
                    onOpenProvider = viewModel::openProvider,
                    onOpenReliabilityGuide = viewModel::openScheduleOnboarding,
                    onCreateSchedule = viewModel::createSchedule,
                    onUpdateSchedule = viewModel::updateSchedule,
                    onToggleSchedule = viewModel::setScheduleEnabled,
                    onSetAllowShell = viewModel::setScheduleAllowShell,
                    onDeleteSchedule = viewModel::deleteSchedule,
                    onOpenConversation = viewModel::openConversation,
                    onBack = viewModel::openConversations,
                )
                Screen.PROJECT -> {
                    val project = state.projectPage ?: lastProject.takeIf { state.screen != Screen.PROJECT }
                    if (project == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    } else {
                        ProjectScreen(
                            project = project,
                            conversations = remember(state.conversations, project.id) {
                                state.conversations.filter { it.projectId == project.id }
                            },
                            marks = rememberConversationMarks(state),
                            deletingProjectIds = state.deletingProjectIds,
                            providerConfigured = state.providerConfigured,
                            onOpenProvider = viewModel::openProvider,
                            onOpen = viewModel::openConversation,
                            onNew = { viewModel.newProjectConversation(project.id) },
                            onRename = viewModel::renameConversation,
                            onDelete = viewModel::deleteConversation,
                            onSaveInstructions = { instructions, onComplete ->
                                viewModel.saveProjectInstructions(project.id, instructions, onComplete)
                            },
                            // Until the new project's rules are read, the flow still holds the last page's.
                            rules = projectRules?.takeIf { it.projectId == project.id }?.rules,
                            onSetRule = { key, effect -> viewModel.setProjectRule(project.id, key, effect) },
                            memory = projectMemory?.takeIf { it.projectId == project.id }?.let { MemoryTabState(it.files) },
                            onSaveMemory = { file, draft, opened, onResult ->
                                viewModel.saveMemory(project.id, file, draft, opened, onResult)
                            },
                            onRefreshMemory = viewModel::refreshMemory,
                            goal = projectGoal?.takeIf { it.ownerId == project.id }?.goal,
                            onDeleteProject = { viewModel.deleteProject(project.id) },
                            onBack = viewModel::openConversations,
                        )
                    }
                }
                Screen.SETTINGS -> SettingsScreen(
                    info = SettingsInfo(
                        webSearch = webSearchSettings.config().primary.label,
                        skillCount = state.skills?.size,
                        connectors = connectors?.map { it.name },
                        taskLimit = state.taskLimit,
                        notificationsGranted = state.notificationsGranted,
                        setupStepsDone = setupStepsDone(
                            state.notificationsGranted, state.canScheduleExactAlarms, state.ignoringBatteryOptimizations,
                        ),
                        themeMode = themeMode,
                    ),
                    onBack = viewModel::closeSettings,
                    onProviders = viewModel::openProvider,
                    onWebSearch = viewModel::openWebSearchSettings,
                    onConnectors = viewModel::openConnectors,
                    onSkills = viewModel::openSkills,
                    // The call limit is edited on the provider screen, next to the models it applies to.
                    onTaskLimit = viewModel::openProvider,
                    onNotifications = { openNotificationSettings(context) },
                    onBattery = viewModel::openScheduleOnboarding,
                    onThemeMode = onThemeMode,
                )
                Screen.SKILLS -> {
                    val packagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) viewModel.installSkillPackage(uri)
                    }
                    SkillsScreen(
                        skills = state.skills,
                        onInstall = { packagePicker.launch(arrayOf("*/*")) },
                        onRemove = viewModel::removeSkill,
                        onBack = viewModel::closeSkills,
                    )
                }
            }
        }
    }

    if (state.screen in ChatGroup) {
        val selection = selected
        val stillPublished = remember(selection, state.conversationId, state.events) {
            selection?.let { it.value.publishedIndex(state.conversationId, state.events) == it.index } == true
        }
        if (selection != null && stillPublished) {
            ArtifactTextDialog(selection.value, selection.index, onClose = { selected = null })
        }
    }
}

/** The screens that share the chat's saved state: the chat and the screens it opens. */
private val ChatGroup = setOf(Screen.CHAT, Screen.ACTION_LOG, Screen.WEB_SEARCH_SETTINGS, Screen.CONNECTORS)

private const val CHAT_STATE_KEY = "chat"

/**
 * How deep a screen sits, for the direction of its transition: the chat list is the root, the chat and the pages it
 * leads to are one level in, and the screens they open are deeper. Loading has no place and only fades.
 */
private val Screen.depth: Int
    get() = when (this) {
        Screen.LOADING -> -1
        Screen.CONVERSATIONS -> 0
        Screen.CHAT, Screen.PROJECT, Screen.SCHEDULES, Screen.SETTINGS -> 1
        Screen.ACTION_LOG, Screen.WEB_SEARCH_SETTINGS, Screen.SKILLS, Screen.PROVIDER, Screen.CONNECTORS -> 2
    }

/** The chats that wait for the user, belong to a schedule or are busy, derived once per change of their sources. */
@Composable
private fun rememberConversationMarks(state: ChatState): ConversationMarks {
    val scheduledIds = remember(state.schedules) { state.schedules.mapTo(HashSet(state.schedules.size)) { it.conversationId } }
    return remember(state.waitingConversationIds, scheduledIds, state.pendingConversationIds) {
        ConversationMarks(state.waitingConversationIds, scheduledIds, state.pendingConversationIds)
    }
}

private const val PREFS_NOTIFICATION_PERMISSION = "notification_permission"
private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "requested"
