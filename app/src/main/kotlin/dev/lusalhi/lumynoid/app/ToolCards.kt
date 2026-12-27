package dev.lusalhi.lumynoid.app

import android.content.Context
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.app.connector.CONNECTOR_NAME_FIELD
import dev.lusalhi.lumynoid.app.connector.CONNECTOR_TITLE_FIELD
import dev.lusalhi.lumynoid.app.connector.CONNECTOR_TOOL_FIELD
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.CONNECTOR_CALL
import dev.lusalhi.lumynoid.core.CONNECTOR_TOOLS
import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.PermissionSource
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.SHELL_RULE_KEY
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ToolOutputLimits
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.parseToolArguments
import dev.lusalhi.lumynoid.core.ruleKeyOf
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_INSTALL_WORKSPACE
import dev.lusalhi.lumynoid.userland.PACKAGE_CARD_PLAN_REGISTRY
import dev.lusalhi.lumynoid.userland.SHELL_EXEC_CARD
import dev.lusalhi.lumynoid.userland.SHELL_PROCESS_LIST_CARD
import dev.lusalhi.lumynoid.userland.SHELL_PROCESS_LOGS_CARD
import dev.lusalhi.lumynoid.userland.SHELL_PROCESS_START_CARD
import dev.lusalhi.lumynoid.userland.SHELL_PROCESS_STOP_CARD
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId
import java.util.Locale

/** The card of the runner's `schedule_report` (AD-34). */
internal const val SCHEDULE_REPORT_CARD = "schedule_report"

/** The card of the runner's `canvas_show` (AD-36). */
internal const val CANVAS_SHOW_CARD = "canvas_show"

/** The card of the runner's `form_show` (AD-37). */
internal const val FORM_SHOW_CARD = "form_show"

/** The connected service a call goes to (AD-38); null for every other tool and for a call that names none. */
private fun connectorName(description: UiText): String? =
    description.args[CONNECTOR_NAME_FIELD]?.content?.takeIf { description.key == CONNECTOR_CALL && it.isNotBlank() }

/** The title of a call: a tool of a connected service has the service's own name for it (AD-38), every other tool one of the app's. */
internal fun toolTitleText(description: UiText, resolve: (Int) -> String): String =
    description.args[CONNECTOR_TITLE_FIELD]?.content?.takeIf { description.key == CONNECTOR_CALL && it.isNotBlank() }
        ?: resolve(toolTitle(description))

@Composable
internal fun toolTitleText(description: UiText): String {
    val resources = LocalResources.current
    return toolTitleText(description, resources::getString)
}

/** [toolTitleText] with the service in front, for a place where nothing else names it: "Notion: Create page". */
internal fun fullToolTitle(description: UiText, resolve: (Int) -> String): String =
    listOfNotNull(connectorName(description), toolTitleText(description, resolve)).joinToString(": ")

@Composable
internal fun fullToolTitle(description: UiText): String {
    val resources = LocalResources.current
    return fullToolTitle(description, resources::getString)
}

