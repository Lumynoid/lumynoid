package dev.lusalhi.lumynoid.app

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import androidx.core.content.ContextCompat
import dev.lusalhi.lumynoid.app.connector.ConnectorHttp
import dev.lusalhi.lumynoid.app.connector.ConnectorStore
import dev.lusalhi.lumynoid.app.connector.ConnectorTools
import dev.lusalhi.lumynoid.app.connector.Connectors
import dev.lusalhi.lumynoid.app.connector.signInReturnPage
import dev.lusalhi.lumynoid.app.skill.SkillSourceTools
import dev.lusalhi.lumynoid.app.skill.SkillSources
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.configuredWebSearchRoutes
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.CanvasAnswers
import dev.lusalhi.lumynoid.core.CanvasSend
import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.EmptyBackgroundProcessPort
import dev.lusalhi.lumynoid.core.FormAnswers
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectMemoryPort
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.RearmResult
import dev.lusalhi.lumynoid.core.SchedulerPort
import dev.lusalhi.lumynoid.core.SkillTools
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.ToolSessionRelease
import dev.lusalhi.lumynoid.core.scope
import dev.lusalhi.lumynoid.data.LumynoidData
import dev.lusalhi.lumynoid.llm.LlmRouter
import dev.lusalhi.lumynoid.llm.ProviderAdapters
import dev.lusalhi.lumynoid.llm.ProviderAdmin
import dev.lusalhi.lumynoid.scheduler.AndroidAlarmScheduler
import dev.lusalhi.lumynoid.scheduler.ScheduleManager
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import dev.lusalhi.lumynoid.userland.UserlandRuntime
import dev.lusalhi.lumynoid.userland.WorkspacePreview
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** Composition root (AD-1): the only place adapters are assembled, by hand and without a DI framework. */
class AppGraph(private val application: Application) {
    /** The one dispatcher for file, secret and preference work; every component below gets it from here. */
    internal val io: CoroutineDispatcher = Dispatchers.IO

    /** Plain chats' scratch workspaces (AD-27): deleted with their chat and swept at start. */
    private val chatWorkspaces = UserlandRuntime.chatWorkspaces(application, io)

    /** Moves the files of a message into its workspace (AD-33). It needs no Linux runtime; the chat only offers files when the runtime exists. */
    private val attachmentPort = UserlandRuntime.attachments(application, io)

    /** Files of large tool outputs (AD-31): the runner writes them and deleting a chat removes them. */
    private val spills = UserlandRuntime.spills(application, io)

    /**
     * `MEMORY.md` and `PROGRESS.md` of projects (AD-35): the runner, the Memory tab and Undo all write through it. It needs no Linux
     * runtime. [workspaceOf] reads the project's workspace while it is active, inside the workspace write lock.
     */
    internal val projectMemory: ProjectMemoryPort = UserlandRuntime.projectMemory(application, { id -> data.activeWorkspaceId(id) }, io)

    /** Where picked files wait until the message is accepted; this run's own folder (AD-33). */
    internal val attachmentStaging = AttachmentStaging(application.cacheDir)

    /** Runs a Save that must outlive the screen that started it, so a recreated activity cannot cut the file short (AD-33). */
    internal val exportScope = CoroutineScope(SupervisorJob() + io)

    private val startedAtMillis = System.currentTimeMillis()
    private val sweptTransientFiles = AtomicBoolean(false)

    /**
     * Deletes the staged files and share copies that earlier runs left behind (AD-33). Main process only, once, off the caller's
     * thread, and never what this run made: its staging folder has its own name, and its share copies are newer than the start.
     */
    internal fun sweepTransientFiles() {
        if (Application.getProcessName() != application.packageName) return
        if (!sweptTransientFiles.compareAndSet(false, true)) return
        exportScope.launch {
            runCatching { attachmentStaging.sweepEarlierRuns() }
            runCatching { sweepExports(File(application.cacheDir, EXPORT_FOLDER), startedAtMillis) }
        }
    }

