package dev.lusalhi.lumynoid.app

import android.content.Context
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleRun
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.isPaused
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale

/** The form is open for a new task when it holds this value, for an existing one when it holds its id. */
private const val NEW_TASK = "\u0000new"

@Composable
internal fun ScheduleScreen(
    schedules: List<ScheduledTask>,
    /** The last ended run of each schedule, by schedule ID; a schedule that has none is not in it. */
    lastRuns: Map<String, ScheduleRun>,
    projects: List<Project>,
    canScheduleExactAlarms: Boolean,
    providerConfigured: Boolean,
    setupStepsDone: Int,
    onOpenProvider: () -> Unit,
    onOpenReliabilityGuide: () -> Unit,
    onCreateSchedule: (
        prompt: String, schedule: TaskSchedule, projectId: String?, allowShell: Boolean, onResult: (ScheduleCreateResult?) -> Unit,
    ) -> Unit,
    /** A null `allowShell` keeps the stored permission. */
    onUpdateSchedule: (
        id: String, prompt: String, schedule: TaskSchedule, allowShell: Boolean?, onResult: (ScheduleUpdateResult?) -> Unit,
    ) -> Unit,
    onToggleSchedule: (id: String, enabled: Boolean, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onSetAllowShell: (id: String, allowShell: Boolean, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onDeleteSchedule: (id: String, onResult: (Boolean?) -> Unit) -> Unit,
    onOpenConversation: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var form by rememberSaveable { mutableStateOf<String?>(null) }
    AnimatedPages(form, depth = { if (it == null) 0 else 1 }) { openForm ->
        val task = schedules.firstOrNull { it.id == openForm }
        when {
            openForm == null -> ScheduleList(
                schedules = schedules,
                lastRuns = lastRuns,
                projects = projects,
                canScheduleExactAlarms = canScheduleExactAlarms,
                providerConfigured = providerConfigured,
                setupStepsDone = setupStepsDone,
                onOpenProvider = onOpenProvider,
                onOpenReliabilityGuide = onOpenReliabilityGuide,
                onNew = { form = NEW_TASK },
                onEdit = { form = it },
                onToggleSchedule = onToggleSchedule,
                onSetAllowShell = onSetAllowShell,
                onDeleteSchedule = onDeleteSchedule,
                onOpenConversation = onOpenConversation,
                onBack = onBack,
            )
            // Deleted elsewhere while the form was open: nothing is left to edit.
            task == null && openForm != NEW_TASK -> LaunchedEffect(openForm) { form = null }
            else -> ScheduleFormScreen(
                task = task,
                projects = projects,
                onSave = { prompt, schedule, projectId, allowShell, onResult ->
                    if (task == null) {
                        onCreateSchedule(prompt, schedule, projectId, allowShell == true) { result ->
                            if (result is ScheduleCreateResult.Created && result.pausedForPermission) {
                                Toast.makeText(context, R.string.schedule_saved_paused, Toast.LENGTH_LONG).show()
                            }
                            onResult(result.toFormOutcome())
                        }
                    } else {
                        onUpdateSchedule(task.id, prompt, schedule, allowShell) { result ->
                            when (result) {
                                is ScheduleUpdateResult.Updated -> if (result.pausedForPermission) {
                                    Toast.makeText(context, R.string.schedule_saved_paused, Toast.LENGTH_LONG).show()
                                }
                                ScheduleUpdateResult.NotFound ->
                                    Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                                else -> Unit
                            }
                            onResult(result.toFormOutcome())
                        }
                    }
                },
                onClose = { form = null },
            )
        }
    }
}

/** What the form does after a save: stay open with an error, or close. */
private enum class FormOutcome { CLOSE, INVALID_INPUT, PROJECT_UNAVAILABLE, KEEP_OPEN }

private fun ScheduleCreateResult?.toFormOutcome(): FormOutcome = when (this) {
    is ScheduleCreateResult.Created -> FormOutcome.CLOSE
    ScheduleCreateResult.InvalidInput -> FormOutcome.INVALID_INPUT
    ScheduleCreateResult.ProjectUnavailable -> FormOutcome.PROJECT_UNAVAILABLE
    null -> FormOutcome.KEEP_OPEN
}

private fun ScheduleUpdateResult?.toFormOutcome(): FormOutcome = when (this) {
    is ScheduleUpdateResult.Updated, ScheduleUpdateResult.NotFound -> FormOutcome.CLOSE
    ScheduleUpdateResult.InvalidInput -> FormOutcome.INVALID_INPUT
    null -> FormOutcome.KEEP_OPEN
}

@Composable
private fun ScheduleList(
    schedules: List<ScheduledTask>,
    lastRuns: Map<String, ScheduleRun>,
    projects: List<Project>,
    canScheduleExactAlarms: Boolean,
    providerConfigured: Boolean,
    setupStepsDone: Int,
    onOpenProvider: () -> Unit,
    onOpenReliabilityGuide: () -> Unit,
    onNew: () -> Unit,
    onEdit: (String) -> Unit,
    onToggleSchedule: (id: String, enabled: Boolean, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onSetAllowShell: (id: String, allowShell: Boolean, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onDeleteSchedule: (id: String, onResult: (Boolean?) -> Unit) -> Unit,
    onOpenConversation: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LumynoidTheme.colors
    val projectsById = remember(projects) { projects.associateBy { it.id } }
    var togglingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var actionsId by remember { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    var shellChange by remember { mutableStateOf<ShellChange?>(null) }
    val stepsLeft = phoneStepsLeft(setupStepsDone)

    BackHandler(onBack = onBack)

    Box(Modifier.fillMaxSize().background(colors.bg)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            LumynoidScreenHeader(
                title = stringResource(R.string.schedules_title),
                backDescription = stringResource(R.string.conversations_back),
                onBack = onBack,
            )
            if (!providerConfigured) {
                SetupBanner(onOpenProvider, Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp))
            }
            if (stepsLeft > 0) {
                BannerCard(
                    icon = R.drawable.ic_lucide_triangle_alert,
                    title = stringResource(R.string.schedule_setup_banner_title),
                    body = pluralStringResource(R.plurals.schedule_setup_steps_left, stepsLeft, stepsLeft, SETUP_STEP_COUNT),
                    onClick = onOpenReliabilityGuide,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 96.dp),
            ) {
                if (schedules.isEmpty()) {
                    item(key = "empty") {
                        AnimatedRow {
                            Text(
                                stringResource(R.string.schedules_empty),
                                Modifier.padding(vertical = 12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.text3,
                            )
                        }
                    }
                }
                items(schedules, key = { it.id }) { task ->
                    AnimatedRow {
                        ScheduledTaskRow(
                            task = task,
                            lastRun = lastRuns[task.id],
                            targetLabel = when (val target = resolveScheduleTarget(task.projectId, projectsById)) {
                                ScheduleTargetDisplay.None -> null
                                else -> formatScheduleTargetLabel(context, target)
                            },
                            canScheduleExactAlarms = canScheduleExactAlarms,
                            toggling = task.id in togglingIds,
                            onOpen = { onOpenConversation(task.conversationId) },
                            onActions = { actionsId = task.id },
                            onToggle = { checked ->
                                if (task.id in togglingIds) return@ScheduledTaskRow
                                togglingIds = togglingIds + task.id
                                onToggleSchedule(task.id, checked) { result ->
                                    togglingIds = togglingIds - task.id
                                    when (result) {
                                        is ScheduleUpdateResult.Updated -> if (result.pausedForPermission) {
                                            Toast.makeText(context, R.string.schedule_saved_paused, Toast.LENGTH_LONG).show()
                                        }
                                        ScheduleUpdateResult.InvalidInput ->
                                            Toast.makeText(context, R.string.schedule_reenable_past_once, Toast.LENGTH_LONG).show()
                                        ScheduleUpdateResult.NotFound ->
                                            Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                                        null -> Unit
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        LumynoidFab(
            stringResource(R.string.schedule_new_task), onNew,
            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(20.dp),
        )
    }

    actionsId?.let { id -> schedules.firstOrNull { it.id == id } }?.let { task ->
        LumynoidBottomSheet(onDismiss = { actionsId = null }) {
            Column(Modifier.padding(bottom = 16.dp)) {
                SheetAction(
                    R.drawable.ic_lucide_pencil, stringResource(R.string.schedule_edit), null, colors.text, true,
                ) { actionsId = null; onEdit(task.id) }
                SheetAction(
                    R.drawable.ic_lucide_square_terminal,
                    stringResource(if (task.allowShell) R.string.schedule_shell_ask_action else R.string.schedule_shell_label),
                    null, colors.text, true,
                ) { actionsId = null; shellChange = ShellChange(task.id, allow = !task.allowShell) }
                SheetAction(
                    R.drawable.ic_lucide_trash_2, stringResource(R.string.schedule_delete), null, colors.error, true,
                ) { actionsId = null; deletingId = task.id }
            }
        }
    }

    deletingId?.let { id -> schedules.firstOrNull { it.id == id } }?.let { task ->
        var deleting by remember(task.id) { mutableStateOf(false) }
        var errorRes by remember(task.id) { mutableStateOf<Int?>(null) }
        ConfirmSheet(
            title = stringResource(R.string.schedule_delete_title),
            body = stringResource(R.string.schedule_delete_body),
            confirm = stringResource(R.string.schedule_delete),
            canConfirm = true,
            error = errorRes?.let { stringResource(it) },
            busy = deleting,
            confirmCloses = false,
            onConfirm = {
                if (deleting) return@ConfirmSheet
                deleting = true
                errorRes = null
                onDeleteSchedule(task.id) { result ->
                    deleting = false
                    when (result) {
                        true -> deletingId = null
                        false -> {
                            Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                            deletingId = null
                        }
                        null -> errorRes = R.string.schedule_delete_failed
                    }
                }
            },
            onDismiss = { deletingId = null },
        )
    }

    shellChange?.let { change ->
        var saving by remember(change) { mutableStateOf(false) }
        var failed by remember(change) { mutableStateOf(false) }
        ShellPermissionSheet(
            allow = change.allow,
            error = if (failed) stringResource(R.string.schedule_shell_failed) else null,
            busy = saving,
            confirmCloses = false,
            onConfirm = {
                if (saving) return@ShellPermissionSheet
                saving = true
                failed = false
                onSetAllowShell(change.scheduleId, change.allow) { result ->
                    saving = false
                    when (result) {
                        is ScheduleUpdateResult.Updated -> shellChange = null
                        ScheduleUpdateResult.NotFound -> {
                            Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                            shellChange = null
                        }
                        ScheduleUpdateResult.InvalidInput, null -> failed = true
                    }
                }
            },
            onDismiss = { shellChange = null },
        )
    }
}

/** The shell permission the user asked to change in the list; nothing is saved before the sheet is confirmed. */
private data class ShellChange(val scheduleId: String, val allow: Boolean)

/** Says what the change means and saves nothing itself (AD-34). */
@Composable
private fun ShellPermissionSheet(
    allow: Boolean,
    error: String? = null,
    busy: Boolean = false,
    confirmCloses: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) = ConfirmSheet(
    title = stringResource(if (allow) R.string.schedule_shell_allow_title else R.string.schedule_shell_ask_title),
    body = stringResource(if (allow) R.string.schedule_shell_allow_body else R.string.schedule_shell_ask_body),
    confirm = stringResource(if (allow) R.string.schedule_shell_allow_confirm else R.string.schedule_shell_ask_confirm),
    canConfirm = true,
    error = error,
    busy = busy,
    confirmCloses = confirmCloses,
    icon = R.drawable.ic_lucide_square_terminal,
    onConfirm = onConfirm,
    onDismiss = onDismiss,
)

/**
 * The shell permission switch of the form. [stored] is what the schedule has now and [chosen] what the user settled on in this form,
 * null while untouched. Turning it on counts only once confirmed; until then [confirming] is true and the switch stays off.
 */
internal data class ShellPermissionChoice(val stored: Boolean, val chosen: Boolean? = null, val confirming: Boolean = false) {
    val shown: Boolean get() = chosen ?: stored

    /** What a save writes; null keeps what is stored, so an untouched form never brings back a permission that was taken away. */
    val toSave: Boolean? get() = chosen

    fun switched(on: Boolean) = if (on) copy(confirming = true) else copy(chosen = false, confirming = false)
    fun confirmed() = if (confirming) copy(chosen = true, confirming = false) else this
    fun dismissed() = copy(confirming = false)
}

internal sealed interface ScheduleTargetDisplay {
    data object None : ScheduleTargetDisplay
    data class ProjectName(val name: String) : ScheduleTargetDisplay
    data object Unavailable : ScheduleTargetDisplay
}

internal fun activeScheduleProjects(projects: List<Project>): List<Project> =
    projects.filter { !it.deleting }

internal fun resolveScheduleTarget(projectId: String?, projectsById: Map<String, Project>): ScheduleTargetDisplay {
    if (projectId == null) return ScheduleTargetDisplay.None
    val project = projectsById[projectId] ?: return ScheduleTargetDisplay.Unavailable
    return if (project.deleting) ScheduleTargetDisplay.Unavailable else ScheduleTargetDisplay.ProjectName(project.name)
}

private fun formatScheduleTargetLabel(context: Context, target: ScheduleTargetDisplay): String = when (target) {
    ScheduleTargetDisplay.None -> context.getString(R.string.schedule_target_none)
    is ScheduleTargetDisplay.ProjectName -> context.getString(R.string.schedule_target_project, target.name)
    ScheduleTargetDisplay.Unavailable -> context.getString(R.string.schedule_target_unavailable)
}

/** How many of the checkable phone setup steps are still missing. */
internal fun phoneStepsLeft(done: Int, total: Int = SETUP_STEP_COUNT): Int = (total - done).coerceIn(0, total)

/** The small line under a scheduled task: when it runs next, or why it does not. */
internal sealed interface ScheduleMeta {
    data class Next(val atMillis: Long) : ScheduleMeta
    data object RunsOnce : ScheduleMeta

    /** Switched off by the user. */
    data object Paused : ScheduleMeta

    /** Switched on but waiting for the Alarms & reminders permission. */
    data object PausedForPermission : ScheduleMeta

    /** Switched on and allowed, but not armed yet. */
    data object Rearming : ScheduleMeta

    data object Unknown : ScheduleMeta
}

internal fun scheduleMeta(task: ScheduledTask, canScheduleExactAlarms: Boolean): ScheduleMeta = when {
    !task.enabled -> ScheduleMeta.Paused
    task.isPaused(canScheduleExactAlarms) ->
        if (canScheduleExactAlarms) ScheduleMeta.Rearming else ScheduleMeta.PausedForPermission
    task.schedule is TaskSchedule.Once -> ScheduleMeta.RunsOnce
    else -> task.nextFireAtMillis?.let(ScheduleMeta::Next) ?: ScheduleMeta.Unknown
}

/** A paused task is shown dimmed. */
internal fun ScheduleMeta.dimmed(): Boolean = this == ScheduleMeta.Paused || this == ScheduleMeta.PausedForPermission

@Composable
private fun scheduleWhenText(schedule: TaskSchedule): String {
    val context = LocalContext.current
    return when (schedule) {
        is TaskSchedule.Once -> stringResource(
            R.string.schedule_when_once,
            Formatters.formatDateTime(context, schedule.triggerAtMillis, schedule.zoneId),
        )
        is TaskSchedule.Daily -> stringResource(
            R.string.schedule_when_daily, Formatters.formatTime(context, schedule.hour, schedule.minute),
        )
        is TaskSchedule.Weekly -> stringResource(
            R.string.schedule_when_weekly,
            ScheduleDayOfWeek.entries.filter { it in schedule.days }.joinToString(", ") { context.getString(dayShortLabelRes(it)) },
            Formatters.formatTime(context, schedule.hour, schedule.minute),
        )
    }
}

@Composable
private fun ScheduleMeta.text(zoneId: String): String? = when (this) {
    is ScheduleMeta.Next -> stringResource(
        R.string.schedule_meta_next, Formatters.formatDateTime(LocalContext.current, atMillis, zoneId),
    )
    ScheduleMeta.RunsOnce -> stringResource(R.string.schedule_meta_runs_once)
    ScheduleMeta.Paused -> stringResource(R.string.schedule_meta_paused)
    ScheduleMeta.PausedForPermission -> stringResource(R.string.schedule_paused_badge)
    ScheduleMeta.Rearming -> stringResource(R.string.schedule_rearming_badge)
    ScheduleMeta.Unknown -> null
}

private val TaskSchedule.zone: String
    get() = when (this) {
        is TaskSchedule.Once -> zoneId
        is TaskSchedule.Daily -> zoneId
        is TaskSchedule.Weekly -> zoneId
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ScheduledTaskRow(
    task: ScheduledTask,
    lastRun: ScheduleRun?,
    targetLabel: String?,
    canScheduleExactAlarms: Boolean,
    toggling: Boolean,
    onOpen: () -> Unit,
    onActions: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LumynoidTheme.colors
    val meta = scheduleMeta(task, canScheduleExactAlarms)
    val shellLabel = if (task.allowShell) stringResource(R.string.schedule_meta_shell) else null
    val metaText = listOfNotNull(meta.text(task.schedule.zone), targetLabel, shellLabel).joinToString(" · ")
    Column {
        Column(
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.schedule_more_actions, task.prompt),
                    onClick = onOpen,
                    onLongClick = onActions,
                )
                .padding(vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        task.prompt,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = if (meta.dimmed()) colors.text3 else colors.text,
                    )
                    Text(scheduleWhenText(task.schedule), style = LumynoidTheme.mono, color = colors.text2)
                }
                LumynoidSwitch(
                    checked = task.enabled,
                    onCheckedChange = onToggle,
                    enabled = !toggling,
                    contentDescription = stringResource(R.string.schedule_toggle_cd, task.prompt),
                )
            }
            if (metaText.isNotEmpty()) {
                Text(
                    metaText,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                    color = colors.text3,
                )
            }
            if (lastRun != null) LastRun(lastRun, task.schedule.zone)
        }
        HorizontalDivider(color = colors.border)
    }
}

/** The last result of the task: always shown, because the agent's report can be wrong and a silent run posts nothing (AD-34). */
@Composable
private fun LastRun(run: ScheduleRun, zoneId: String) {
    val colors = LumynoidTheme.colors
    val view = remember(run) { scheduleRunView(run) }
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp)
    val facts = listOfNotNull(
        stringResource(R.string.schedule_run_last, Formatters.formatDateTime(LocalContext.current, run.endedAt, zoneId)),
        stringResource(view.outcome),
        stringResource(view.notification),
        view.commandsWithoutCard.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.schedule_run_commands, it, it) },
    )
    Text(facts.joinToString(" · "), style = style, color = colors.text3)
    val body = when (val body = view.body) {
        is ScheduleResultBody.Preview -> body.text
        is ScheduleResultBody.Resource -> stringResource(body.resId)
    }
    Text(body, style = style, color = colors.text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

private enum class ScheduleKind { ONCE, DAILY, WEEKLY }

private enum class ScheduleFormError { INVALID_INPUT, PROJECT_UNAVAILABLE }

private fun invalidInputMessageRes(kind: ScheduleKind): Int = when (kind) {
    ScheduleKind.ONCE -> R.string.schedule_invalid_input
    ScheduleKind.DAILY -> R.string.schedule_invalid_daily_input
    ScheduleKind.WEEKLY -> R.string.schedule_invalid_weekly_input
}

private fun buildTaskSchedule(
    kind: ScheduleKind,
    triggerAtMillis: Long,
    hour: Int,
    minute: Int,
    weeklyDayMask: Int,
    zoneId: String,
): TaskSchedule = when (kind) {
    ScheduleKind.ONCE -> TaskSchedule.Once(triggerAtMillis, zoneId)
    ScheduleKind.DAILY -> TaskSchedule.Daily(hour, minute, zoneId)
    ScheduleKind.WEEKLY -> TaskSchedule.Weekly(
        days = daysFromMask(weeklyDayMask),
        hour = hour,
        minute = minute,
        zoneId = zoneId,
    )
}

private fun dayMaskOf(day: ScheduleDayOfWeek): Int = 1 shl day.ordinal

private fun daysMaskOf(days: Set<ScheduleDayOfWeek>): Int =
    days.fold(0) { acc, day -> acc or dayMaskOf(day) }

private fun daysFromMask(mask: Int): Set<ScheduleDayOfWeek> =
    ScheduleDayOfWeek.entries.filterTo(LinkedHashSet()) { (mask and dayMaskOf(it)) != 0 }

private fun DayOfWeek.toScheduleDayOfWeek(): ScheduleDayOfWeek = when (this) {
    DayOfWeek.MONDAY -> ScheduleDayOfWeek.MONDAY
    DayOfWeek.TUESDAY -> ScheduleDayOfWeek.TUESDAY
    DayOfWeek.WEDNESDAY -> ScheduleDayOfWeek.WEDNESDAY
    DayOfWeek.THURSDAY -> ScheduleDayOfWeek.THURSDAY
    DayOfWeek.FRIDAY -> ScheduleDayOfWeek.FRIDAY
    DayOfWeek.SATURDAY -> ScheduleDayOfWeek.SATURDAY
    DayOfWeek.SUNDAY -> ScheduleDayOfWeek.SUNDAY
}

internal fun dayShortLabelRes(day: ScheduleDayOfWeek): Int = when (day) {
    ScheduleDayOfWeek.MONDAY -> R.string.schedule_day_mon
    ScheduleDayOfWeek.TUESDAY -> R.string.schedule_day_tue
    ScheduleDayOfWeek.WEDNESDAY -> R.string.schedule_day_wed
    ScheduleDayOfWeek.THURSDAY -> R.string.schedule_day_thu
    ScheduleDayOfWeek.FRIDAY -> R.string.schedule_day_fri
    ScheduleDayOfWeek.SATURDAY -> R.string.schedule_day_sat
    ScheduleDayOfWeek.SUNDAY -> R.string.schedule_day_sun
}

/**
 * The full-screen form for a new task ([task] null) or an edit. An edit keeps its project: the row is read-only.
 * Back and the close button leave the form, never the Schedules screen; both wait while a save runs.
 */
@Composable
private fun ScheduleFormScreen(
    task: ScheduledTask?,
    projects: List<Project>,
    onSave: (
        prompt: String, schedule: TaskSchedule, projectId: String?, allowShell: Boolean?, onResult: (FormOutcome) -> Unit,
    ) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LumynoidTheme.colors
    val key = task?.id ?: NEW_TASK
    val formZone = remember(key) { scheduleFormZone(task, ZoneId.systemDefault()) }
    val initial = remember(key) { initialFormValues(task, formZone) }
    val activeProjects = remember(projects) { activeScheduleProjects(projects) }
    val projectsById = remember(projects) { projects.associateBy { it.id } }

    var selectedKind by rememberSaveable(key) { mutableStateOf(initial.kind) }
    var prompt by rememberSaveable(key) { mutableStateOf(task?.prompt.orEmpty()) }
    var selectedProjectId by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var triggerAtMillis by rememberSaveable(key) { mutableLongStateOf(initial.triggerAtMillis) }
    var recurringHour by rememberSaveable(key) { mutableIntStateOf(initial.hour) }
    var recurringMinute by rememberSaveable(key) { mutableIntStateOf(initial.minute) }
    var weeklyDayMask by rememberSaveable(key) { mutableIntStateOf(initial.dayMask) }
    var saving by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<ScheduleFormError?>(null) }
    var pickingProject by remember(key) { mutableStateOf(false) }
    var chosenShell by rememberSaveable(key) { mutableStateOf<Boolean?>(null) }
    var confirmingShell by remember(key) { mutableStateOf(false) }
    val shell = ShellPermissionChoice(task?.allowShell == true, chosenShell, confirmingShell)
    fun setShell(next: ShellPermissionChoice) {
        chosenShell = next.chosen
        confirmingShell = next.confirming
    }

    if (task == null) {
        LaunchedEffect(activeProjects) {
            if (selectedProjectId != null && activeProjects.none { it.id == selectedProjectId }) selectedProjectId = null
        }
    }

    val zoneId = formZone.id
    BackHandler { if (!saving) onClose() }

    fun clearInputError() {
        if (error == ScheduleFormError.INVALID_INPUT) error = null
    }

    Column(
        Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                LumynoidIconButton(
                    R.drawable.ic_lucide_x, stringResource(R.string.conversation_cancel), onClose,
                    modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp, enabled = !saving,
                )
            }
            Text(
                stringResource(if (task == null) R.string.schedule_new_title else R.string.schedule_edit_title),
                Modifier.padding(top = 8.dp, bottom = 16.dp),
                style = MaterialTheme.typography.headlineMedium,
                color = colors.text,
            )
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            OnboardingField(
                label = stringResource(R.string.schedule_prompt_label),
                value = prompt,
                onValueChange = { prompt = it; clearInputError() },
                placeholder = stringResource(R.string.schedule_prompt_hint),
                enabled = !saving,
                minLines = 3,
                maxLines = 6,
                shape = LumynoidShapes.card,
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormLabel(stringResource(R.string.schedule_repeat_label))
                LumynoidSegmented(
                    options = ScheduleKind.entries,
                    selected = selectedKind,
                    label = { stringResource(it.labelRes()) },
                    onSelect = { selectedKind = it; clearInputError() },
                    enabled = !saving,
                )
            }
            ScheduleTimingFields(
                selectedKind = selectedKind,
                triggerAtMillis = triggerAtMillis,
                recurringHour = recurringHour,
                recurringMinute = recurringMinute,
                weeklyDayMask = weeklyDayMask,
                zoneId = zoneId,
                enabled = !saving,
                onTriggerChange = { triggerAtMillis = it; clearInputError() },
                onTimeChange = { hour, minute ->
                    recurringHour = hour
                    recurringMinute = minute
                    clearInputError()
                },
                onToggleDay = { day ->
                    weeklyDayMask = weeklyDayMask xor dayMaskOf(day)
                    clearInputError()
                },
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FormLabel(stringResource(R.string.schedule_project_label))
                if (task == null) {
                    val name = selectedProjectId?.let { id -> activeProjects.firstOrNull { it.id == id }?.name }
                    ProjectRow(name ?: stringResource(R.string.schedule_target_none), enabled = !saving) { pickingProject = true }
                } else {
                    val target = resolveScheduleTarget(task.projectId, projectsById)
                    ProjectRow(
                        when (target) {
                            is ScheduleTargetDisplay.ProjectName -> target.name
                            else -> formatScheduleTargetLabel(context, target)
                        },
                        enabled = false,
                        onClick = null,
                    )
                    Text(stringResource(R.string.schedule_edit_target_note), style = MaterialTheme.typography.bodySmall, color = colors.text3)
                }
            }
            ShellPermissionRow(shell.shown, enabled = !saving) { on -> setShell(shell.switched(on)) }
            if (error != null) {
                Text(
                    stringResource(
                        if (error == ScheduleFormError.PROJECT_UNAVAILABLE) R.string.schedule_project_unavailable
                        else invalidInputMessageRes(selectedKind),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                InfoLine(R.drawable.ic_lucide_message_square, stringResource(R.string.schedule_info_conversation))
                InfoLine(R.drawable.ic_lucide_bell, stringResource(R.string.schedule_info_notification))
            }
            Spacer(Modifier.height(4.dp))
        }
        PrimaryButton(
            text = stringResource(R.string.schedule_save),
            onClick = {
                if (saving) return@PrimaryButton
                saving = true
                error = null
                val schedule = buildTaskSchedule(
                    kind = selectedKind,
                    triggerAtMillis = triggerAtMillis,
                    hour = recurringHour,
                    minute = recurringMinute,
                    weeklyDayMask = weeklyDayMask,
                    zoneId = zoneId,
                )
                onSave(prompt, schedule, selectedProjectId, shell.toSave) { outcome ->
                    saving = false
                    when (outcome) {
                        FormOutcome.CLOSE -> onClose()
                        FormOutcome.INVALID_INPUT -> error = ScheduleFormError.INVALID_INPUT
                        FormOutcome.PROJECT_UNAVAILABLE -> error = ScheduleFormError.PROJECT_UNAVAILABLE
                        FormOutcome.KEEP_OPEN -> Unit
                    }
                }
            },
            enabled = !saving,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp).height(52.dp),
        )
    }

    if (shell.confirming) {
        ShellPermissionSheet(
            allow = true,
            onConfirm = { setShell(shell.confirmed()) },
            onDismiss = { setShell(shell.dismissed()) },
        )
    }

    if (pickingProject) {
        LumynoidBottomSheet(onDismiss = { pickingProject = false }) {
            Column(Modifier.padding(bottom = 16.dp)) {
                GroupLabel(stringResource(R.string.schedule_project_label), Modifier.padding(vertical = 8.dp))
                ProjectChoice(stringResource(R.string.schedule_target_none), selected = selectedProjectId == null) {
                    selectedProjectId = null
                    if (error == ScheduleFormError.PROJECT_UNAVAILABLE) error = null
                    pickingProject = false
                }
                for (project in activeProjects) {
                    ProjectChoice(project.name, selected = selectedProjectId == project.id) {
                        selectedProjectId = project.id
                        if (error == ScheduleFormError.PROJECT_UNAVAILABLE) error = null
                        pickingProject = false
                    }
                }
            }
        }
    }
}

/** The zone a form works in: a new task uses the device zone, an edit keeps the zone its schedule was stored in. */
internal fun scheduleFormZone(task: ScheduledTask?, system: ZoneId): ZoneId {
    val stored = task?.schedule?.zone ?: return system
    return runCatching { ZoneId.of(stored) }.getOrDefault(system)
}

private class FormValues(val kind: ScheduleKind, val triggerAtMillis: Long, val hour: Int, val minute: Int, val dayMask: Int)

private fun initialFormValues(task: ScheduledTask?, zone: ZoneId): FormValues {
    val fallbackMillis = defaultOnceTriggerMillis(System.currentTimeMillis(), zone)
    val schedule = task?.schedule
    val onceMillis = (schedule as? TaskSchedule.Once)?.triggerAtMillis ?: fallbackMillis
    val onceDateTime = Instant.ofEpochMilli(onceMillis).atZone(zone)
    return when (schedule) {
        null, is TaskSchedule.Once -> FormValues(
            ScheduleKind.ONCE, onceMillis, onceDateTime.hour, onceDateTime.minute,
            dayMaskOf(onceDateTime.dayOfWeek.toScheduleDayOfWeek()),
        )
        is TaskSchedule.Daily -> FormValues(
            ScheduleKind.DAILY, onceMillis, schedule.hour, schedule.minute,
            dayMaskOf(onceDateTime.dayOfWeek.toScheduleDayOfWeek()),
        )
        is TaskSchedule.Weekly -> FormValues(
            ScheduleKind.WEEKLY, onceMillis, schedule.hour, schedule.minute, daysMaskOf(schedule.days),
        )
    }
}

private fun ScheduleKind.labelRes(): Int = when (this) {
    ScheduleKind.ONCE -> R.string.schedule_kind_once
    ScheduleKind.DAILY -> R.string.schedule_kind_daily
    ScheduleKind.WEEKLY -> R.string.schedule_kind_weekly
}

@Composable
private fun FormLabel(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = LumynoidTheme.colors.text2)
}

/** The switch "Run commands without asking" with what it means; the whole row toggles it. */
@Composable
private fun ShellPermissionRow(checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = onCheckedChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.schedule_shell_label),
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.text else colors.text3,
            )
            Text(stringResource(R.string.schedule_shell_help), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        }
        // The row carries the toggle semantics and focus; the pill only draws it.
        Box(Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false }) {
            LumynoidSwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        }
    }
}

/** The project of the task: a bordered row that opens the project sheet, or plain text on an edit. */
@Composable
private fun ProjectRow(name: String, enabled: Boolean, onClick: (() -> Unit)?) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(LumynoidShapes.card)
            .border(1.dp, colors.borderStrong, LumynoidShapes.card)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_folder, contentDescription = null, size = 18.dp, tint = colors.text)
        Text(
            name, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            color = if (onClick != null && enabled) colors.text else colors.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onClick != null) {
            LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 18.dp, tint = colors.text3)
        }
    }
}