@StringRes
internal fun toolTitle(description: UiText): Int = when (description.key) {
    "shell_read_file" -> R.string.tool_read_file
    "shell_create_file" -> R.string.tool_create_file
    "shell_show_file" -> R.string.tool_show_file
    "shell_replace_file" -> R.string.tool_replace_file
    MEMORY_UPDATE_CARD -> R.string.tool_memory_update
    GOAL_PROPOSE_CARD -> R.string.tool_goal_propose
    GOAL_UPDATE_CARD -> R.string.tool_goal_update
    // History only: tools removed in 9.11 whose rows old chats still hold.
    "shell_npm_install" -> R.string.tool_npm_install
    "shell_run_script" -> R.string.tool_run_script
    "runtime_setup" -> R.string.tool_runtime_setup
    "runtime_probe" -> R.string.tool_runtime_probe
    // History only: shell_glibc_setup was removed in 9.12; old rows keep their title.
    "glibc_setup" -> R.string.tool_glibc_setup
    "package_plan" -> R.string.tool_package_plan
    PACKAGE_CARD_PLAN_REGISTRY -> R.string.tool_package_plan_registry
    "package_install" -> R.string.tool_package_install
    PACKAGE_CARD_INSTALL_WORKSPACE -> R.string.tool_package_install_workspace
    // History only: shell_package_run is no longer registered (story 11.1); old rows keep their title.
    "package_run" -> R.string.tool_package_run
    SHELL_EXEC_CARD -> R.string.tool_shell_exec
    SHELL_PROCESS_START_CARD -> R.string.tool_shell_process_start
    SHELL_PROCESS_LOGS_CARD -> R.string.tool_shell_process_logs
    SHELL_PROCESS_LIST_CARD -> R.string.tool_shell_process_list
    SHELL_PROCESS_STOP_CARD -> R.string.tool_shell_process_stop
    "package_remove_plan" -> R.string.tool_package_remove_plan
    "package_remove" -> R.string.tool_package_remove
    ScheduleToolProvider.CARD_CREATE -> R.string.tool_schedule_create
    ScheduleToolProvider.CARD_LIST -> R.string.tool_schedule_list
    ScheduleToolProvider.CARD_UPDATE -> R.string.tool_schedule_update
    ScheduleToolProvider.CARD_DELETE -> R.string.tool_schedule_delete
    SCHEDULE_REPORT_CARD -> R.string.tool_schedule_report
    CANVAS_SHOW_CARD -> R.string.tool_canvas_show
    FORM_SHOW_CARD -> R.string.tool_form_show
    "web_search" -> R.string.tool_web_search
    "web_read" -> R.string.tool_web_read
    "skill_install" -> R.string.tool_skill_install
    "skill_read" -> R.string.tool_skill_read
    CONNECTOR_TOOLS -> R.string.tool_connector_tools
    CONNECTOR_CALL -> R.string.tool_connector_call
    "skill_search" -> R.string.tool_skill_search
    "skill_install_plan" -> R.string.tool_skill_install_plan
    "skill_marketplace" -> R.string.tool_skill_marketplace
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
    /** Whether the schedule may run commands without asking once the call is done; null on a card from before it was told (AD-34). */
    val allowShell: Boolean? = null,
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
    val enabled = strictBoolean(description.args[ScheduleToolProvider.UI_ENABLED])
    val allowShell = strictBoolean(description.args[ScheduleToolProvider.UI_ALLOW_SHELL])
    if (prompt == null && timing == null && scheduleId == null && enabled == null && allowShell == null) return null
    return ScheduleCardSummary(prompt = prompt, timing = timing, scheduleId = scheduleId, enabled = enabled, allowShell = allowShell)
}

/** A JSON boolean, never the text "true" or "false"; null for anything else. */
private fun strictBoolean(value: JsonPrimitive?): Boolean? = value?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()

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
    if (allowShell != null) add(ScheduleToolProvider.UI_ALLOW_SHELL)
    if (timing != null) {
        add(ScheduleToolProvider.UI_KIND)
        add(ScheduleToolProvider.UI_TRIGGER_AT_MILLIS)
        add(ScheduleToolProvider.UI_HOUR)
        add(ScheduleToolProvider.UI_MINUTE)
        add(ScheduleToolProvider.UI_DAYS)
        add(ScheduleToolProvider.UI_ZONE_ID)
    }
}

/** What a schedule card says about commands: the full warning when they run without asking (AD-34). */
@StringRes
internal fun scheduleShellRes(allowShell: Boolean): Int =
    if (allowShell) R.string.tool_schedule_shell_allowed else R.string.tool_schedule_shell_asks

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
    summary.allowShell?.let { ToolField(R.string.tool_field_schedule_shell, stringResource(scheduleShellRes(it))) }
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

/** How a requested call stands in the chat, from recorded evidence only. */
internal enum class ActivityStatus { RUNNING, SUCCEEDED, FAILED, UNCONFIRMED, NO_RESULT }

/**
 * A recorded failure or a nonzero exit is a failure even when the tool also marked success; a result with
 * neither verdict is unconfirmed, and a call with no result that is not running is never shown as done.
 */
internal fun activityStatus(row: ChatRow.Activity, runningTaskId: String?): ActivityStatus {
    val outcome = row.outcome
        ?: return if (runningTaskId != null && row.taskId == runningTaskId) ActivityStatus.RUNNING else ActivityStatus.NO_RESULT
    return when {
        outcome.succeeded == false || (outcome.exitCode != null && outcome.exitCode != 0) -> ActivityStatus.FAILED
        outcome.succeeded == true -> ActivityStatus.SUCCEEDED
        else -> ActivityStatus.UNCONFIRMED
    }
}