    val data: LumynoidData = LumynoidData(
        application,
        deleteWhenIdle = { id, delete -> runner.deleteWhenIdle(id, delete) },
        withLifecycle = { action -> runner.withConversationLifecycle(action) },
        deleteWorkspace = { id -> UserlandRuntime.deleteWorkspace(application, id, io) },
        chatWorkspaces = chatWorkspaces,
        spills = spills,
        deleteProjectSchedules = { id -> scheduleManager.cancelAndDeleteForProject(id) },
        processes = { backgroundProcesses },
        // Only an existing runner can hold a grant; building one here would just give a fresh runner with none.
        revokeConversationGrant = { id -> if (runnerHandle.isInitialized()) runnerHandle.value.revokeConversationGrant(id) },
        io = io,
        // A goal's running round is stopped and awaited before its chat or project is deleted (AD-35); the runner is built when needed.
        endGoals = { ids -> runner.endGoalsForDeletion(ids) },
    )

    private val httpClient = HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 60_000
            // No overall request timeout: an answer streams for as long as the provider keeps sending.
        }
    }

    private val adapters = ProviderAdapters(httpClient)

    val llm = LlmRouter(adapters, data.providerConfigs, data.secrets, elapsedMillis = SystemClock::elapsedRealtime)
    val providerAdmin: ProviderAdminPort = ProviderAdmin(adapters, data.providerConfigs, data.secrets, llm)
    internal val webSearchSettings = WebSearchSettings(
        application.getSharedPreferences("web_search", Context.MODE_PRIVATE),
        data.secrets,
        io,
    )
    private val webTools by lazy {
        val transport = PublicWebTransport()
        WebTools(
            transport,
            configuredWebSearchRoutes(webSearchSettings::snapshot, transport, webSearchSettings::braveKey),
            SkillSourceTools(SkillSources(transport), data.skillPlans),
        )
    }

    /** The services the user connected (AD-38). */
    internal val connectors: Connectors by lazy {
        Connectors(
            ConnectorStore(File(application.filesDir, "connectors.json"), data.secrets),
            ConnectorHttp(),
            appVersionName(application),
            agentScope,
            { signInReturnPage(application) },
            io,
        )
    }

    /** The browser came back from a service's sign-in, so the app should show how it went. */
    internal var connectorReturned = false

    internal val themeMode = ThemeModeSetting(application)
    // Kept as a handle so the preview provider can read the registry only if the runtime already exists (it never builds it).
    private val userlandHandle: Lazy<UserlandRuntime?> = lazy {
        UserlandRuntime.create(application, httpClient, data.skillFolders, io)?.also {
            syncProcessStateSummary(it.backgroundProcesses)
            announceEndedProcesses(it.backgroundProcesses)
        }
    }
    val userland: UserlandRuntime? get() = userlandHandle.value

    /** What the UI and the foreground service see of background processes; empty without the Linux runtime (non-arm64). */
    val backgroundProcesses: BackgroundProcessPort get() = userland?.backgroundProcesses ?: EmptyBackgroundProcessPort

    /**
     * Keeps `ActivityManager.setProcessStateSummary` (API 30+) at the number of RUNNING background processes, so that after
     * a low-memory kill the next start can tell how many were stopped. Main process only.
     */
    private fun syncProcessStateSummary(port: BackgroundProcessPort) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Application.getProcessName() != application.packageName) return
        val manager = application.getSystemService(ActivityManager::class.java) ?: return
        agentScope.launch {
            port.processes.map(::runningCount).distinctUntilChanged().collect { count ->
                runCatching { manager.setProcessStateSummary(processSummaryOf(count)) }
            }
        }
    }

    /**
     * The declared port of a RUNNING background process, for the local server preview's provider (AD-29); null when it is not
     * running, has no port, or the runtime was never started. Never builds the runtime.
     */
    internal fun runningServerPortOf(processId: String): Int? {
        if (!userlandHandle.isInitialized()) return null
        return runningServerPort(backgroundProcesses.processes.value, processId)
    }

    /**
     * Tells open server previews to close when their process leaves RUNNING (stopped, exited or gone from the registry).
     * Main process only.
     */
    private fun announceEndedProcesses(port: BackgroundProcessPort) {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            var running = emptySet<String>()
            port.processes.collect { list ->
                endedProcessIds(running, list).forEach { sendServerPreviewEnded(application, it) }
                running = runningProcessIds(list)
            }
        }
    }

    private val memoryKill by lazy { MutableStateFlow(readMemoryKillNotice()) }

    /**
     * How many background processes the last memory kill stopped, or null. Read on first access from the activity, not when
     * the graph is built: an alarm-started process without a screen must not use up the notice. Kept per process, so a theme
     * change does not lose the banner before it is dismissed.
     */
    internal val memoryKillNotice: StateFlow<Int?> get() = memoryKill.asStateFlow()

    internal fun dismissMemoryKillNotice() {
        memoryKill.value = null
    }

    private fun readMemoryKillNotice(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Application.getProcessName() != application.packageName) return null
        return runCatching {
            val manager = application.getSystemService(ActivityManager::class.java) ?: return null
            val exits = manager.getHistoricalProcessExitReasons(application.packageName, 0, 0)
                .filter { it.processName == application.packageName }
                .map { ExitRecord(it.reason == ApplicationExitInfo.REASON_LOW_MEMORY, it.timestamp, it.processStateSummary) }
            val prefs = application.getSharedPreferences(MEMORY_KILL_PREFS, Context.MODE_PRIVATE)
            val decision = memoryKillDecision(exits, prefs.getLong(KEY_HANDLED_EXIT, 0L))
            prefs.edit().putLong(KEY_HANDLED_EXIT, decision.handledUpTo).apply()
            decision.processCount
        }.getOrNull()
    }
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val approvalNotifications = ApprovalNotifications(application, ::scheduleNotificationTitle)
    internal val taskResultNotifications = TaskResultNotifications(application)
    private val scheduleOnboardingLock = Any()
    private val scheduleOnboardingPrefs by lazy {
        application.getSharedPreferences(SCHEDULE_ONBOARDING_PREFS, Context.MODE_PRIVATE)
    }
    private val _pendingFirstScheduleOnboarding = MutableStateFlow(
        scheduleOnboardingPrefs.getBoolean(KEY_SCHEDULE_ONBOARDING_PENDING, false) &&
            !scheduleOnboardingPrefs.getBoolean(KEY_SCHEDULE_ONBOARDING_SHOWN, false),
    )
    internal val pendingFirstScheduleOnboarding: StateFlow<Boolean> = _pendingFirstScheduleOnboarding.asStateFlow()

    private fun markFirstScheduleOnboardingPendingIfUnshown() {
        synchronized(scheduleOnboardingLock) {
            if (scheduleOnboardingPrefs.getBoolean(KEY_SCHEDULE_ONBOARDING_SHOWN, false)) return
            scheduleOnboardingPrefs.edit()
                .putBoolean(KEY_SCHEDULE_ONBOARDING_PENDING, true)
                .apply()
            _pendingFirstScheduleOnboarding.value = true
        }
    }

    internal fun consumeFirstScheduleOnboarding(): Boolean = synchronized(scheduleOnboardingLock) {
        val wasPending = _pendingFirstScheduleOnboarding.value &&
            !scheduleOnboardingPrefs.getBoolean(KEY_SCHEDULE_ONBOARDING_SHOWN, false)
        scheduleOnboardingPrefs.edit()
            .putBoolean(KEY_SCHEDULE_ONBOARDING_SHOWN, true)
            .putBoolean(KEY_SCHEDULE_ONBOARDING_PENDING, false)
            .apply()
        _pendingFirstScheduleOnboarding.value = false
        wasPending
    }

    internal val scheduleManager: ScheduleManager by lazy {
        val alarmScheduler = AndroidAlarmScheduler(
            context = application,
            pendingIntentFor = { scheduleId, fireAtMillis ->
                ScheduleAlarmReceiver.alarmPendingIntent(application, scheduleId, fireAtMillis)
            },
            catchUpPendingIntentFor = { scheduleId, fireAtMillis ->
                ScheduleAlarmReceiver.catchUpPendingIntent(application, scheduleId, fireAtMillis)
            },
        )
        ScheduleManager(
            store = data.scheduledTasks,
            conversations = data.conversations,
            alarms = alarmScheduler,
            submitScheduled = { request, runKey -> runner.submit(request, runKey) },
            withTargetLifecycle = { action -> runner.withConversationLifecycle { action() } },
            isProjectActive = data::isProjectActive,
            onScheduleCreated = { _, _ -> markFirstScheduleOnboardingPendingIfUnshown() },
        )
    }
    val scheduler: SchedulerPort get() = scheduleManager
    // Kept as a handle so revoking a deleted chat's shell grant can tell whether a runner (and so any grant) exists yet.
    private val runnerHandle: Lazy<TaskRunner> = lazy {
        TaskRunner(
            llm, data.events, agentScope,
            tools = ToolRegistry(
                listOfNotNull(userland, ScheduleToolProvider(scheduleManager), webTools, SkillTools(data.skills), ConnectorTools(connectors)),
            ),
            toolSessions = userland ?: ToolSessionRelease {},
            elapsedMillis = SystemClock::elapsedRealtime,
            maxLlmCalls = data.taskSettings::maxLlmCalls,
            resolveWorkspace = data.conversations::workspace,
            instructionsForWorkspace = data.projects::instructionsForWorkspace,
            projectRules = data.projects,
            projectGoals = data.projects,
            onGoalEnded = { goal -> taskResultNotifications.notifyGoalEnded(goal) },
            onTaskCompleted = { completed ->
                val origin = completed.origin
                if (origin is Origin.Scheduled) {
                    taskResultNotifications.notifyCompleted(
                        completed,
                        scheduleNotificationTitle(origin.scheduleId),
                    )
                }
            },
            isScheduledRunActive = { scheduleId ->
                val task = data.scheduledTasks.get(scheduleId)
                task != null && task.enabled && task.nextFireAtMillis != null &&
                    (task.projectId?.let { data.isProjectActive(it) } ?: true) &&
                    data.conversations.workspace(task.conversationId) != null
            },
            storedSchedule = data.scheduledTasks::get,
            skillCatalog = data.skills,
            skillPlans = data.skillPlans,
            beforeAdmission = ::sweepChatWorkspaces,
            zoneId = { ZoneId.systemDefault().id },
            attachmentPort = attachmentPort,
            attachmentBlobs = data.attachmentBlobs,
            // Without the Linux runtime the model has no shell_read_file, so it gets no path to read.
            spills = spills.takeIf { userland != null },
            projectMemory = projectMemory,
            conversationModel = data.conversations::pickedModel,
            showsCanvases = true,
        ).also { approvalNotifications.observe(it, agentScope) }
    }
    val runner: TaskRunner get() = runnerHandle.value

    /** Where [CanvasAnswerProvider] hands over the answer of a canvas (AD-36). Main process only: it submits to the runner. */
    internal val canvasAnswers: CanvasAnswers by lazy {
        CanvasAnswers(find = data::canvas, release = data::releaseRunKey, submit = { request, runKey -> runner.submit(request, runKey) })
    }

    private val formAnswers: FormAnswers by lazy {
        FormAnswers(find = data::form, release = data::releaseRunKey, submit = { request, runKey -> runner.submit(request, runKey) })
    }

    /**
     * Sends the answer of a form (AD-37). It runs in the scope of the process: leaving the screen must not stop it between storing the
     * message and queuing its task.
     */
    internal suspend fun sendForm(formId: String, json: String): CanvasSend =
        agentScope.async { formAnswers.send(formId, json) }.await()

    private suspend fun scheduleNotificationTitle(scheduleId: String): String? = try {
        data.scheduledTasks.get(scheduleId)?.prompt?.let(ConversationTitle::from)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Deletes the scratch trees of chats that no longer exist (AD-27), e.g. after a crash between a chat's scratch delete and
     * its row delete. Main process only, before the runner admits any task; the port lists the trees before it reads the live
     * conversation IDs. Errors are ignored by the runner.
     */
    private suspend fun sweepChatWorkspaces() {
        if (Application.getProcessName() != application.packageName) return
        chatWorkspaces.sweep { data.liveConversationIds() }
        // Plans of chats that are gone, e.g. after a crash mid-delete (AD-21).
        data.skillPlans.sweepPlans { data.liveConversationIds() }
    }

    internal fun adoptLegacyWorkspaces() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            try {
                data.adoptLegacyWorkspaces(application.getString(R.string.project_untitled)) { id ->
                    UserlandRuntime.legacyWorkspaceHasData(application, id, io)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LegacyWorkspaceAdoption", "Adoption paused; will retry when the app starts again", e)
            }
        }
    }

    /**
     * Deletes what older versions left, in order: the retired pre-Debian rootfs folder, the per-project package roots of a
     * version before the shared package environment (plans stay), and the pinned Node download with the per-project npm
     * installs, then the isolated skill runtime's files (installed skills stay). Workspaces stay. Each step logs its own
     * failure and does not stop the next; a failed step is retried at the next start.
     */
    internal fun removeLegacyUserlandData() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            runLegacyCleanups(
                listOf(
                    "LegacyRootfsCleanup" to { UserlandRuntime.removeLegacyRootfs(application, io) },
                    "LegacyPackageRootCleanup" to { UserlandRuntime.removeLegacyPackageRoots(application, io) },
                    "LegacyNodeCleanup" to { UserlandRuntime.removeLegacyNodeAndInstalls(application, io) },
                    legacySkillRuntimeCleanup(application.filesDir, application.cacheDir, io),
                ),
            ) { tag, e -> Log.w(tag, "Cleanup paused; will retry when the app starts again", e) }
        }
    }

    internal fun reconcileSchedulesInBackground(
        updateSystemZone: Boolean = false,
        overrideZoneId: String? = null,
        onFinished: (() -> Unit)? = null,
    ) {
        if (Application.getProcessName() != application.packageName) {
            onFinished?.invoke()
            return
        }
        agentScope.launch {
            try {
                reconcileSchedules(updateSystemZone = updateSystemZone, overrideZoneId = overrideZoneId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ScheduleReconcile", "Schedule reconciliation failed", e)
            } finally {
                onFinished?.invoke()
            }
        }
    }

    internal suspend fun reconcileSchedules(
        updateSystemZone: Boolean = false,
        overrideZoneId: String? = null,
    ): RearmResult {
        val result = withContext(io) {
            scheduleManager.rearmAll(updateSystemZone = updateSystemZone, overrideZoneId = overrideZoneId)
        }
        for (catchUp in result.catchUps) {
            dispatchCatchUp(catchUp)
        }
        return result
    }

    private fun dispatchCatchUp(catchUp: CatchUpRun) {
        dispatchCatchUpWithFallback(
            run = catchUp,
            nowMillis = System::currentTimeMillis,
            canScheduleExactAlarms = scheduleManager::canScheduleExactAlarms,
            startForeground = { run ->
                ContextCompat.startForegroundService(
                    application,
                    AgentService.scheduledRunIntent(application, run.scheduleId, run.fireAtMillis),
                )
            },
            scheduleExactFallback = { run, triggerAtMillis ->
                val alarmManager = application.getSystemService(AlarmManager::class.java) ?: return@dispatchCatchUpWithFallback
                val pendingIntent = ScheduleAlarmReceiver.catchUpPendingIntent(
                    application,
                    run.scheduleId,
                    run.fireAtMillis,
                )
                try {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
                } catch (e: SecurityException) {
                    Log.w("ScheduleReconcile", "Exact alarm permission revoked before catch-up fallback", e)
                }
            },
            onForegroundBlocked = { e ->
                Log.w(
                    "ScheduleReconcile",
                    "FGS start blocked for catch-up ${catchUp.scheduleId}; scheduling exact fallback alarm",
                    e,
                )
            },
        )
    }

    internal suspend fun previewArtifact(conversationId: String, resultId: String, index: Int): PublishedArtifact? =
        resolvePublishedArtifact(data, application, conversationId, resultId, index)

    private companion object {
        const val SCHEDULE_ONBOARDING_PREFS = "schedule_onboarding"
        const val KEY_SCHEDULE_ONBOARDING_SHOWN = "shown"
        const val KEY_SCHEDULE_ONBOARDING_PENDING = "pending"
        const val MEMORY_KILL_PREFS = "memory_kill_notice"
        const val KEY_HANDLED_EXIT = "handled_exit_timestamp"
    }
}

