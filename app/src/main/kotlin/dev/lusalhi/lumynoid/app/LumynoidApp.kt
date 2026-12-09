package dev.lusalhi.lumynoid.app

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import androidx.core.content.ContextCompat
import dev.lusalhi.lumynoid.app.skill.AndroidCliSkillRuntime
import dev.lusalhi.lumynoid.app.web.PublicWebTransport
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.configuredWebSearchRoutes
import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.RearmResult
import dev.lusalhi.lumynoid.core.SchedulerPort
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.ToolSessionRelease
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Composition root (AD-1): the only place adapters are assembled, by hand and without a DI framework. */
class AppGraph(private val application: Application) {
    val data: LumynoidData = LumynoidData(
        application,
        deleteWhenIdle = { id, delete -> runner.deleteWhenIdle(id, delete) },
        withLifecycle = { action -> runner.withConversationLifecycle(action) },
        deleteWorkspace = { id -> UserlandRuntime.deleteWorkspace(application, id) },
        deleteProjectSchedules = { id -> scheduleManager.cancelAndDeleteForProject(id) },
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
    )
    private val webTools by lazy {
        val transport = PublicWebTransport()
        WebTools(
            transport, configuredWebSearchRoutes(webSearchSettings::snapshot, transport, webSearchSettings::braveKey),
        )
    }

    internal val themeMode = ThemeModeSetting(application)
    internal val cliSkills by lazy { AndroidCliSkillRuntime(application) }
    val userland by lazy { UserlandRuntime.create(application, httpClient) }
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val approvalNotifications = ApprovalNotifications(application, ::scheduleNotificationTitle)
    internal val scheduleResultNotifications = ScheduleResultNotifications(application)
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
    val runner: TaskRunner by lazy {
        TaskRunner(
            llm, data.events, agentScope,
            tools = ToolRegistry(listOfNotNull(userland, ScheduleToolProvider(scheduleManager), webTools)),
            toolSessions = userland ?: ToolSessionRelease {},
            elapsedMillis = SystemClock::elapsedRealtime,
            maxLlmCalls = data.taskSettings::maxLlmCalls,
            resolveWorkspace = data.conversations::workspace,
            instructionsForWorkspace = data.projects::instructionsForWorkspace,
            onTaskCompleted = { completed ->
                val origin = completed.origin
                if (origin is Origin.Scheduled) {
                    scheduleResultNotifications.notifyCompleted(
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
            skillCatalog = data.skills,
            cliSkillRuntime = cliSkills,
        ).also { approvalNotifications.observe(it, agentScope) }
    }

    private suspend fun scheduleNotificationTitle(scheduleId: String): String? = try {
        data.scheduledTasks.get(scheduleId)?.prompt?.let(ConversationTitle::from)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal fun adoptLegacyWorkspaces() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            try {
                data.adoptLegacyWorkspaces(application.getString(R.string.project_untitled)) { id ->
                    UserlandRuntime.legacyWorkspaceHasData(application, id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LegacyWorkspaceAdoption", "Adoption paused; will retry when the app starts again", e)
            }
        }
    }

    /** Removes the retired pre-Debian rootfs folder of an older version. A failure is logged and retried at the next start. */
    internal fun removeLegacyRootfs() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            try {
                UserlandRuntime.removeLegacyRootfs(application)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LegacyRootfsCleanup", "Cleanup paused; will retry when the app starts again", e)
            }
        }
    }

    /**
     * Removes the per-project package roots of a version before the shared package environment; plans and workspaces stay.
     * A failure is logged and retried at the next start.
     */
    internal fun removeLegacyPackageRoots() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            try {
                UserlandRuntime.removeLegacyPackageRoots(application)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LegacyPackageRootCleanup", "Cleanup paused; will retry when the app starts again", e)
            }
        }
    }

    /**
     * Removes the pinned Node download and the per-project npm installs of a version that bundled them; workspaces stay.
     * A failure is logged and retried at the next start.
     */
    internal fun removeLegacyNodeAndInstalls() {
        if (Application.getProcessName() != application.packageName) return
        agentScope.launch {
            try {
                UserlandRuntime.removeLegacyNodeAndInstalls(application)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LegacyNodeCleanup", "Cleanup paused; will retry when the app starts again", e)
            }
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
        val result = withContext(Dispatchers.IO) {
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
    }
}

internal data class PublishedArtifact(val artifact: ArtifactIdentity, val workspace: WorkspacePreview)

/**
 * The production artifact resolver: a persisted [TaskEvent.ToolResult] plus the conversation's resolved
 * project scope. Extracted unchanged so the diagnostic fixture validates targets with the same rules.
 * A missing event, a non-project scope (plain, pending legacy or deleting project) or a bad index yields null.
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
    val scope = data.conversations.workspace(conversationId) as? ConversationWorkspace.Project ?: return null
    return PublishedArtifact(
        ArtifactIdentity(conversationId, resultId, file.path, file.mediaType),
        WorkspacePreview(context, scope.workspaceId),
    )
}

class LumynoidApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // A bindIsolatedService instance has its own UID and cannot access app storage.
        if (getProcessName().startsWith("$packageName:skill")) return
        if (Build.VERSION.SDK_INT >= 30 && getProcessName() == "$packageName:preview") {
            WebView.setDataDirectorySuffix("preview")
        }
        // First, before the lazy graph: a crash while the graph builds must still be recorded (AD-25).
        CrashHandler.install(this)
        if (getProcessName() == packageName) syncApplicationNightMode(this)
    }

    val graph: AppGraph by lazy { AppGraph(this) }
}