/** Every card key that [toolTitle] names. A new tool needs an entry in both. */
internal val TOOL_CARD_KEYS = listOf(
    "shell_read_file", "shell_create_file", "shell_replace_file", "shell_show_file", MEMORY_UPDATE_CARD,
    GOAL_PROPOSE_CARD, GOAL_UPDATE_CARD,
    // History only: tools removed in 9.11 whose rows old chats still hold.
    "shell_npm_install", "shell_run_script",
    "runtime_setup", "runtime_probe",
    // History only: shell_glibc_setup was removed in 9.12.
    "glibc_setup",
    "package_plan", "package_install", "package_remove_plan", "package_remove",
    // History only: shell_package_run is no longer registered (story 11.1).
    "package_run",
    SHELL_EXEC_CARD,
    SHELL_PROCESS_START_CARD, SHELL_PROCESS_LOGS_CARD, SHELL_PROCESS_LIST_CARD, SHELL_PROCESS_STOP_CARD,
    PACKAGE_CARD_PLAN_REGISTRY, PACKAGE_CARD_INSTALL_WORKSPACE,
    ScheduleToolProvider.CARD_CREATE, ScheduleToolProvider.CARD_LIST, ScheduleToolProvider.CARD_UPDATE,
    ScheduleToolProvider.CARD_DELETE, SCHEDULE_REPORT_CARD, CANVAS_SHOW_CARD, FORM_SHOW_CARD,
    "web_search", "web_read", CONNECTOR_TOOLS, CONNECTOR_CALL,
    "skill_install", "skill_read", "skill_search", "skill_install_plan", "skill_marketplace",
    // History only: the isolated skill runtime was removed in 6.12.
    "skill_run", "skill_account_pair", "skill_account_read",
    "skill_financial_preview", "skill_financial_execute",
)

/** The icon for an unknown tool; no known tool uses it. */
@DrawableRes
internal const val TOOL_ICON_DEFAULT = R.drawable.ic_lucide_wrench

@DrawableRes
internal fun toolIcon(key: String): Int = when (key) {
    "shell_read_file" -> R.drawable.ic_lucide_file_text
    "shell_create_file" -> R.drawable.ic_lucide_file_plus
    "shell_replace_file" -> R.drawable.ic_lucide_pencil
    "shell_show_file" -> R.drawable.ic_lucide_eye
    MEMORY_UPDATE_CARD -> R.drawable.ic_lucide_scroll_text
    GOAL_PROPOSE_CARD, GOAL_UPDATE_CARD -> R.drawable.ic_lucide_target
    CONNECTOR_TOOLS, CONNECTOR_CALL -> R.drawable.ic_lucide_plug
    // shell_npm_install and shell_run_script are history only (removed in 9.11).
    "shell_npm_install", "package_install", PACKAGE_CARD_INSTALL_WORKSPACE -> R.drawable.ic_lucide_package
    "shell_run_script", "package_run", SHELL_EXEC_CARD, SHELL_PROCESS_START_CARD -> R.drawable.ic_lucide_square_terminal
    SHELL_PROCESS_LOGS_CARD -> R.drawable.ic_lucide_scroll_text
    SHELL_PROCESS_LIST_CARD -> R.drawable.ic_lucide_files
    SHELL_PROCESS_STOP_CARD -> R.drawable.ic_lucide_octagon_x
    // glibc_setup is history only (removed in 9.12).
    "runtime_setup", "glibc_setup" -> R.drawable.ic_lucide_hard_drive_download
    "runtime_probe" -> R.drawable.ic_lucide_terminal
    "package_plan", PACKAGE_CARD_PLAN_REGISTRY, "package_remove_plan" -> R.drawable.ic_lucide_scroll_text
    "package_remove" -> R.drawable.ic_lucide_trash_2
    ScheduleToolProvider.CARD_CREATE -> R.drawable.ic_lucide_calendar_plus
    ScheduleToolProvider.CARD_LIST, ScheduleToolProvider.CARD_UPDATE -> R.drawable.ic_lucide_calendar_clock
    ScheduleToolProvider.CARD_DELETE -> R.drawable.ic_lucide_trash_2
    SCHEDULE_REPORT_CARD -> R.drawable.ic_lucide_bell
    CANVAS_SHOW_CARD -> R.drawable.ic_lucide_app_window
    FORM_SHOW_CARD -> R.drawable.ic_lucide_list_checks
    "web_search" -> R.drawable.ic_lucide_search
    "web_read" -> R.drawable.ic_lucide_globe
    "skill_install", "skill_run" -> R.drawable.ic_lucide_puzzle
    "skill_read" -> R.drawable.ic_lucide_files
    "skill_search" -> R.drawable.ic_lucide_search
    "skill_install_plan" -> R.drawable.ic_lucide_hard_drive_download
    "skill_marketplace" -> R.drawable.ic_lucide_scroll_text
    "skill_account_pair", "skill_account_read" -> R.drawable.ic_lucide_key_round
    "skill_financial_preview", "skill_financial_execute" -> R.drawable.ic_lucide_shield_check
    else -> TOOL_ICON_DEFAULT
}

/** Where an approval card stands. Only [PENDING] can still be decided. */
internal enum class ApprovalStatus { PENDING, APPROVED, DENIED, EXPIRED, CANCELLED, INACTIVE }

