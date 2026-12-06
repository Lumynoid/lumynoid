package dev.lusalhi.lumynoid.app

import android.content.Context
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.parseToolArguments
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId
import java.util.Locale

@StringRes
internal fun toolTitle(description: UiText): Int = when (description.key) {
    "shell_read_file" -> R.string.tool_read_file
    "shell_create_file" -> R.string.tool_create_file
    "shell_replace_file" -> R.string.tool_replace_file
    "shell_npm_install" -> R.string.tool_npm_install
    "shell_run_script" -> R.string.tool_run_script
    "runtime_setup" -> R.string.tool_runtime_setup
    "runtime_probe" -> R.string.tool_runtime_probe
    "glibc_setup" -> R.string.tool_glibc_setup
    "package_plan" -> R.string.tool_package_plan
    "package_install" -> R.string.tool_package_install
    "package_run" -> R.string.tool_package_run
    ScheduleToolProvider.CARD_CREATE -> R.string.tool_schedule_create
    ScheduleToolProvider.CARD_LIST -> R.string.tool_schedule_list
    ScheduleToolProvider.CARD_UPDATE -> R.string.tool_schedule_update
    ScheduleToolProvider.CARD_DELETE -> R.string.tool_schedule_delete
    "web_search" -> R.string.tool_web_search
    "web_read" -> R.string.tool_web_read
    "skill_install" -> R.string.tool_skill_install
    "skill_run" -> R.string.tool_skill_run
    "skill_account_pair" -> R.string.tool_skill_account_pair
    "skill_account_read" -> R.string.tool_skill_account_read
    "skill_financial_preview" -> R.string.tool_skill_financial_preview
    "skill_financial_execute" -> R.string.tool_skill_financial_execute
    else -> R.string.tool_unknown
}

internal data class ScheduleCardSummary(
    val prompt: String?,
    val timing: String?,
    val scheduleId: String?,
    val enabled: Boolean?,
)

internal fun isScheduleCard(description: UiText): Boolean =
    description.key in SCHEDULE_SUMMARY_KEYS

internal fun formatScheduleTiming(
    description: UiText,
    is24Hour: Boolean,
    locale: Locale,
    defaultZone: ZoneId = ZoneId.systemDefault(),
    dayLabel: (ScheduleDayOfWeek) -> String,
    formatOnce: (String) -> String,
    formatDaily: (String) -> String,
    formatWeekly: (days: String, time: String) -> String,
): String? {
    val kind = description.args[ScheduleToolProvider.UI_KIND]?.content ?: return null
    val explicitZoneId = description.args[ScheduleToolProvider.UI_ZONE_ID]?.content?.takeIf { it.isNotBlank() }
    val base = when (kind) {
        "once" -> {
            val triggerAtMillis = description.args[ScheduleToolProvider.UI_TRIGGER_AT_MILLIS]?.content?.toLongOrNull() ?: return null
            val formatted = Formatters.formatDateTime(triggerAtMillis, explicitZoneId, is24Hour, locale, defaultZone)
            formatOnce(formatted)
        }
        "daily" -> {
            val hour = description.args[ScheduleToolProvider.UI_HOUR]?.content?.toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = description.args[ScheduleToolProvider.UI_MINUTE]?.content?.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            formatDaily(Formatters.formatTime(hour, minute, is24Hour, locale))
        }
        "weekly" -> {
            val hour = description.args[ScheduleToolProvider.UI_HOUR]?.content?.toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = description.args[ScheduleToolProvider.UI_MINUTE]?.content?.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val days = parseScheduleDays(description.args[ScheduleToolProvider.UI_DAYS]?.content.orEmpty())
            if (days.isEmpty()) return null
            val daysLabel = days.joinToString(", ", transform = dayLabel)
            formatWeekly(daysLabel, Formatters.formatTime(hour, minute, is24Hour, locale))
        }
        else -> return null
    }
    return if (explicitZoneId != null) "$base ($explicitZoneId)" else base
}