internal data class PublishedArtifact(val artifact: ArtifactIdentity, val workspace: WorkspacePreview)

/**
 * The production artifact resolver: a persisted [TaskEvent.ToolResult] plus the conversation's stored scope (AD-18, AD-27): the
 * project's workspace, or a plain chat's own scratch, which the preview reads only if it exists and never creates. Extracted
 * so the diagnostic fixture validates targets with the same rules. A missing event (a deleted chat), an unresolved scope
 * (pending legacy or deleting project) or a bad index yields null. No workspace ID is ever taken from the caller.
 */
internal suspend fun resolvePublishedArtifact(
    data: LumynoidData,
    context: Context,
    conversationId: String,
    resultId: String,
    index: Int,
): PublishedArtifact? {
    val result = data.event(conversationId, resultId) as? TaskEvent.ToolResult ?: return null
    val file = result.outcome.artifacts.getOrNull(index) ?: return null
    val scope = data.conversations.workspace(conversationId)?.scope(conversationId) ?: return null
    return PublishedArtifact(
        ArtifactIdentity(conversationId, resultId, file.path, file.mediaType),
        WorkspacePreview(context, scope),
    )
}

/**
 * The step that deletes what the isolated skill runtime of a version before 6.12 left: `files/skill-runtime` and
 * `cache/skill-*.snapshot`. The installed-skill catalog stays.
 */