internal fun approvalStatus(row: ChatRow.Approval, elapsedDeadline: Long?, now: Long): ApprovalStatus = when {
    row.resolution == ApprovalResolution.APPROVED -> ApprovalStatus.APPROVED
    row.resolution == ApprovalResolution.DENIED -> ApprovalStatus.DENIED
    row.resolution == ApprovalResolution.EXPIRED -> ApprovalStatus.EXPIRED
    row.resolution == ApprovalResolution.CANCELLED -> ApprovalStatus.CANCELLED
    row.canDecide(elapsedDeadline, now) -> ApprovalStatus.PENDING
    !row.closed && elapsedDeadline != null -> ApprovalStatus.EXPIRED
    else -> ApprovalStatus.INACTIVE
}

@StringRes
internal fun ApprovalStatus.labelRes(conversationGrant: Boolean = false, projectRule: ProjectRuleEffect? = null): Int = when (this) {
    ApprovalStatus.PENDING -> R.string.approval_required
    ApprovalStatus.APPROVED -> when {
        projectRule == ProjectRuleEffect.ALLOW -> R.string.approval_approved_project
        conversationGrant -> R.string.approval_approved_all
        else -> R.string.approval_approved
    }
    ApprovalStatus.DENIED -> if (projectRule == ProjectRuleEffect.BLOCK) R.string.approval_blocked_project else R.string.approval_denied
    ApprovalStatus.EXPIRED -> R.string.approval_expired
    ApprovalStatus.CANCELLED -> R.string.approval_cancelled
    ApprovalStatus.INACTIVE -> R.string.approval_inactive
}

/** The label of a choice beside Approve and Decline; null for those two. The shell key says "all commands" (AD-32). */
@StringRes
internal fun extraDecisionRes(decision: ApprovalDecision, shellKey: Boolean): Int? = when (decision) {
    ApprovalDecision.APPROVE, ApprovalDecision.DENY -> null
    ApprovalDecision.APPROVE_FOR_CONVERSATION -> R.string.approval_allow_all
    ApprovalDecision.APPROVE_FOR_PROJECT ->
        if (shellKey) R.string.approval_allow_project_shell else R.string.approval_allow_project
    ApprovalDecision.BLOCK_FOR_PROJECT ->
        if (shellKey) R.string.approval_block_project_shell else R.string.approval_block_project
}

/** The note a call carries when it ran without a card of its own, or null for none (AD-7). */
@StringRes
internal fun permissionNoteRes(source: PermissionSource?): Int? = when (source) {
    PermissionSource.CONVERSATION -> R.string.action_log_via_grant
    PermissionSource.PROJECT_RULE -> R.string.action_log_via_project_rule
    PermissionSource.SCHEDULE -> R.string.action_log_via_schedule
    PermissionSource.CONNECTOR -> R.string.action_log_via_connector
    null -> null
}

/** The risk line under an approval's title; null for risks that have no plain-language phrase. */
@StringRes
internal fun riskLabelRes(risk: RiskAssessment, descriptionKey: String): Int? = when (risk) {
    RiskAssessment.DESTRUCTIVE -> when (descriptionKey) {
        "package_run" -> R.string.tool_risk_package_run
        SHELL_EXEC_CARD -> R.string.tool_risk_shell_exec
        SHELL_PROCESS_START_CARD -> R.string.tool_risk_shell_process_start
        "package_remove" -> R.string.tool_risk_package_remove
        else -> R.string.tool_risk_destructive
    }
    RiskAssessment.EGRESS -> if (descriptionKey == "skill_run") R.string.tool_risk_skill_run else R.string.tool_risk_egress
    RiskAssessment.FINANCIAL -> R.string.tool_risk_financial
    RiskAssessment.PERSISTENT -> R.string.tool_risk_persistent
    else -> null
}

/** [riskLabelRes] as text. For a connected service it names the service, which is where the data goes (AD-38). */
@Composable
internal fun riskLabelText(risk: RiskAssessment, description: UiText): String? {
    val service = connectorName(description)
    return when {
        service != null && risk == RiskAssessment.EGRESS -> stringResource(R.string.tool_risk_connector, service)
        service != null && risk == RiskAssessment.DESTRUCTIVE -> stringResource(R.string.tool_risk_connector_delete, service)
        else -> riskLabelRes(risk, description.key)?.let { stringResource(it) }
    }
}

@DrawableRes
internal fun riskIcon(risk: RiskAssessment): Int? = when (risk) {
    RiskAssessment.DESTRUCTIVE, RiskAssessment.FINANCIAL -> R.drawable.ic_lucide_triangle_alert
    RiskAssessment.EGRESS -> R.drawable.ic_lucide_globe
    RiskAssessment.PERSISTENT -> R.drawable.ic_lucide_clock
    else -> null
}