internal fun scheduleCardSummary(
    description: UiText,
    is24Hour: Boolean,
    locale: Locale,
    defaultZone: ZoneId = ZoneId.systemDefault(),
    dayLabel: (ScheduleDayOfWeek) -> String,
    formatOnce: (String) -> String,
    formatDaily: (String) -> String,
    formatWeekly: (days: String, time: String) -> String,
): ScheduleCardSummary? {
    if (!isScheduleCard(description)) return null
    val prompt = description.args[ScheduleToolProvider.UI_PROMPT]?.content?.takeIf { it.isNotEmpty() }
    val timing = formatScheduleTiming(
        description = description,
        is24Hour = is24Hour,
        locale = locale,
        defaultZone = defaultZone,
        dayLabel = dayLabel,
        formatOnce = formatOnce,
        formatDaily = formatDaily,
        formatWeekly = formatWeekly,
    )
    val scheduleId = description.args[ScheduleToolProvider.UI_SCHEDULE_ID]?.content?.takeIf { it.isNotEmpty() }
    val enabled = description.args[ScheduleToolProvider.UI_ENABLED]?.let { primitive ->
        if (!primitive.isString) {
            when (primitive.content) {
                "true" -> true
                "false" -> false
                else -> null
            }
        } else {
            null
        }
    }
    if (prompt == null && timing == null && scheduleId == null && enabled == null) return null
    return ScheduleCardSummary(prompt = prompt, timing = timing, scheduleId = scheduleId, enabled = enabled)
}

internal fun scheduleCardSummary(context: Context, description: UiText): ScheduleCardSummary? =
    scheduleCardSummary(
        description = description,
        is24Hour = DateFormat.is24HourFormat(context),
        locale = Locale.getDefault(),
        defaultZone = ZoneId.systemDefault(),
        dayLabel = { day -> context.getString(dayShortLabelRes(day)) },
        formatOnce = { formatted -> context.getString(R.string.tool_schedule_timing_once, formatted) },
        formatDaily = { time -> context.getString(R.string.schedule_status_daily, time) },
        formatWeekly = { days, time -> context.getString(R.string.schedule_status_weekly, days, time) },
    )

internal fun scheduleEntrySummary(summary: ScheduleCardSummary): String? =
    listOfNotNull(summary.timing, summary.prompt ?: summary.scheduleId)
        .joinToString(" · ")
        .ifEmpty { null }

private fun parseScheduleDays(raw: String): List<ScheduleDayOfWeek> {
    if (raw.isBlank()) return emptyList()
    val set = raw.split(',').mapNotNullTo(HashSet()) { token ->
        ScheduleDayOfWeek.fromWireName(token.trim())
    }
    return ScheduleDayOfWeek.entries.filter { it in set }
}

internal fun ScheduleCardSummary.excludedCallFieldKeys(): Set<String> = buildSet {
    if (scheduleId != null) add(ScheduleToolProvider.UI_SCHEDULE_ID)
    if (prompt != null) add(ScheduleToolProvider.UI_PROMPT)
    if (enabled != null) add(ScheduleToolProvider.UI_ENABLED)
    if (timing != null) {
        add(ScheduleToolProvider.UI_KIND)
        add(ScheduleToolProvider.UI_TRIGGER_AT_MILLIS)
        add(ScheduleToolProvider.UI_HOUR)
        add(ScheduleToolProvider.UI_MINUTE)
        add(ScheduleToolProvider.UI_DAYS)
        add(ScheduleToolProvider.UI_ZONE_ID)
    }
}

