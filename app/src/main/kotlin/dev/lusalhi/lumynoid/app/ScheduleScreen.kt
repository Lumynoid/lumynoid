package dev.lusalhi.lumynoid.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.TaskSchedule
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

@Composable
internal fun ScheduleScreen(
    schedules: List<ScheduledTask>,
    canScheduleExactAlarms: Boolean,
    providerConfigured: Boolean,
    onOpenProvider: () -> Unit,
    onCreateOnce: (prompt: String, triggerAtMillis: Long, zoneId: String, onResult: (ScheduleCreateResult?) -> Unit) -> Unit,
    onOpenConversation: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var prompt by rememberSaveable { mutableStateOf("") }
    var triggerAtMillis by rememberSaveable { mutableStateOf(defaultOnceTriggerMillis(System.currentTimeMillis())) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<ScheduleFormError?>(null) }

    // Returning from Settings with exact-alarm permission granted clears any earlier permission warning.
    LaunchedEffect(canScheduleExactAlarms) {
        if (canScheduleExactAlarms && error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
            error = null
        }
    }

    val zoneId = ZoneId.systemDefault().id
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
                triggerAtMillis = updated.toInstant().toEpochMilli()
                if (error == ScheduleFormError.INVALID_INPUT) error = null
            },
            selectedDateTime.year,
            selectedDateTime.monthValue - 1,
            selectedDateTime.dayOfMonth,
        ).show()
    }

    fun pickTime() {
        TimePickerDialog(
            context,
            { _, hourOfDay, minute ->
                val updated = selectedDateTime
                    .withHour(hourOfDay)
                    .withMinute(minute)
                    .withSecond(0)
                    .withNano(0)
                triggerAtMillis = updated.toInstant().toEpochMilli()
                if (error == ScheduleFormError.INVALID_INPUT) error = null
            },
            selectedDateTime.hour,
            selectedDateTime.minute,
            DateFormat.is24HourFormat(context),
        ).show()
    }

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

        if (!providerConfigured) {
            SetupBanner(onOpenProvider, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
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
                        stringResource(R.string.schedule_once_section),
                        style = MaterialTheme.typography.titleMedium,
                    )

                    if (!canScheduleExactAlarms || error == ScheduleFormError.EXACT_ALARM_REQUIRED) {
                        ExactAlarmPermissionCard(
                            onOpenSettings = { openExactAlarmSettings(context) },
                        )
                    }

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
                            stringResource(
                                R.string.schedule_run_at,
                                Formatters.formatDateTime(context, triggerAtMillis, zoneId),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = ::pickDate, enabled = !saving) {
                                Text(stringResource(R.string.schedule_pick_date))
                            }
                            OutlinedButton(onClick = ::pickTime, enabled = !saving) {
                                Text(stringResource(R.string.schedule_pick_time))
                            }
                        }
                    }

                    if (error == ScheduleFormError.INVALID_INPUT) {
                        Text(
                            stringResource(R.string.schedule_invalid_input),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Button(
                        onClick = {
                            if (saving) return@Button
                            saving = true
                            error = null
                            onCreateOnce(prompt, triggerAtMillis, zoneId) { result ->
                                saving = false
                                when (result) {
                                    is ScheduleCreateResult.Created -> {
                                        prompt = ""
                                        triggerAtMillis = defaultOnceTriggerMillis(System.currentTimeMillis())
                                        error = null
                                    }
                                    ScheduleCreateResult.InvalidInput -> {
                                        error = ScheduleFormError.INVALID_INPUT
                                    }
                                    ScheduleCreateResult.ExactAlarmPermissionRequired -> {
                                        error = ScheduleFormError.EXACT_ALARM_REQUIRED
                                    }
                                    ScheduleCreateResult.ProjectUnavailable -> {
                                        error = ScheduleFormError.INVALID_INPUT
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
                    ScheduledTaskRow(
                        task = task,
                        onOpen = { onOpenConversation(task.conversationId) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

private enum class ScheduleFormError { INVALID_INPUT, EXACT_ALARM_REQUIRED }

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
private fun ScheduledTaskRow(task: ScheduledTask, onOpen: () -> Unit) {
    val context = LocalContext.current
    val subtitle = when (val schedule = task.schedule) {
        is TaskSchedule.Once -> {
            val formatted = Formatters.formatDateTime(context, schedule.triggerAtMillis, schedule.zoneId)
            if (task.enabled) {
                stringResource(R.string.schedule_status_scheduled, formatted)
            } else {
                stringResource(R.string.schedule_status_completed, formatted)
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            task.prompt,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun defaultOnceTriggerMillis(nowMillis: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
    val base = now.plusMinutes(2).truncatedTo(ChronoUnit.MINUTES)
    val candidate = if (base.toInstant().toEpochMilli() > nowMillis) base else base.plusMinutes(1)
    return candidate.toInstant().toEpochMilli()
}

private fun openExactAlarmSettings(context: Context) {
    val packageUri = Uri.fromParts("package", context.packageName, null)
    val exactIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri)
    } else {
        null
    }
    val fallbackIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
    val opened = runCatching {
        if (exactIntent != null) {
            context.startActivity(exactIntent)
        } else {
            context.startActivity(fallbackIntent)
        }
    }.isSuccess || runCatching {
        context.startActivity(fallbackIntent)
    }.isSuccess
    if (!opened) {
        Toast.makeText(context, R.string.schedule_settings_unavailable, Toast.LENGTH_SHORT).show()
    }
}