private val RowShape = RoundedCornerShape(10.dp)

@Composable
internal fun ActivityCard(
    row: ChatRow.Activity,
    conversationId: String?,
    runningTaskId: String?,
    onOpenArtifact: (ArtifactIdentity) -> Unit,
    /** The notes of the chat's project, for the Undo of an update of them (AD-35); null in a chat without a project. */
    memory: MemoryUi? = null,
) {
    val outcome = row.outcome
    val description = row.call.description
    val colors = LumynoidTheme.colors
    val context = LocalContext.current
    val scheduleSummary = scheduleCardSummary(context, description)
    val service = connectorName(description)
    val status = activityStatus(row, runningTaskId)
    var expanded by rememberSaveable { mutableStateOf(false) }
    // The row shows one line of the target; the full value is in the details.
    val target = if (scheduleSummary == null) actionTarget(row.call, outcome) else null
    val failedExit = outcome?.exitCode?.takeIf { it != 0 }
    val surface = when (status) {
        ActivityStatus.RUNNING -> Modifier.border(1.dp, colors.borderStrong, RowShape)
        ActivityStatus.FAILED -> Modifier.background(colors.errorSoft, RowShape)
        ActivityStatus.SUCCEEDED -> Modifier.background(colors.fill, RowShape)
        // Without a recorded result the row stays plain: nothing here may look like it worked.
        ActivityStatus.UNCONFIRMED, ActivityStatus.NO_RESULT -> Modifier.border(1.dp, colors.border, RowShape)
    }
    val labelColor = when (status) {
        ActivityStatus.RUNNING -> colors.text
        ActivityStatus.FAILED -> colors.error
        else -> colors.text2
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(surface)
                .clip(RowShape)
                .clickable(
                    onClickLabel = stringResource(if (expanded) R.string.tool_hide_details else R.string.tool_show_details),
                    role = Role.Button,
                ) { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (status) {
                ActivityStatus.RUNNING -> Spinner(14.dp, colors.text)
                ActivityStatus.FAILED -> LucideIcon(R.drawable.ic_lucide_x, null, size = 14.dp, tint = colors.error)
                else -> if (service != null) {
                    LetterTile(service, size = 20.dp)
                } else {
                    LucideIcon(toolIcon(description.key), null, size = 14.dp, tint = colors.text2)
                }
            }
            Text(
                // The service names the row; what was done there is its target.
                service ?: stringResource(toolTitle(description)),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (status == ActivityStatus.RUNNING) FontWeight.Medium else FontWeight.Normal,
                color = labelColor,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (target != null) {
                Text(
                    target,
                    style = LumynoidTheme.mono.copy(fontSize = 12.5.sp),
                    color = colors.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp),
                )
            }
            if (failedExit != null) {
                Text(
                    stringResource(R.string.tool_exit_short, failedExit),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error,
                )
            }
            ExpandChevron(expanded, size = 16.dp, tint = colors.text3)
        }
        if (scheduleSummary != null) FieldGroup(scheduleItems(scheduleSummary))
        when (status) {
            ActivityStatus.NO_RESULT -> NoteText(stringResource(R.string.tool_no_result))
            ActivityStatus.UNCONFIRMED -> NoteText(stringResource(R.string.tool_unconfirmed))
            else -> Unit
        }
        if (outcome != null) {
            if (conversationId != null) {
                val artifacts = remember(row, conversationId) { row.artifactIdentities(conversationId) }
                for (artifact in artifacts) PreviewCard(artifact, onOpenArtifact)
            }
            if (!row.inGoalRound) (outcome.effect as? MemoryChange)?.let { MemoryChangeBlock(it, memory) }
            // History only: shell_run_script was removed in 9.11; old rows keep their note.
            if (row.call.call.name == "shell_run_script" && outcome.artifacts.isEmpty()) {
                NoteText(stringResource(R.string.tool_no_artifact))
            }
        }
        ExpandableSection(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.inGoalRound) (outcome?.effect as? MemoryChange)?.let { MemoryChangeBlock(it, memory) }
                val exclude = scheduleSummary?.excludedCallFieldKeys().orEmpty()
                val preview = remember(outcome?.output) { outcome?.output?.take(OUTPUT_PREVIEW_LENGTH).orEmpty() }
                val items = buildList {
                    outcome?.target?.let { add(FieldItem(stringResource(R.string.tool_field_target), it)) }
                    outcome?.exitCode?.let { add(FieldItem(stringResource(R.string.tool_field_exit_code), it.toString())) }
                    addAll(callFieldItems(description, description.args.keys.filter { it !in exclude }))
                    outcome?.sourceUrls?.forEach { add(FieldItem(stringResource(R.string.tool_field_source), it)) }
                    if (preview.isNotEmpty()) add(FieldItem(stringResource(R.string.tool_field_output), preview, maxHeight = 240.dp))
                }
                FieldGroup(items)
                if (outcome != null && preview.length < outcome.outputLength) {
                    val length = Formatters.formatCount(outcome.outputLength.toLong(), Locale.getDefault())
                    NoteText(stringResource(R.string.tool_output_preview, length))
                }
            }
        }
    }
}