@Composable
internal fun ScheduleSummaryBlock(summary: ScheduleCardSummary, selectablePrompt: Boolean = true) {
    summary.scheduleId?.let { ToolField(R.string.tool_field_schedule_id, it) }
    summary.timing?.let { ToolField(R.string.tool_field_schedule_timing, it) }
    summary.enabled?.let { enabled ->
        ToolField(
            R.string.tool_field_schedule_enabled,
            stringResource(if (enabled) R.string.tool_schedule_status_enabled else R.string.tool_schedule_status_disabled),
        )
    }
    summary.prompt?.let { fullPrompt ->
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.tool_field_schedule_prompt), style = MaterialTheme.typography.labelMedium)
            if (selectablePrompt) {
                SelectionContainer {
                    Text(fullPrompt, style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Text(fullPrompt, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun ActivityCard(row: ChatRow.Activity, conversationId: String?, onOpenArtifact: (ArtifactIdentity) -> Unit) {
    val outcome = row.outcome
    val description = row.call.description
    val context = LocalContext.current
    val scheduleSummary = scheduleCardSummary(context, description)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(toolTitle(description)), style = MaterialTheme.typography.titleMedium)
            if (scheduleSummary != null) ScheduleSummaryBlock(scheduleSummary)
            if (outcome == null) {
                Text(stringResource(R.string.tool_no_result), style = MaterialTheme.typography.bodySmall)
            } else {
                outcome.target?.let { ToolField(R.string.tool_field_target, it) }
                outcome.exitCode?.let { ToolField(R.string.tool_field_exit_code, it.toString()) }
                if (conversationId != null) {
                    val artifacts = remember(row, conversationId) { row.artifactIdentities(conversationId) }
                    for (artifact in artifacts) PreviewCard(artifact, onOpenArtifact)
                }
                if (row.call.call.name == "shell_run_script" && outcome.artifacts.isEmpty()) {
                    Text(stringResource(R.string.tool_no_artifact), style = MaterialTheme.typography.bodySmall)
                }
            }
            ToolDetails {
                CallFields(description, exclude = scheduleSummary?.excludedCallFieldKeys().orEmpty())
                if (outcome != null) {
                    for (source in outcome.sourceUrls) ToolField(R.string.tool_field_source, source)
                    if (outcome.output.isNotEmpty()) {
                        val preview = remember(outcome.output) { outcome.output.take(OUTPUT_PREVIEW_LENGTH) }
                        ToolText(R.string.tool_field_output, preview)
                        if (preview.length < outcome.output.length) {
                            Text(stringResource(R.string.tool_output_preview), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ApprovalCard(row: ChatRow.Approval, elapsedDeadline: Long?, onDecision: (ApprovalDecision) -> Unit) {
    var now by remember(elapsedDeadline) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LifecycleResumeEffect(elapsedDeadline) {
        now = SystemClock.elapsedRealtime()
        onPauseOrDispose {}
    }
    LaunchedEffect(elapsedDeadline) {
        if (elapsedDeadline != null) {
            delay((elapsedDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            now = SystemClock.elapsedRealtime()
        }
    }
    val pending = row.canDecide(elapsedDeadline, now)
    val approval = row.event.approval
    val description = approval.call.description
    val context = LocalContext.current
    val scheduleSummary = scheduleCardSummary(context, description)
    val summaryFields = when {
        scheduleSummary != null -> scheduleSummary.excludedCallFieldKeys()
        description.key == "skill_install" || description.key == "skill_account_pair" -> SKILL_GRANT_SUMMARY_FIELDS
        description.key == "package_plan" || description.key == "package_install" -> PACKAGE_SUMMARY_FIELDS
        description.key == "package_run" -> PACKAGE_RUN_SUMMARY_FIELDS
        else -> APPROVAL_SUMMARY_FIELDS
    }
    val label = row.resolution?.approvalLabelRes() ?: when {
        pending -> R.string.approval_required
        !row.closed && elapsedDeadline != null -> R.string.approval_expired
        else -> R.string.approval_inactive
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(toolTitle(description)), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
            if (scheduleSummary != null) {
                ScheduleSummaryBlock(scheduleSummary)
            } else {
                for (key in summaryFields) description.args[key]?.let { CallField(key, it) }
            }
            ToolDetails {
                val riskLabel = when (approval.risk) {
                    RiskAssessment.DESTRUCTIVE ->
                        if (description.key == "package_run") R.string.tool_risk_package_run else R.string.tool_risk_destructive
                    RiskAssessment.EGRESS -> if (description.key == "skill_run") R.string.tool_risk_skill_run else R.string.tool_risk_egress
                    RiskAssessment.FINANCIAL -> R.string.tool_risk_financial
                    RiskAssessment.PERSISTENT -> R.string.tool_risk_persistent
                    else -> R.string.tool_unknown
                }
                ToolField(R.string.tool_field_risk, stringResource(riskLabel))
                CallFields(description, exclude = summaryFields)
                if (approval.call.call.name == "shell_replace_file") {
                    val proposed = remember(approval.call.call.argsJson) {
                        (parseToolArguments(approval.call.call.argsJson)?.get("content") as? JsonPrimitive)?.content
                    }
                    if (proposed != null) ToolText(R.string.tool_field_new_content, proposed)
                }
            }
            if (pending) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = { onDecision(ApprovalDecision.DENY) }) { Text(stringResource(R.string.approval_deny)) }
                    Button(onClick = { onDecision(ApprovalDecision.APPROVE) }) { Text(stringResource(R.string.approval_approve)) }
                }
            }
        }
    }
}

@Composable
private fun ToolDetails(content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(if (expanded) R.string.tool_hide_details else R.string.tool_show_details))
    }
    if (expanded) content()
}

@Composable
internal fun CallFields(description: UiText, exclude: Set<String> = emptySet()) {
    for ((key, value) in description.args) {
        if (key in exclude) continue
        CallField(key, value)
    }
}

@Composable
private fun CallField(key: String, value: JsonPrimitive) {
    val label = fieldLabel(key)
    val text = when (key) {
        "skillInternet" -> stringResource(if (value.content == "true") R.string.tool_skill_public_internet else R.string.tool_skill_offline)
        "skillOfflineCommands" -> if (value.content == "[]") stringResource(R.string.tool_skill_no_offline_commands) else value.content
        "source" -> when (value.content) {
            SkillArtifact.BUNDLED_SOURCE -> stringResource(R.string.tool_skill_source_bundled)
            SkillArtifact.LOCAL_SOURCE -> stringResource(R.string.tool_skill_source_local)
            else -> value.content
        }
        else -> value.content
    }
    when {
        key == "skillAccountReads" || (key == "skillOfflineCommands" && value.content != "[]") -> ToolText(label, text)
        key == "source" && value.content.startsWith("https://") -> ToolText(label, text, maxHeight = 112.dp)
        key == "packages" || key == "dependencies" -> ToolText(label, text, maxHeight = 112.dp)
        key == "arguments" || key == "stdin" -> ToolText(label, text, maxHeight = 160.dp)
        label == 0 -> LabeledValue(key, text)
        else -> ToolField(label, text)
    }
}

@Composable
internal fun ToolField(@StringRes label: Int, value: String) = LabeledValue(stringResource(label), value)

@Composable
private fun LabeledValue(label: String, value: String) {
    Text(stringResource(R.string.tool_field_value, label, value), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ToolText(@StringRes label: Int, value: String, maxHeight: Dp = 240.dp) {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    SelectionContainer(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@StringRes
internal fun ApprovalResolution.approvalLabelRes(): Int = when (this) {
    ApprovalResolution.APPROVED -> R.string.approval_approved
    ApprovalResolution.DENIED -> R.string.approval_denied
    ApprovalResolution.EXPIRED -> R.string.approval_expired
    ApprovalResolution.CANCELLED -> R.string.approval_cancelled
}

@StringRes
internal fun fieldLabel(key: String): Int = when (key) {
    "path" -> R.string.tool_field_path
    "input" -> R.string.tool_field_input
    "output" -> R.string.tool_field_destination
    "package" -> R.string.tool_field_package
    "script" -> R.string.tool_field_script
    "operation" -> R.string.tool_field_operation
    "expectedSha256" -> R.string.tool_field_expected_hash
    "version" -> R.string.tool_field_version
    "packages" -> R.string.tool_field_packages
    "dependencies" -> R.string.tool_field_dependencies
    "environment" -> R.string.tool_field_environment
    "project" -> R.string.tool_field_project
    "plan" -> R.string.tool_field_plan_digest
    "program" -> R.string.tool_field_program
    "arguments" -> R.string.tool_field_arguments
    "stdin" -> R.string.tool_field_stdin
    "directory" -> R.string.tool_field_directory
    "timeout" -> R.string.tool_field_timeout
    "skill" -> R.string.tool_field_skill
    "skillVersion" -> R.string.tool_field_skill_version
    "skillSha256" -> R.string.tool_field_skill_hash
    "skillArchiveSha256" -> R.string.tool_field_skill_archive_hash
    "skillInput" -> R.string.tool_field_skill_input
    "skillInputSha256" -> R.string.tool_field_skill_input_hash
    "skillCommand" -> R.string.tool_field_skill_command
    "skillEntrypoint" -> R.string.tool_field_skill_entrypoint
    "skillInternet" -> R.string.tool_field_skill_internet
    "skillOfflineCommands" -> R.string.tool_field_skill_offline_commands
    "skillSourceDocument" -> R.string.tool_field_skill_source_document
    "skillAccountReads" -> R.string.tool_field_skill_account_reads
    "financialAsset" -> R.string.tool_field_financial_asset
    "financialAmount" -> R.string.tool_field_financial_amount
    "financialDestination" -> R.string.tool_field_financial_destination
    "financialNetwork" -> R.string.tool_field_financial_network
    "sizeBytes" -> R.string.tool_field_size_bytes
    "source" -> R.string.tool_field_source
    "query" -> R.string.tool_field_query
    "destination" -> R.string.tool_field_search_destination
    "url" -> R.string.tool_field_url
    ScheduleToolProvider.UI_PROMPT -> R.string.tool_field_schedule_prompt
    ScheduleToolProvider.UI_KIND -> R.string.tool_field_schedule_kind
    ScheduleToolProvider.UI_TRIGGER_AT_MILLIS -> R.string.tool_field_schedule_run_at
    ScheduleToolProvider.UI_HOUR -> R.string.tool_field_schedule_hour
    ScheduleToolProvider.UI_MINUTE -> R.string.tool_field_schedule_minute
    ScheduleToolProvider.UI_DAYS -> R.string.tool_field_schedule_days
    ScheduleToolProvider.UI_ZONE_ID -> R.string.tool_field_schedule_zone
    ScheduleToolProvider.UI_SCHEDULE_ID -> R.string.tool_field_schedule_id
    ScheduleToolProvider.UI_ENABLED -> R.string.tool_field_schedule_enabled
    else -> 0
}

private val SCHEDULE_SUMMARY_KEYS = setOf(
    ScheduleToolProvider.CARD_CREATE,
    ScheduleToolProvider.CARD_UPDATE,
    ScheduleToolProvider.CARD_DELETE,
)
private val APPROVAL_SUMMARY_FIELDS =
    setOf("path", "version", "source", "sizeBytes", "query", "destination", "url", "skill", "skillVersion",
        "package", "skillEntrypoint", "skillCommand", "skillInput", "skillInternet",
        "financialAsset", "financialAmount", "financialDestination", "financialNetwork")
private val SKILL_GRANT_SUMMARY_FIELDS = APPROVAL_SUMMARY_FIELDS +
    setOf("skillSourceDocument", "skillArchiveSha256", "skillSha256", "skillOfflineCommands", "skillAccountReads")
/** Package cards show what is installed, from where, into which environment and project on the card face; the digest is a detail. */
private val PACKAGE_SUMMARY_FIELDS = setOf("packages", "dependencies", "source", "sizeBytes", "environment", "project")
/** A program run shows everything it will do on the card face: program, each argument, stdin, working folder and time limit. */
private val PACKAGE_RUN_SUMMARY_FIELDS = setOf("program", "arguments", "stdin", "directory", "timeout", "project")
private const val OUTPUT_PREVIEW_LENGTH = 4_096