@Composable
private fun ProjectChoice(name: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val close = LocalCloseSheet.current
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { close(onClick) }.padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_folder, contentDescription = null, size = 20.dp, tint = colors.text)
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = colors.text, maxLines = 2)
        if (selected) LucideIcon(R.drawable.ic_lucide_check, contentDescription = stringResource(R.string.schedule_selected), size = 18.dp, tint = colors.signal)
    }
}

@Composable
private fun ScheduleTimingFields(
    selectedKind: ScheduleKind,
    triggerAtMillis: Long,
    recurringHour: Int,
    recurringMinute: Int,
    weeklyDayMask: Int,
    zoneId: String,
    enabled: Boolean,
    onTriggerChange: (Long) -> Unit,
    onTimeChange: (Int, Int) -> Unit,
    onToggleDay: (ScheduleDayOfWeek) -> Unit,
) {
    val context = LocalContext.current
    val zone = remember(zoneId) { ZoneId.of(zoneId) }
    val selectedDateTime = remember(triggerAtMillis, zone) { Instant.ofEpochMilli(triggerAtMillis).atZone(zone) }

    var showDatePicker by rememberSaveable { mutableStateOf(false) }
    var showTimePicker by rememberSaveable { mutableStateOf(false) }
    val is24Hour = DateFormat.is24HourFormat(context)

    // The form can turn read-only (saving) while a picker is open; the picker goes with it.
    if (showDatePicker && enabled) {
        ScheduleDatePickerDialog(
            initialUtcMillis = datePickerSeedMillis(triggerAtMillis, zone),
            onDismiss = { showDatePicker = false },
            onConfirm = { picked ->
                showDatePicker = false
                onTriggerChange(triggerWithPickedDate(triggerAtMillis, zone, picked))
            },
        )
    }
    if (showTimePicker && enabled) {
        val onceKind = selectedKind == ScheduleKind.ONCE
        ScheduleTimePickerDialog(
            initialHour = if (onceKind) selectedDateTime.hour else recurringHour,
            initialMinute = if (onceKind) selectedDateTime.minute else recurringMinute,
            is24Hour = is24Hour,
            onDismiss = { showTimePicker = false },
            onConfirm = { hour, minute ->
                showTimePicker = false
                if (onceKind) {
                    onTriggerChange(triggerWithPickedTime(triggerAtMillis, zone, hour, minute))
                } else {
                    onTimeChange(hour, minute)
                }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        when (selectedKind) {
            ScheduleKind.ONCE -> {
                val date = remember(selectedDateTime) {
                    Formatters.formatDate(selectedDateTime.toLocalDate())
                }
                PickerField(
                    label = stringResource(R.string.schedule_date_label),
                    icon = R.drawable.ic_lucide_calendar_clock,
                    value = date,
                    onClick = { showDatePicker = true },
                    enabled = enabled,
                )
                PickerField(
                    label = stringResource(R.string.schedule_at_label),
                    icon = R.drawable.ic_lucide_clock,
                    value = Formatters.formatTime(context, selectedDateTime.hour, selectedDateTime.minute),
                    onClick = { showTimePicker = true },
                    trailingText = zoneId,
                    enabled = enabled,
                )
            }
            ScheduleKind.DAILY -> PickerField(
                label = stringResource(R.string.schedule_at_label),
                icon = R.drawable.ic_lucide_clock,
                value = Formatters.formatTime(context, recurringHour, recurringMinute),
                onClick = { showTimePicker = true },
                trailingText = zoneId,
                enabled = enabled,
            )
            ScheduleKind.WEEKLY -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FormLabel(stringResource(R.string.schedule_days_label))
                    WeekdayCircles(weeklyDayMask, enabled, onToggleDay)
                }
                PickerField(
                    label = stringResource(R.string.schedule_at_label),
                    icon = R.drawable.ic_lucide_clock,
                    value = Formatters.formatTime(context, recurringHour, recurringMinute),
                    onClick = { showTimePicker = true },
                    trailingText = zoneId,
                    enabled = enabled,
                )
            }
        }
    }
}