@Composable
private fun NoteText(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = LumynoidTheme.colors.text3)
}

/**
 * A choice that also holds for later calls: outlined, so it reads as a button but stays quieter than Approve. A long label wraps,
 * because it names how far the choice reaches, so icon and label start at the same place in every row.
 */
@Composable
private fun StandingChoiceButton(text: String, blocks: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).pressScale(interaction),
        interactionSource = interaction,
        shape = RoundedCornerShape(22.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (blocks) colors.error else colors.text),
        border = BorderStroke(1.dp, colors.borderStrong),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        LucideIcon(if (blocks) R.drawable.ic_lucide_ban else R.drawable.ic_lucide_check, contentDescription = null, size = 16.dp)
        Spacer(Modifier.size(10.dp))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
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
    val status = approvalStatus(row, elapsedDeadline, now)
    var expanded by rememberSaveable { mutableStateOf(false) }
    // A decided card shrinks to its one line, so the chat above closes up with it instead of jumping.
    AnimatedContent(status == ApprovalStatus.PENDING, transitionSpec = { swapTransition() }, label = "approval") { pending ->
        ApprovalCardContent(row, status, pending, expanded, onToggle = { expanded = !expanded }, onDecision)
    }
}

/** The card while [pending], the one line it leaves otherwise. [status] can be a step ahead of [pending] while one turns into the other. */
@Composable
private fun ApprovalCardContent(
    row: ChatRow.Approval,
    status: ApprovalStatus,
    pending: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDecision: (ApprovalDecision) -> Unit,
) {
    val approval = row.event.approval
    val description = approval.call.description
    val colors = LumynoidTheme.colors
    val context = LocalContext.current
    val scheduleSummary = scheduleCardSummary(context, description)
    val summaryKeys = approvalSummaryKeys(description, scheduleSummary)
    val split = approvalFieldSplit(description, summaryKeys)
    val faceItems = if (scheduleSummary != null) scheduleItems(scheduleSummary) else callFieldItems(description, split.face)
    val detailItems = buildList {
        addAll(callFieldItems(description, split.details))
        if (approval.call.call.name == "shell_replace_file") {
            val proposed = remember(approval.call.call.argsJson) {
                (parseToolArguments(approval.call.call.argsJson)?.get("content") as? JsonPrimitive)?.content
            }
            if (proposed != null) add(FieldItem(stringResource(R.string.tool_field_new_content), proposed, maxHeight = 240.dp))
        }
    }
    val title = toolTitleText(description)
    val riskText = riskLabelText(approval.risk, description)
    if (pending) {
        val riskIcon = riskIcon(approval.risk)
        LumynoidCard(Modifier.fillMaxWidth(), LumynoidCardStyle.Approval) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(8.dp).background(colors.signal, CircleShape))
                    Text(
                        stringResource(R.string.approval_required).uppercase(Locale.getDefault()),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.72.sp),
                        color = colors.signalText,
                        modifier = Modifier.weight(1f),
                    )
                    if (riskIcon != null) {
                        LucideIcon(riskIcon, riskText, size = 13.dp, tint = colors.signalText)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, color = colors.text)
                    if (riskText != null) Text(riskText, style = MaterialTheme.typography.bodyMedium, color = colors.text2)
                }
                FieldGroup(faceItems)
                if (detailItems.isNotEmpty()) {
                    DetailsToggle(expanded, onToggle)
                    ExpandableSection(expanded) { FieldGroup(detailItems) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(
                        stringResource(R.string.approval_deny),
                        onClick = { onDecision(ApprovalDecision.DENY) },
                        modifier = Modifier.weight(1f).height(44.dp),
                    )
                    PrimaryButton(
                        stringResource(R.string.approval_approve),
                        onClick = { onDecision(ApprovalDecision.APPROVE) },
                        modifier = Modifier.weight(1f).height(44.dp),
                    )
                }
                // What more a card offers is decided by the runner and recorded with the request (AD-7).
                val shellKey = ruleKeyOf(approval.call.call.name) == SHELL_RULE_KEY
                val standing = row.event.offered.mapNotNull { decision -> extraDecisionRes(decision, shellKey)?.let { decision to it } }
                if (standing.isNotEmpty()) {
                    HorizontalDivider(color = colors.border)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((decision, label) in standing) {
                            StandingChoiceButton(
                                stringResource(label),
                                blocks = decision == ApprovalDecision.BLOCK_FOR_PROJECT,
                                onClick = { onDecision(decision) },
                            )
                        }
                    }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RowShape)
                    .border(1.dp, colors.border, RowShape)
                    .clickable(
                        onClickLabel = stringResource(if (expanded) R.string.tool_hide_details else R.string.tool_show_details),
                        role = Role.Button,
                        onClick = onToggle,
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val (icon, tint) = when (status) {
                    ApprovalStatus.APPROVED -> R.drawable.ic_lucide_check to colors.signalText
                    ApprovalStatus.DENIED -> R.drawable.ic_lucide_ban to colors.text2
                    ApprovalStatus.EXPIRED -> R.drawable.ic_lucide_clock to colors.text2
                    else -> R.drawable.ic_lucide_x to colors.text3
                }
                LucideIcon(icon, null, size = 14.dp, tint = tint)
                Text(
                    stringResource(status.labelRes(row.conversationGrant, row.projectRule)),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.text,
                )
                Text(
                    title,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text3,
                    modifier = Modifier.weight(1f),
                )
                ExpandChevron(expanded, size = 16.dp, tint = colors.text3)
            }
            ExpandableSection(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FieldGroup(faceItems)
                    val riskItems = listOfNotNull(riskText?.let { FieldItem(stringResource(R.string.tool_field_risk), it) })
                    FieldGroup(detailItems + riskItems)
                }
            }
        }
    }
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
    val text = callFieldText(key, value)
    val scrollHeight = callFieldScrollHeight(key, value)
    when {
        scrollHeight != null -> ToolText(callFieldLabel(key), text, maxHeight = scrollHeight)
        label == 0 -> LabeledValue(callFieldLabel(key), text)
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
private fun ToolText(label: String, value: String, maxHeight: Dp = 240.dp) {
    Text(label, style = MaterialTheme.typography.labelMedium)
    SelectionContainer(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = LumynoidTheme.monoFamily)
    }
}

