package dev.lusalhi.lumynoid.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleUpdateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.TaskSchedule
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

@Composable
internal fun ScheduleScreen(
    schedules: List<ScheduledTask>,
    projects: List<Project>,
    canScheduleExactAlarms: Boolean,
    providerConfigured: Boolean,
    onOpenProvider: () -> Unit,
    onOpenReliabilityGuide: () -> Unit,
    onCreateSchedule: (prompt: String, schedule: TaskSchedule, projectId: String?, onResult: (ScheduleCreateResult?) -> Unit) -> Unit,
    onUpdateSchedule: (id: String, prompt: String, schedule: TaskSchedule, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onToggleSchedule: (id: String, enabled: Boolean, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onDeleteSchedule: (id: String, onResult: (Boolean?) -> Unit) -> Unit,
    onOpenConversation: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val initialZone = remember { ZoneId.systemDefault() }
    val initialDefaultMillis = remember { defaultOnceTriggerMillis(System.currentTimeMillis(), initialZone) }
    val initialDateTime = remember(initialDefaultMillis, initialZone) {
        Instant.ofEpochMilli(initialDefaultMillis).atZone(initialZone)
    }

    val activeProjects = remember(projects) { activeScheduleProjects(projects) }
    val projectsById = remember(projects) { projects.associateBy { it.id } }

    var selectedKind by rememberSaveable { mutableStateOf(ScheduleKind.ONCE) }
    var prompt by rememberSaveable { mutableStateOf("") }
    var selectedProjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var triggerAtMillis by rememberSaveable { mutableLongStateOf(initialDefaultMillis) }
    var recurringHour by rememberSaveable { mutableIntStateOf(initialDateTime.hour) }
    var recurringMinute by rememberSaveable { mutableIntStateOf(initialDateTime.minute) }
    var weeklyDayMask by rememberSaveable { mutableIntStateOf(dayMaskOf(initialDateTime.dayOfWeek.toScheduleDayOfWeek())) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<ScheduleFormError?>(null) }
    var exactAlarmWarning by remember { mutableStateOf(false) }
    var togglingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeProjects) {
        if (selectedProjectId != null && activeProjects.none { it.id == selectedProjectId }) {
            selectedProjectId = null
        }
    }

    // Returning from Settings with exact-alarm permission granted clears any earlier permission warning.
    LaunchedEffect(canScheduleExactAlarms) {
        if (canScheduleExactAlarms) {
            exactAlarmWarning = false
            if (error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
                error = null
            }
        }
    }

    val zoneId = ZoneId.systemDefault().id

    BackHandler(onBack = onBack)

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.schedules_title),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
            )
            TextButton(onClick = onBack) { Text(stringResource(R.string.conversations_back)) }
        }

        TextButton(
            onClick = onOpenReliabilityGuide,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Text(stringResource(R.string.schedule_reliability_action))
        }

        if (!providerConfigured) {
            SetupBanner(onOpenProvider, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }

        LaunchedEffect(canScheduleExactAlarms) {
            if (canScheduleExactAlarms) exactAlarmWarning = false
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            item(key = "form") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.schedule_create_section),
                        style = MaterialTheme.typography.titleMedium,
                    )

                    if (!canScheduleExactAlarms || exactAlarmWarning || error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
                        ExactAlarmPermissionCard(
                            onOpenSettings = { openExactAlarmSettings(context) },
                        )
                    }

                    ScheduleKindChips(
                        selectedKind = selectedKind,
                        enabled = !saving,
                        onSelect = {
                            selectedKind = it
                            if (error == ScheduleFormError.INVALID_INPUT) error = null
                        },
                    )

                    OutlinedTextField(
                        value = prompt,
                        onValueChange = {
                            prompt = it
                            if (error == ScheduleFormError.INVALID_INPUT) error = null
                        },
                        label = { Text(stringResource(R.string.schedule_prompt_label)) },
                        placeholder = { Text(stringResource(R.string.schedule_prompt_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        enabled = !saving,
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.schedule_project_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedProjectId == null,
                                onClick = {
                                    selectedProjectId = null
                                    if (error == ScheduleFormError.PROJECT_UNAVAILABLE) error = null
                                },
                                enabled = !saving,
                                label = { Text(stringResource(R.string.schedule_target_none)) },
                            )
                            for (project in activeProjects) {
                                FilterChip(
                                    selected = selectedProjectId == project.id,
                                    onClick = {
                                        selectedProjectId = project.id
                                        if (error == ScheduleFormError.PROJECT_UNAVAILABLE) error = null
                                    },
                                    enabled = !saving,
                                    label = {
                                        Text(
                                            project.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    ScheduleTimingFields(
                        selectedKind = selectedKind,
                        triggerAtMillis = triggerAtMillis,
                        recurringHour = recurringHour,
                        recurringMinute = recurringMinute,
                        weeklyDayMask = weeklyDayMask,
                        zoneId = zoneId,
                        enabled = !saving,
                        onTriggerChange = {
                            triggerAtMillis = it
                            if (error == ScheduleFormError.INVALID_INPUT) error = null
                        },
                        onTimeChange = { hour, minute ->
                            recurringHour = hour
                            recurringMinute = minute
                            if (error == ScheduleFormError.INVALID_INPUT) error = null
                        },
                        onToggleDay = { day ->
                            weeklyDayMask = weeklyDayMask xor dayMaskOf(day)
                            if (error == ScheduleFormError.INVALID_INPUT) error = null
                        },
                    )

                    if (error == ScheduleFormError.INVALID_INPUT || error == ScheduleFormError.PROJECT_UNAVAILABLE) {
                        val messageRes = when (error) {
                            ScheduleFormError.PROJECT_UNAVAILABLE -> R.string.schedule_project_unavailable
                            else -> invalidInputMessageRes(selectedKind)
                        }
                        Text(
                            stringResource(messageRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Button(
                        onClick = {
                            if (saving) return@Button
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
                            onCreateSchedule(prompt, schedule, selectedProjectId) { result ->
                                saving = false
                                when (result) {
                                    is ScheduleCreateResult.Created -> {
                                        prompt = ""
                                        triggerAtMillis = defaultOnceTriggerMillis(System.currentTimeMillis())
                                        error = null
                                        if (result.pausedForPermission) {
                                            exactAlarmWarning = true
                                            Toast.makeText(
                                                context,
                                                R.string.schedule_saved_paused,
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                    ScheduleCreateResult.InvalidInput -> {
                                        error = ScheduleFormError.INVALID_INPUT
                                    }
                                    ScheduleCreateResult.ExactAlarmPermissionRequired -> {
                                        exactAlarmWarning = true
                                        error = ScheduleFormError.EXACT_ALARM_REQUIRED
                                    }
                                    ScheduleCreateResult.ProjectUnavailable -> {
                                        error = ScheduleFormError.PROJECT_UNAVAILABLE
                                    }
                                    null -> Unit
                                }
                            }
                        },
                        enabled = !saving,
                    ) {
                        Text(stringResource(R.string.schedule_save))
                    }
                }
                HorizontalDivider(Modifier.padding(top = 8.dp))
            }

            if (schedules.isEmpty()) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.schedules_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            } else {
                items(schedules, key = { it.id }) { task ->
                    val targetLabel = formatScheduleTargetLabel(
                        context = context,
                        target = resolveScheduleTarget(task.projectId, projectsById),
                    )
                    ScheduledTaskRow(
                        task = task,
                        targetLabel = targetLabel,
                        canScheduleExactAlarms = canScheduleExactAlarms,
                        toggling = task.id in togglingIds,
                        onOpen = { onOpenConversation(task.conversationId) },
                        onOpenExactAlarmSettings = { openExactAlarmSettings(context) },
                        onToggle = { checked ->
                            if (task.id in togglingIds) return@ScheduledTaskRow
                            togglingIds = togglingIds + task.id
                            onToggleSchedule(task.id, checked) { result ->
                                togglingIds = togglingIds - task.id
                                when (result) {
                                    is ScheduleUpdateResult.Updated -> {
                                        if (result.pausedForPermission) {
                                            exactAlarmWarning = true
                                            Toast.makeText(
                                                context,
                                                R.string.schedule_saved_paused,
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                    ScheduleUpdateResult.ExactAlarmPermissionRequired -> {
                                        exactAlarmWarning = true
                                        Toast.makeText(
                                            context,
                                            R.string.schedule_exact_alarm_needed_title,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                    ScheduleUpdateResult.InvalidInput -> {
                                        Toast.makeText(
                                            context,
                                            R.string.schedule_reenable_past_once,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                    ScheduleUpdateResult.NotFound -> {
                                        Toast.makeText(
                                            context,
                                            R.string.schedule_not_found,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                    null -> Unit
                                }
                            }
                        },
                        onEdit = { editingId = task.id },
                        onDelete = { deletingId = task.id },
                    )
                    HorizontalDivider()
                }
            }
        }
    }

    editingId?.let { id -> schedules.firstOrNull { it.id == id } }?.let { task ->
        val targetLabel = formatScheduleTargetLabel(
            context = context,
            target = resolveScheduleTarget(task.projectId, projectsById),
        )
        EditScheduleDialog(
            task = task,
            targetLabel = targetLabel,
            canScheduleExactAlarms = canScheduleExactAlarms,
            onSave = { updatedPrompt, updatedSchedule, onResult ->
                onUpdateSchedule(task.id, updatedPrompt, updatedSchedule) { result ->
                    if (result == ScheduleUpdateResult.ExactAlarmPermissionRequired) {
                        exactAlarmWarning = true
                    } else if (result is ScheduleUpdateResult.Updated && result.pausedForPermission) {
                        exactAlarmWarning = true
                        Toast.makeText(
                            context,
                            R.string.schedule_saved_paused,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    onResult(result)
                }
            },
            onDismiss = { editingId = null },
        )
    }

    deletingId?.let { id -> schedules.firstOrNull { it.id == id } }?.let { task ->
        DeleteScheduleDialog(
            onConfirm = { onResult ->
                onDeleteSchedule(task.id) { result ->
                    when (result) {
                        true -> {
                            onResult(null)
                            deletingId = null
                        }
                        false -> {
                            Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                            onResult(null)
                            deletingId = null
                        }
                        null -> onResult(R.string.schedule_delete_failed)
                    }
                }
            },
            onDismiss = { deletingId = null },
        )
    }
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

private enum class ScheduleKind { ONCE, DAILY, WEEKLY }

private enum class ScheduleFormError { INVALID_INPUT, EXACT_ALARM_REQUIRED, PROJECT_UNAVAILABLE }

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

@Composable
private fun ScheduleKindChips(
    selectedKind: ScheduleKind,
    enabled: Boolean,
    onSelect: (ScheduleKind) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = selectedKind == ScheduleKind.ONCE,
            onClick = { onSelect(ScheduleKind.ONCE) },
            enabled = enabled,
            label = { Text(stringResource(R.string.schedule_kind_once)) },
        )
        FilterChip(
            selected = selectedKind == ScheduleKind.DAILY,
            onClick = { onSelect(ScheduleKind.DAILY) },
            enabled = enabled,
            label = { Text(stringResource(R.string.schedule_kind_daily)) },
        )
        FilterChip(
            selected = selectedKind == ScheduleKind.WEEKLY,
            onClick = { onSelect(ScheduleKind.WEEKLY) },
            enabled = enabled,
            label = { Text(stringResource(R.string.schedule_kind_weekly)) },
        )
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
    val selectedDateTime = remember(triggerAtMillis, zoneId) {
        Instant.ofEpochMilli(triggerAtMillis).atZone(ZoneId.of(zoneId))
    }

    fun pickDate() {
        DatePickerDialog(
            context,
            { _, year, month, dayOfMonth ->
                val updated = selectedDateTime
                    .withYear(year)
                    .withMonth(month + 1)
                    .withDayOfMonth(dayOfMonth)
                    .withSecond(0)
                    .withNano(0)
                onTriggerChange(updated.toInstant().toEpochMilli())
            },
            selectedDateTime.year,
            selectedDateTime.monthValue - 1,
            selectedDateTime.dayOfMonth,
        ).show()
    }

    fun pickTime() {
        val currentHour = if (selectedKind == ScheduleKind.ONCE) selectedDateTime.hour else recurringHour
        val currentMinute = if (selectedKind == ScheduleKind.ONCE) selectedDateTime.minute else recurringMinute
        TimePickerDialog(
            context,
            { _, hourOfDay, minute ->
                if (selectedKind == ScheduleKind.ONCE) {
                    val updated = selectedDateTime
                        .withHour(hourOfDay)
                        .withMinute(minute)
                        .withSecond(0)
                        .withNano(0)
                    onTriggerChange(updated.toInstant().toEpochMilli())
                } else {
                    onTimeChange(hourOfDay, minute)
                }
            },
            currentHour,
            currentMinute,
            DateFormat.is24HourFormat(context),
        ).show()
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (selectedKind) {
            ScheduleKind.ONCE -> {
                Text(
                    stringResource(
                        R.string.schedule_run_at,
                        Formatters.formatDateTime(context, triggerAtMillis, zoneId),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = ::pickDate, enabled = enabled) {
                        Text(stringResource(R.string.schedule_pick_date))
                    }
                    OutlinedButton(onClick = ::pickTime, enabled = enabled) {
                        Text(stringResource(R.string.schedule_pick_time))
                    }
                }
            }
            ScheduleKind.DAILY -> {
                Text(
                    stringResource(
                        R.string.schedule_daily_at,
                        Formatters.formatTime(context, recurringHour, recurringMinute),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = ::pickTime, enabled = enabled) {
                    Text(stringResource(R.string.schedule_pick_time))
                }
            }
            ScheduleKind.WEEKLY -> {
                Text(
                    stringResource(
                        R.string.schedule_weekly_at,
                        Formatters.formatTime(context, recurringHour, recurringMinute),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = ::pickTime, enabled = enabled) {
                    Text(stringResource(R.string.schedule_pick_time))
                }
                Text(
                    stringResource(R.string.schedule_days_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (day in ScheduleDayOfWeek.entries) {
                        val selected = (weeklyDayMask and dayMaskOf(day)) != 0
                        FilterChip(
                            selected = selected,
                            onClick = { onToggleDay(day) },
                            enabled = enabled,
                            label = { Text(stringResource(dayShortLabelRes(day))) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExactAlarmPermissionCard(onOpenSettings: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.schedule_exact_alarm_needed_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                stringResource(R.string.schedule_exact_alarm_needed_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(onClick = onOpenSettings) {
                Text(stringResource(R.string.schedule_open_exact_alarm_settings))
            }
        }
    }
}

@Composable
private fun ScheduledTaskRow(
    task: ScheduledTask,
    targetLabel: String,
    canScheduleExactAlarms: Boolean,
    toggling: Boolean,
    onOpen: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val paused = isSchedulePaused(task, canScheduleExactAlarms)
    val subtitle = when (val schedule = task.schedule) {
        is TaskSchedule.Once -> {
            val next = task.nextFireAtMillis?.takeIf { task.enabled && !paused }
            when {
                paused -> {
                    val formatted = Formatters.formatDateTime(context, schedule.triggerAtMillis, schedule.zoneId)
                    stringResource(R.string.schedule_status_once_paused, formatted)
                }
                task.enabled -> {
                    val formatted = Formatters.formatDateTime(context, next ?: schedule.triggerAtMillis, schedule.zoneId)
                    stringResource(R.string.schedule_status_scheduled, formatted)
                }
                else -> {
                    val formatted = Formatters.formatDateTime(context, schedule.triggerAtMillis, schedule.zoneId)
                    stringResource(R.string.schedule_status_disabled, formatted)
                }
            }
        }
        is TaskSchedule.Daily -> {
            val time = Formatters.formatTime(context, schedule.hour, schedule.minute)
            val next = task.nextFireAtMillis?.takeIf { task.enabled && !paused }
            when {
                !task.enabled -> stringResource(R.string.schedule_status_daily_disabled, time)
                paused -> stringResource(R.string.schedule_status_daily_paused, time)
                next != null -> {
                    val nextFormatted = Formatters.formatDateTime(context, next, schedule.zoneId)
                    stringResource(R.string.schedule_status_daily_next, time, nextFormatted)
                }
                else -> stringResource(R.string.schedule_status_daily, time)
            }
        }
        is TaskSchedule.Weekly -> {
            val time = Formatters.formatTime(context, schedule.hour, schedule.minute)
            val daysLabel = ScheduleDayOfWeek.entries
                .filter { it in schedule.days }
                .joinToString(", ") { day -> context.getString(dayShortLabelRes(day)) }
            val next = task.nextFireAtMillis?.takeIf { task.enabled && !paused }
            when {
                !task.enabled -> stringResource(R.string.schedule_status_weekly_disabled, daysLabel, time)
                paused -> stringResource(R.string.schedule_status_weekly_paused, daysLabel, time)
                next != null -> {
                    val nextFormatted = Formatters.formatDateTime(context, next, schedule.zoneId)
                    stringResource(R.string.schedule_status_weekly_next, daysLabel, time, nextFormatted)
                }
                else -> stringResource(R.string.schedule_status_weekly, daysLabel, time)
            }
        }
    }
    val moreActionsCd = stringResource(R.string.schedule_more_actions, task.prompt)
    val toggleCd = stringResource(R.string.schedule_toggle_cd, task.prompt)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                task.prompt,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                targetLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (paused) {
                if (!canScheduleExactAlarms) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.schedule_paused_badge),
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = onOpenExactAlarmSettings) {
                            Text(stringResource(R.string.schedule_open_settings_short))
                        }
                    }
                } else {
                    Text(
                        stringResource(R.string.schedule_rearming_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Switch(
            checked = task.enabled,
            onCheckedChange = onToggle,
            enabled = !toggling,
            modifier = Modifier.semantics { contentDescription = toggleCd },
        )
        Box {
            TextButton(
                onClick = { menu = true },
                modifier = Modifier.semantics { contentDescription = moreActionsCd },
            ) {
                Text(stringResource(R.string.conversations_more))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.schedule_edit)) },
                    onClick = { menu = false; onEdit() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.schedule_delete)) },
                    onClick = { menu = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun EditScheduleDialog(
    task: ScheduledTask,
    targetLabel: String,
    canScheduleExactAlarms: Boolean,
    onSave: (prompt: String, schedule: TaskSchedule, onResult: (ScheduleUpdateResult?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val systemZone = remember { ZoneId.systemDefault() }
    val fallbackOnceMillis = remember(task.id) { defaultOnceTriggerMillis(System.currentTimeMillis(), systemZone) }
    val fallbackDateTime = remember(fallbackOnceMillis, systemZone) {
        Instant.ofEpochMilli(fallbackOnceMillis).atZone(systemZone)
    }
    val initialSchedule = task.schedule
    val initialKind = when (initialSchedule) {
        is TaskSchedule.Once -> ScheduleKind.ONCE
        is TaskSchedule.Daily -> ScheduleKind.DAILY
        is TaskSchedule.Weekly -> ScheduleKind.WEEKLY
    }
    val initialOnceDateTime = remember(task.id) {
        if (initialSchedule is TaskSchedule.Once) {
            Instant.ofEpochMilli(initialSchedule.triggerAtMillis).atZone(systemZone)
        } else {
            fallbackDateTime
        }
    }

    var selectedKind by remember(task.id) { mutableStateOf(initialKind) }
    var prompt by remember(task.id) { mutableStateOf(task.prompt) }
    var triggerAtMillis by remember(task.id) {
        mutableLongStateOf(
            if (initialSchedule is TaskSchedule.Once) initialSchedule.triggerAtMillis else fallbackOnceMillis,
        )
    }
    var recurringHour by remember(task.id) {
        mutableIntStateOf(
            when (initialSchedule) {
                is TaskSchedule.Once -> initialOnceDateTime.hour
                is TaskSchedule.Daily -> initialSchedule.hour
                is TaskSchedule.Weekly -> initialSchedule.hour
            },
        )
    }
    var recurringMinute by remember(task.id) {
        mutableIntStateOf(
            when (initialSchedule) {
                is TaskSchedule.Once -> initialOnceDateTime.minute
                is TaskSchedule.Daily -> initialSchedule.minute
                is TaskSchedule.Weekly -> initialSchedule.minute
            },
        )
    }
    var weeklyDayMask by remember(task.id) {
        mutableIntStateOf(
            when (initialSchedule) {
                is TaskSchedule.Weekly -> daysMaskOf(initialSchedule.days)
                else -> dayMaskOf(initialOnceDateTime.dayOfWeek.toScheduleDayOfWeek())
            },
        )
    }
    var saving by remember(task.id) { mutableStateOf(false) }
    var error by remember(task.id) { mutableStateOf<ScheduleFormError?>(null) }

    LaunchedEffect(canScheduleExactAlarms) {
        if (canScheduleExactAlarms && error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
            error = null
        }
    }

    val zoneId = ZoneId.systemDefault().id

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.schedule_edit_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        targetLabel,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        stringResource(R.string.schedule_edit_target_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
                    ExactAlarmPermissionCard(
                        onOpenSettings = { openExactAlarmSettings(context) },
                    )
                }

                ScheduleKindChips(
                    selectedKind = selectedKind,
                    enabled = !saving,
                    onSelect = {
                        selectedKind = it
                        if (error == ScheduleFormError.INVALID_INPUT) error = null
                    },
                )

                OutlinedTextField(
                    value = prompt,
                    onValueChange = {
                        prompt = it
                        if (error == ScheduleFormError.INVALID_INPUT) error = null
                    },
                    label = { Text(stringResource(R.string.schedule_prompt_label)) },
                    placeholder = { Text(stringResource(R.string.schedule_prompt_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 4,
                    enabled = !saving,
                )

                ScheduleTimingFields(
                    selectedKind = selectedKind,
                    triggerAtMillis = triggerAtMillis,
                    recurringHour = recurringHour,
                    recurringMinute = recurringMinute,
                    weeklyDayMask = weeklyDayMask,
                    zoneId = zoneId,
                    enabled = !saving,
                    onTriggerChange = {
                        triggerAtMillis = it
                        if (error == ScheduleFormError.INVALID_INPUT) error = null
                    },
                    onTimeChange = { hour, minute ->
                        recurringHour = hour
                        recurringMinute = minute
                        if (error == ScheduleFormError.INVALID_INPUT) error = null
                    },
                    onToggleDay = { day ->
                        weeklyDayMask = weeklyDayMask xor dayMaskOf(day)
                        if (error == ScheduleFormError.INVALID_INPUT) error = null
                    },
                )

                if (error == ScheduleFormError.INVALID_INPUT) {
                    Text(
                        stringResource(invalidInputMessageRes(selectedKind)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (saving) return@Button
                    saving = true
                    error = null
                    val updatedSchedule = buildTaskSchedule(
                        kind = selectedKind,
                        triggerAtMillis = triggerAtMillis,
                        hour = recurringHour,
                        minute = recurringMinute,
                        weeklyDayMask = weeklyDayMask,
                        zoneId = zoneId,
                    )
                    onSave(prompt, updatedSchedule) { result ->
                        saving = false
                        when (result) {
                            is ScheduleUpdateResult.Updated -> onDismiss()
                            ScheduleUpdateResult.InvalidInput -> error = ScheduleFormError.INVALID_INPUT
                            ScheduleUpdateResult.ExactAlarmPermissionRequired ->
                                error = ScheduleFormError.EXACT_ALARM_REQUIRED
                            ScheduleUpdateResult.NotFound -> {
                                Toast.makeText(context, R.string.schedule_not_found, Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                            null -> Unit
                        }
                    }
                },
                enabled = !saving,
            ) {
                Text(stringResource(R.string.schedule_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(stringResource(R.string.conversation_cancel))
            }
        },
    )
}

@Composable
private fun DeleteScheduleDialog(
    onConfirm: (onResult: (errorRes: Int?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var deleting by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text(stringResource(R.string.schedule_delete_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.schedule_delete_body))
                errorRes?.let { res ->
                    Text(
                        stringResource(res),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (deleting) return@Button
                    deleting = true
                    errorRes = null
                    onConfirm { failureRes ->
                        deleting = false
                        errorRes = failureRes
                    }
                },
                enabled = !deleting,
            ) {
                Text(stringResource(R.string.schedule_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !deleting) {
                Text(stringResource(R.string.conversation_cancel))
            }
        },
    )
}

internal fun defaultOnceTriggerMillis(nowMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
    val base = now.plusMinutes(2).truncatedTo(ChronoUnit.MINUTES)
    val candidate = if (base.toInstant().toEpochMilli() > nowMillis) base else base.plusMinutes(1)
    return candidate.toInstant().toEpochMilli()
}