/** Seven day circles, 40 dp at most: signal fill when chosen, a border otherwise. They shrink to fit a narrow phone. */
@Composable
private fun WeekdayCircles(mask: Int, enabled: Boolean, onToggle: (ScheduleDayOfWeek) -> Unit) {
    val colors = LumynoidTheme.colors
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 6.dp
        val size = min(40.dp, (maxWidth - gap * 6) / 7)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (day in ScheduleDayOfWeek.entries) {
                val selected = (mask and dayMaskOf(day)) != 0
                Box(
                    Modifier
                        .size(size)
                        .clip(CircleShape)
                        .background(if (selected) colors.signal else colors.bg)
                        .then(if (selected) Modifier else Modifier.border(1.dp, colors.borderStrong, CircleShape))
                        .toggleable(value = selected, enabled = enabled, role = Role.Checkbox) { onToggle(day) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(dayShortLabelRes(day)),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                        color = if (selected) colors.onSignal else colors.text,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

internal fun defaultOnceTriggerMillis(nowMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
    val base = now.plusMinutes(2).truncatedTo(ChronoUnit.MINUTES)
    val candidate = if (base.toInstant().toEpochMilli() > nowMillis) base else base.plusMinutes(1)
    return candidate.toInstant().toEpochMilli()
}

/** The tapped day of the M3 date picker. It reports that day as UTC midnight, so read it as a date and never as an instant in the schedule zone. */
internal fun pickedLocalDate(utcMidnightMillis: Long): LocalDate =
    Instant.ofEpochMilli(utcMidnightMillis).atZone(ZoneOffset.UTC).toLocalDate()

/** The value that makes the M3 date picker open on the schedule's local day. */
internal fun datePickerSeedMillis(triggerAtMillis: Long, zoneId: ZoneId): Long =
    Instant.ofEpochMilli(triggerAtMillis).atZone(zoneId).toLocalDate()
        .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

/** The trigger moved to the picked day, keeping its local time of day (seconds and nanos zeroed). */
internal fun triggerWithPickedDate(triggerAtMillis: Long, zoneId: ZoneId, pickedUtcMidnightMillis: Long): Long {
    val time = Instant.ofEpochMilli(triggerAtMillis).atZone(zoneId).toLocalTime().withSecond(0).withNano(0)
    return atLocal(LocalDateTime.of(pickedLocalDate(pickedUtcMidnightMillis), time), zoneId, triggerAtMillis)
}

/** The trigger moved to [hour]:[minute] on its own local day, seconds and nanos zeroed. */
internal fun triggerWithPickedTime(triggerAtMillis: Long, zoneId: ZoneId, hour: Int, minute: Int): Long {
    val date = Instant.ofEpochMilli(triggerAtMillis).atZone(zoneId).toLocalDate()
    return atLocal(LocalDateTime.of(date, LocalTime.of(hour, minute)), zoneId, triggerAtMillis)
}

/** [local] in [zoneId] as millis. In a daylight-saving overlap it keeps the offset the old trigger had, so confirming an unchanged value changes nothing. */
private fun atLocal(local: LocalDateTime, zoneId: ZoneId, oldTriggerMillis: Long): Long {
    val oldOffset = zoneId.rules.getOffset(Instant.ofEpochMilli(oldTriggerMillis))
    return ZonedDateTime.ofLocal(local, zoneId, oldOffset).toInstant().toEpochMilli()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScheduleDatePickerDialog(initialUtcMillis: Long, onDismiss: () -> Unit, onConfirm: (Long) -> Unit) {
    val colors = LumynoidTheme.colors
    val state = rememberDatePickerState(initialSelectedDateMillis = initialUtcMillis)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextAction(
                stringResource(R.string.schedule_picker_ok),
                onClick = { state.selectedDateMillis?.let(onConfirm) },
                color = colors.signalText,
                enabled = state.selectedDateMillis != null,
            )
        },
        dismissButton = { TextAction(stringResource(R.string.conversation_cancel), onDismiss, color = colors.text2) },
        colors = DatePickerDefaults.colors(containerColor = colors.bg),
    ) {
        DatePicker(
            state = state,
            modifier = Modifier.verticalScroll(rememberScrollState()),
            title = {
                Text(
                    stringResource(R.string.schedule_picker_date_title),
                    Modifier.padding(start = 24.dp, end = 12.dp, top = 16.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.text2,
                )
            },
            colors = DatePickerDefaults.colors(
                containerColor = colors.bg,
                titleContentColor = colors.text2,
                headlineContentColor = colors.text,
                weekdayContentColor = colors.text3,
                subheadContentColor = colors.text2,
                navigationContentColor = colors.text,
                yearContentColor = colors.text,
                disabledYearContentColor = colors.text3,
                currentYearContentColor = colors.signalText,
                selectedYearContentColor = colors.onSignal,
                disabledSelectedYearContentColor = colors.text3,
                selectedYearContainerColor = colors.signal,
                disabledSelectedYearContainerColor = colors.fillStrong,
                dayContentColor = colors.text,
                disabledDayContentColor = colors.text3,
                selectedDayContentColor = colors.onSignal,
                disabledSelectedDayContentColor = colors.text3,
                selectedDayContainerColor = colors.signal,
                disabledSelectedDayContainerColor = colors.fillStrong,
                todayContentColor = colors.signalText,
                todayDateBorderColor = colors.signal,
                dividerColor = colors.border,
            ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScheduleTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    is24Hour: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit,
) {
    val colors = LumynoidTheme.colors
    val state = rememberTimePickerState(initialHour = initialHour, initialMinute = initialMinute, is24Hour = is24Hour)
    var typing by rememberSaveable { mutableStateOf(false) }
    val pickerColors = TimePickerDefaults.colors(
        clockDialColor = colors.fill,
        clockDialSelectedContentColor = colors.onSignal,
        clockDialUnselectedContentColor = colors.text,
        selectorColor = colors.signal,
        containerColor = colors.bg,
        periodSelectorBorderColor = colors.borderStrong,
        periodSelectorSelectedContainerColor = colors.signal,
        periodSelectorUnselectedContainerColor = Color.Transparent,
        periodSelectorSelectedContentColor = colors.onSignal,
        periodSelectorUnselectedContentColor = colors.text2,
        timeSelectorSelectedContainerColor = colors.signal,
        timeSelectorUnselectedContainerColor = colors.fill,
        timeSelectorSelectedContentColor = colors.onSignal,
        timeSelectorUnselectedContentColor = colors.text,
    )
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // As wide as the picker, not the screen: with the platform width off, a full-width row would stretch the card edge to edge.
        Surface(Modifier.padding(16.dp), shape = LumynoidShapes.card, color = colors.bg, contentColor = colors.text) {
            Column(Modifier.width(IntrinsicSize.Max).verticalScroll(rememberScrollState()).padding(24.dp)) {
                Text(
                    stringResource(R.string.schedule_picker_time_title),
                    Modifier.padding(bottom = 20.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.text2,
                )
                if (typing) TimeInput(state = state, colors = pickerColors) else TimePicker(state = state, colors = pickerColors)
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    LumynoidIconButton(
                        icon = if (typing) R.drawable.ic_lucide_clock else R.drawable.ic_lucide_keyboard,
                        contentDescription = stringResource(
                            if (typing) R.string.schedule_picker_switch_to_dial else R.string.schedule_picker_switch_to_keyboard,
                        ),
                        onClick = { typing = !typing },
                    )
                    Spacer(Modifier.weight(1f))
                    TextAction(stringResource(R.string.conversation_cancel), onDismiss, color = colors.text2)
                    TextAction(
                        stringResource(R.string.schedule_picker_ok),
                        onClick = { onConfirm(state.hour, state.minute) },
                        color = colors.signalText,
                    )
                }
            }
        }
    }
}