@StringRes
internal fun ApprovalResolution.approvalLabelRes(projectRule: ProjectRuleEffect? = null): Int = when (this) {
    ApprovalResolution.APPROVED ->
        if (projectRule == ProjectRuleEffect.ALLOW) R.string.approval_approved_project else R.string.approval_approved
    ApprovalResolution.DENIED ->
        if (projectRule == ProjectRuleEffect.BLOCK) R.string.approval_blocked_project else R.string.approval_denied
    ApprovalResolution.EXPIRED -> R.string.approval_expired
    ApprovalResolution.CANCELLED -> R.string.approval_cancelled
}

@StringRes
internal fun fieldLabel(key: String): Int = when (key) {
    "path" -> R.string.tool_field_path
    "file" -> R.string.tool_field_path
    "goal" -> R.string.tool_field_goal
    "status" -> R.string.tool_field_goal_status
    "reason" -> R.string.tool_field_goal_reason
    "title" -> R.string.tool_field_canvas_title
    "outcome" -> R.string.tool_field_schedule_outcome
    "summary" -> R.string.tool_field_schedule_summary
    "input" -> R.string.tool_field_input // History only: shell_run_script (removed in 9.11).
    "output" -> R.string.tool_field_destination
    "package" -> R.string.tool_field_package
    "script" -> R.string.tool_field_script // History only: shell_run_script (removed in 9.11).
    "operation" -> R.string.tool_field_operation
    "expectedSha256" -> R.string.tool_field_expected_hash
    "version" -> R.string.tool_field_version
    "packages" -> R.string.tool_field_packages
    "dependencies" -> R.string.tool_field_dependencies
    "alsoRemoved" -> R.string.tool_field_also_removed
    "freedBytes" -> R.string.tool_field_freed_bytes
    "ecosystem" -> R.string.tool_field_ecosystem
    "location" -> R.string.tool_field_location
    "registry" -> R.string.tool_field_registry
    "resolvedCount" -> R.string.tool_field_resolved_count
    "interpreterOrphans" -> R.string.tool_field_interpreter_orphans
    "environment" -> R.string.tool_field_environment
    "project" -> R.string.tool_field_project
    "workspace" -> R.string.tool_field_workspace
    "plan" -> R.string.tool_field_plan_digest
    "command" -> R.string.tool_field_command
    "port" -> R.string.tool_field_port
    "processId" -> R.string.tool_field_process_id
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
    "skillRevision" -> R.string.tool_field_skill_revision
    "skillFileCount" -> R.string.tool_field_skill_file_count
    "skillTotalBytes" -> R.string.tool_field_skill_total_bytes
    "skillFiles" -> R.string.tool_field_skill_files
    "skillCommit" -> R.string.tool_field_skill_commit
    "locator" -> R.string.tool_field_locator
    "host" -> R.string.tool_field_host
    "plugin" -> R.string.tool_field_plugin
    "skillPlugin" -> R.string.tool_field_skill_plugin
    "skillMarketplace" -> R.string.tool_field_skill_marketplace
    "skillSkippedParts" -> R.string.tool_field_skill_skipped_parts
    "offset" -> R.string.tool_field_offset
    "limit" -> R.string.tool_field_limit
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
    CONNECTOR_NAME_FIELD -> R.string.tool_field_connector
    CONNECTOR_TOOL_FIELD -> R.string.tool_field_connector_tool
    CONNECTOR_TITLE_FIELD -> R.string.tool_field_connector_title
    ScheduleToolProvider.UI_PROMPT -> R.string.tool_field_schedule_prompt
    ScheduleToolProvider.UI_KIND -> R.string.tool_field_schedule_kind
    ScheduleToolProvider.UI_TRIGGER_AT_MILLIS -> R.string.tool_field_schedule_run_at
    ScheduleToolProvider.UI_HOUR -> R.string.tool_field_schedule_hour
    ScheduleToolProvider.UI_MINUTE -> R.string.tool_field_schedule_minute
    ScheduleToolProvider.UI_DAYS -> R.string.tool_field_schedule_days
    ScheduleToolProvider.UI_ZONE_ID -> R.string.tool_field_schedule_zone
    ScheduleToolProvider.UI_SCHEDULE_ID -> R.string.tool_field_schedule_id
    ScheduleToolProvider.UI_ENABLED -> R.string.tool_field_schedule_enabled
    ScheduleToolProvider.UI_ALLOW_SHELL -> R.string.tool_field_schedule_shell
    else -> 0
}

