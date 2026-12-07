package dev.lusalhi.lumynoid.app

import android.Manifest.permission.POST_NOTIFICATIONS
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
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

class MainActivity : ComponentActivity() {
    private val viewModel: ChatViewModel by viewModels()
    private val providers: ProvidersViewModel by viewModels()
    private val webSearchSettings get() = (application as LumynoidApp).graph.webSearchSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.openApprovalNotification()
        viewModel.openResultNotification()
        setContent {
            LumynoidTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Root(viewModel, providers, webSearchSettings)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.openApprovalNotification()
        viewModel.openResultNotification()
    }

    override fun onStart() {
        super.onStart()
        val graph = (application as LumynoidApp).graph
        graph.adoptLegacyWorkspaces()
        graph.removeLegacyRootfs()
        graph.reconcileSchedulesInBackground()
        viewModel.connectAgent()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshScheduleReliabilityState()
    }

    override fun onStop() {
        viewModel.disconnectAgent()
        super.onStop()
    }
}

@Composable
private fun Root(viewModel: ChatViewModel, providers: ProvidersViewModel, webSearchSettings: WebSearchSettings) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.refreshNotificationPermission()
    }
    LaunchedEffect(state.screen, state.providerConfigured) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            state.screen == Screen.CHAT && state.providerConfigured &&
            context.checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = context.getSharedPreferences(PREFS_NOTIFICATION_PERMISSION, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) {
                prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
                notificationPermission.launch(POST_NOTIFICATIONS)
            }
        }
    }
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
        Box(
            Modifier.weight(1f).fillMaxWidth()
                .then(if (report != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier),
        ) {
            Screens(state, viewModel, providers, webSearchSettings)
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
) {
    val context = LocalContext.current
    when (state.screen) {
        Screen.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        Screen.PROVIDER -> {
            LaunchedEffect(Unit) { providers.refresh() }
            ProvidersRoute(
                providers,
                canLeave = state.providerConfigured,
                onLeave = viewModel::closeProvider,
                onFirstRunDone = viewModel::providerReady,
            )
        }
        Screen.CHAT, Screen.ACTION_LOG, Screen.WEB_SEARCH_SETTINGS -> {
            // Keep the unsent draft when opening the action log or Web Search settings.
            val chatSaveable = rememberSaveableStateHolder()
            var packagePickerChat by rememberSaveable { mutableStateOf<String?>(null) }
            var inputPickerChat by rememberSaveable { mutableStateOf<String?>(null) }
            val packagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val chat = packagePickerChat
                packagePickerChat = null
                if (uri != null && chat != null) viewModel.pickSkillPackage(chat, uri)
            }
            val inputPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val chat = inputPickerChat
                inputPickerChat = null
                if (uri != null && chat != null) viewModel.pickSkillInput(chat, uri)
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
            if (state.screen == Screen.CHAT) {
                chatSaveable.SaveableStateProvider("chat") {
                    ChatScreen(
                        state = state,
                        onSend = viewModel::send,
                        onStop = viewModel::stop,
                        onOpenProvider = viewModel::openProvider,
                        onOpenWebSearchSettings = viewModel::openWebSearchSettings,
                        onInstallSampleSkill = viewModel::installSampleSkill,
                        onOpenConversations = viewModel::openConversations,
                        onNewConversation = viewModel::newConversation,
                        onApprovalDecision = viewModel::resolveApproval,
                        onOpenActionLog = viewModel::openActionLog,
                        onOpenArtifact = openArtifact,
                        onInstallSkillPackage = if (viewModel.cliSkillsAvailable) {
                            {
                                packagePickerChat = state.composerKey
                                packagePicker.launch(arrayOf("*/*"))
                            }
                        } else null,
                        onRequestSkillInstall = if (viewModel.cliSkillsAvailable) {
                            { value -> state.composerKey?.let { viewModel.requestSkillInstall(it, value) } }
                        } else null,
                        onSkillSourceDecision = viewModel::decideSkillSource,
                        skillAccountIds = viewModel.skillAccountIds,
                        onConnectSkillAccount = viewModel::connectSkillAccount,
                        onRevokeSkillAccount = viewModel::revokeSkillAccount,
                        onPickSkillInput = if (viewModel.cliSkillsAvailable && state.providerConfigured) {
                            {
                                inputPickerChat = state.composerKey
                                inputPicker.launch(arrayOf("*/*"))
                            }
                        } else null,
                        onClearSkillInput = viewModel::clearSkillInput,
                    )
                }
            } else if (state.screen == Screen.WEB_SEARCH_SETTINGS) {
                WebSearchSettingsScreen(webSearchSettings, onBack = viewModel::closeWebSearchSettings)
            } else {
                state.conversationId?.let { id ->
                    ActionLogScreen(
                        conversationId = id,
                        events = state.events,
                        title = state.title,
                        onBack = viewModel::closeActionLog,
                        onOpenArtifact = openArtifact,
                    )
                }
            }
            val selection = selected
            val stillPublished = remember(selection, state.conversationId, state.events) {
                selection?.let { it.value.publishedIndex(state.conversationId, state.events) == it.index } == true
            }
            if (selection != null && stillPublished) {
                ArtifactTextDialog(selection.value, selection.index, onClose = { selected = null })
            }
        }
        Screen.CONVERSATIONS -> {
            val scheduledConversationIds = remember(state.schedules) {
                state.schedules.mapTo(HashSet(state.schedules.size)) { it.conversationId }
            }
            ConversationListScreen(
                conversations = remember(state.conversations) { state.conversations.filter { it.projectId == null } },
                openId = state.conversationId,
                pendingIds = state.pendingConversationIds,
                providerConfigured = state.providerConfigured,
                onOpenProvider = viewModel::openProvider,
                onOpen = viewModel::openConversation,
                onNew = viewModel::newConversation,
                onRename = viewModel::renameConversation,
                onDelete = viewModel::deleteConversation,
                onBack = viewModel::closeConversations,
                onProjects = viewModel::openProjects,
                onSchedules = viewModel::openSchedules,
                scheduledConversationIds = scheduledConversationIds,
            )
        }
        Screen.SCHEDULES -> ScheduleScreen(
            schedules = state.schedules,
            projects = state.projects,
            canScheduleExactAlarms = state.canScheduleExactAlarms,
            providerConfigured = state.providerConfigured,
            onOpenProvider = viewModel::openProvider,
            onOpenReliabilityGuide = viewModel::openScheduleOnboarding,
            onCreateSchedule = viewModel::createSchedule,
            onUpdateSchedule = viewModel::updateSchedule,
            onToggleSchedule = viewModel::setScheduleEnabled,
            onDeleteSchedule = viewModel::deleteSchedule,
            onOpenConversation = viewModel::openConversation,
            onBack = viewModel::openConversations,
        )
        Screen.PROJECTS -> ProjectsScreen(
            projects = state.projects,
            conversations = state.conversations,
            pendingIds = state.pendingConversationIds,
            deletingIds = state.deletingProjectIds,
            onOpen = viewModel::openProject,
            onCreate = viewModel::createProject,
            onDelete = viewModel::deleteProject,
            onBack = viewModel::openConversations,
        )
        Screen.PROJECT -> {
            val project = state.projectPage
            if (project == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                val scheduledConversationIds = remember(state.schedules) {
                    state.schedules.mapTo(HashSet(state.schedules.size)) { it.conversationId }
                }
                ConversationListScreen(
                    conversations = remember(state.conversations, project.id) {
                        state.conversations.filter { it.projectId == project.id }
                    },
                    openId = state.conversationId,
                    pendingIds = state.pendingConversationIds,
                    providerConfigured = state.providerConfigured,
                    onOpenProvider = viewModel::openProvider,
                    onOpen = viewModel::openConversation,
                    onNew = { viewModel.newProjectConversation(project.id) },
                    onRename = viewModel::renameConversation,
                    onDelete = viewModel::deleteConversation,
                    onBack = viewModel::openProjects,
                    projectName = project.name,
                    projectInstructions = project.instructions,
                    onSaveInstructions = { instructions, onComplete ->
                        viewModel.saveProjectInstructions(project.id, instructions, onComplete)
                    },
                    scheduledConversationIds = scheduledConversationIds,
                )
            }
        }
    }
}

@Composable
internal fun LumynoidTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

private const val PREFS_NOTIFICATION_PERMISSION = "notification_permission"
private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "requested"