internal fun legacySkillRuntimeCleanup(
    files: File,
    cache: File,
    io: CoroutineDispatcher = Dispatchers.IO,
): Pair<String, suspend () -> Unit> =
    "LegacySkillRuntimeCleanup" to { UserlandRuntime.removeLegacySkillRuntime(files, cache, io) }

/**
 * Runs each `(tag, step)` in order. A failing step is passed to [warn] with its tag and does not stop the next one;
 * cancellation is never swallowed.
 */
internal suspend fun runLegacyCleanups(
    steps: List<Pair<String, suspend () -> Unit>>,
    warn: (String, Exception) -> Unit,
) {
    for ((tag, step) in steps) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn(tag, e)
        }
    }
}

/** The WebView data folder suffix of a process that hosts a WebView, or null for the others. */
internal fun webViewDataSuffixFor(processName: String?, packageName: String): String? = when (processName) {
    "$packageName:preview" -> "preview"
    "$packageName:serverpreview" -> "serverpreview"
    else -> null
}

class LumynoidApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Each WebView process needs its own data folder; two of them must never share one (API 28+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) webViewDataSuffixFor(getProcessName(), packageName)?.let(WebView::setDataDirectorySuffix)
        // First, before the lazy graph: a crash while the graph builds must still be recorded (AD-25).
        CrashHandler.install(this)
        if (getProcessName() == packageName) syncApplicationNightMode(this)
    }

    val graph: AppGraph by lazy { AppGraph(this) }
}