private val SCHEDULE_SUMMARY_KEYS = setOf(
    ScheduleToolProvider.CARD_CREATE,
    ScheduleToolProvider.CARD_UPDATE,
    ScheduleToolProvider.CARD_DELETE,
)
internal val APPROVAL_SUMMARY_FIELDS =
    setOf("goal", "path", "version", "source", "sizeBytes", "query", "destination", "url", "locator", "host", "plugin", "skill", "skillVersion",
        "package", "skillEntrypoint", "skillCommand", "skillInput", "skillInternet",
        "financialAsset", "financialAmount", "financialDestination", "financialNetwork")
/** Skill cards: since 6.13 the revision, file count, total size and file list of the folder; older keys stay for old chats. */
internal val SKILL_GRANT_SUMMARY_FIELDS = APPROVAL_SUMMARY_FIELDS +
    setOf("skillSourceDocument", "skillCommit", "skillPlugin", "skillMarketplace", "skillSkippedParts", "skillRevision", "skillFileCount", "skillTotalBytes", "skillFiles",
        "skillArchiveSha256", "skillSha256", "skillOfflineCommands", "skillAccountReads")
/**
 * Package cards show what is installed, from where and into which environment on the card face; the digest is a detail. The
 * environment is shared by every project (AD-28), so there is no project field.
 */
internal val PACKAGE_SUMMARY_FIELDS = linkedSetOf(
    "ecosystem", "location", "packages", "dependencies", "resolvedCount", "registry", "source", "sizeBytes", "environment",
)
/**
 * History only: the `package_run` card of the removed shell_package_run tool (story 11.1) showed everything the program would do
 * on the card face: program, each argument, stdin, working folder, time limit, and whose workspace it could change.
 */
internal val PACKAGE_RUN_SUMMARY_FIELDS = setOf("program", "arguments", "stdin", "directory", "timeout", "project", "workspace")
/** A shell command shows its full text, working folder, time limit and whose workspace it can change (AD-29). */
internal val SHELL_EXEC_SUMMARY_FIELDS = setOf("command", "directory", "timeout", "project", "workspace")
/** A background command shows its full text, working folder, declared port and whose workspace it can change (AD-29). */
internal val SHELL_PROCESS_START_SUMMARY_FIELDS = setOf("command", "directory", "port", "project", "workspace")
/** A removal shows on the card face every package it purges, the space it frees and the shared environment it changes. */
internal val PACKAGE_REMOVE_SUMMARY_FIELDS =
    linkedSetOf("ecosystem", "location", "packages", "alsoRemoved", "interpreterOrphans", "freedBytes", "environment")
/** The beginning a card shows; a large output's excerpt starts with as much of it (AD-31). */
private const val OUTPUT_PREVIEW_LENGTH = ToolOutputLimits.EXCERPT_PART_CHARS
