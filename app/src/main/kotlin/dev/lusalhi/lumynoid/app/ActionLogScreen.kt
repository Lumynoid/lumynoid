package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolOutcome
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The conversation's read-only action log, opened from chat. Entries show what was attempted and its
 * factual status; tapping one opens the full stored result as plain text and any published previews.
 * Historical actions themselves cannot be approved or run from here.
 */
@Composable
internal fun ActionLogScreen(
    conversationId: String,
    events: List<TaskEvent>,
    title: String,
    onBack: () -> Unit,
    onOpenArtifact: (ArtifactIdentity) -> Unit,
    /** Reads one event of the conversation with its whole output, which [events] leaves out when it is large (AD-31). */
    loadEvent: suspend (String) -> TaskEvent? = { null },
) {
    val rows = remember(events) { actionLogRows(events) }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    BackHandler { if (selectedKey != null) selectedKey = null else onBack() }

    AnimatedPages(selectedKey, depth = { if (it == null) 0 else 1 }) { key ->
        val action = remember(rows, key) { rows.firstOrNull { it.key == key } as? ActionLogRow.Action }
        if (action == null) {
            ActionList(rows, title, listState, onBack, onSelect = { selectedKey = it })
        } else {
            ActionDetail(action, conversationId, onBack = { selectedKey = null }, onOpenArtifact = onOpenArtifact, loadEvent = loadEvent)
        }
    }
}

@Composable
private fun ActionList(
    rows: List<ActionLogRow>,
    title: String,
    listState: LazyListState,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val colors = LumynoidTheme.colors
    val actionCount = rows.count { it is ActionLogRow.Action }
    val zone = remember { ZoneId.systemDefault() }
    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.action_log_title),
            backDescription = stringResource(R.string.action_log_back),
            onBack = onBack,
            subtitle = stringResource(
                R.string.action_log_subtitle,
                title.ifBlank { stringResource(R.string.conversation_untitled) },
                pluralStringResource(R.plurals.action_log_count, actionCount, actionCount),
            ),
        )
        if (rows.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.action_log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.text2,
                    modifier = Modifier.padding(24.dp),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
            ) {
                items(rows, key = { it.key }) { row ->
                    AnimatedRow {
                        when (row) {
                            is ActionLogRow.Action -> ActionEntry(row, zone) { onSelect(row.key) }
                            is ActionLogRow.Notice -> NoticeRow(row.event)
                            is ActionLogRow.Usage -> UsageRow(row)
                        }
                    }
                }
            }
        }
    }
}

/** The row's clock time ("14:06") in [zone]; null when the record carries no time. */
internal fun actionTimeLabel(at: Long, zone: ZoneId): String? =
    if (at <= 0L) null else Instant.ofEpochMilli(at).atZone(zone).format(ACTION_TIME)

private val ACTION_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

@Composable
private fun ActionEntry(row: ActionLogRow.Action, zone: ZoneId, onOpen: () -> Unit) {
    val colors = LumynoidTheme.colors
    val status = row.status()
    val context = LocalContext.current
    val scheduleSummary = scheduleCardSummary(context, row.call.description)
    val target = scheduleSummary?.let(::scheduleEntrySummary) ?: actionTarget(row.call, row.outcome)
    val exit = row.outcome?.exitCode?.let { stringResource(R.string.tool_exit_short, it) }
    val detail = listOfNotNull(target, exit).joinToString(" · ")
    val failed = status == ActionStatus.FAILED
    Column {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen).padding(vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                actionTimeLabel(row.at, zone).orEmpty(),
                Modifier.width(44.dp).padding(top = 2.dp),
                style = LumynoidTheme.mono,
                color = colors.text3,
            )
            LucideIcon(
                toolIcon(row.call.description.key), contentDescription = null, size = 18.dp,
                tint = if (failed) colors.error else colors.text, modifier = Modifier.padding(top = 2.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    stringResource(toolTitle(row.call.description)),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = if (failed) colors.error else colors.text,
                )
                if (detail.isNotEmpty()) {
                    Text(detail, style = LumynoidTheme.mono, color = colors.text3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (row.approvalResolution == ApprovalResolution.APPROVED) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 12.dp, tint = colors.signalText)
                        Text(stringResource(R.string.action_log_allowed), style = SmallStatus, color = colors.signalText)
                    }
                }
                permissionNoteRes(row.source)?.let { note ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        LucideIcon(R.drawable.ic_lucide_shield_check, contentDescription = null, size = 12.dp, tint = colors.text2)
                        Text(stringResource(note), style = SmallStatus, color = colors.text2)
                    }
                }
                if (status != ActionStatus.SUCCEEDED) {
                    Text(stringResource(status.labelRes()), style = SmallStatus, color = status.color())
                }
            }
            LucideIcon(
                R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 18.dp, tint = colors.text3,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        HorizontalDivider(color = colors.border)
    }
}

private val SmallStatus: TextStyle
    @Composable get() = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp)

/** "3 AI calls · 41,200 tokens in (38,900 cached) · 1,150 out"; a part nobody reported is left out. Also the chat's line. */
@Composable
internal fun usageText(row: ActionLogRow.Usage): String {
    val locale = Locale.getDefault()
    val parts = buildList {
        add(pluralStringResource(R.plurals.action_usage_calls, row.calls, Formatters.formatCount(row.calls.toLong(), locale)))
        row.inputTokens?.let { input ->
            val total = Formatters.formatCount(input, locale)
            add(
                row.cachedTokens?.let { stringResource(R.string.action_usage_in_cached, total, Formatters.formatCount(it, locale)) }
                    ?: stringResource(R.string.action_usage_in, total),
            )
        }
        row.outputTokens?.let { add(stringResource(R.string.action_usage_out, Formatters.formatCount(it, locale))) }
    }
    return parts.joinToString(" · ")
}

@Composable
private fun UsageRow(row: ActionLogRow.Usage) {
    Text(
        usageText(row),
        Modifier.padding(top = 10.dp),
        style = MaterialTheme.typography.bodySmall,
        color = LumynoidTheme.colors.text3,
    )
}

@Composable
private fun NoticeRow(event: TaskEvent) {
    val colors = LumynoidTheme.colors
    val text = when (event) {
        is TaskEvent.TaskFailed -> stringResource(event.reason.messageRes())
        is TaskEvent.TaskCancelled -> stringResource(R.string.task_cancelled)
        is TaskEvent.TaskFinished -> stringResource(R.string.action_notice_finished)
        is TaskEvent.ToolCallRejected -> stringResource(R.string.action_notice_rejected, event.callNumber)
        is TaskEvent.LlmRetry -> stringResource(R.string.action_notice_retry, event.callNumber)
        is TaskEvent.BudgetReached -> stringResource(R.string.action_notice_budget_reached, event.limit)
        is TaskEvent.ContextLimitAdjusted -> stringResource(
            if (event.saved) R.string.action_notice_limit_saved else R.string.action_notice_limit_task_only,
            event.modelId, Formatters.formatCount(event.tokens.toLong(), Locale.getDefault()),
        )
        is TaskEvent.ContextCompacted -> stringResource(
            R.string.action_notice_compacted,
            Formatters.formatCount(event.estimateBefore.toLong(), Locale.getDefault()),
            Formatters.formatCount(event.estimateAfter.toLong(), Locale.getDefault()),
        )
        is TaskEvent.Unknown -> stringResource(R.string.action_notice_unknown)
        else -> return
    }
    Text(
        text,
        Modifier.padding(vertical = 10.dp),
        style = MaterialTheme.typography.bodySmall,
        color = if (event is TaskEvent.TaskFailed) colors.error else colors.text3,
    )
}

/** One stored result in full: fields first, then the exact output in bounded lazy chunks. */
@Composable
private fun ActionDetail(
    row: ActionLogRow.Action,
    conversationId: String,
    onBack: () -> Unit,
    onOpenArtifact: (ArtifactIdentity) -> Unit,
    loadEvent: suspend (String) -> TaskEvent?,
) {
    val colors = LumynoidTheme.colors
    val outcome = row.outcome
    val output by produceState(outcome.detailOutput(), row.resultEventId, outcome) { value = row.loadDetailOutput(loadEvent) }
    val loaded = output as? DetailOutput.Loaded
    val status = row.status()
    val chunks = remember(loaded?.text) { outputChunks(loaded?.text.orEmpty()) }
    val artifacts = remember(row, conversationId) { row.artifactIdentities(conversationId) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(toolTitle(row.call.description)),
            backDescription = stringResource(R.string.action_log_back),
            onBack = onBack,
        )
        if (chunks.size > 1) {
            // Large stored output would otherwise take many swipes to reach its end.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SmallPill(stringResource(R.string.action_jump_top), { scope.launch { listState.scrollToItem(0) } })
                SmallPill(stringResource(R.string.action_jump_end), { scope.launch { listState.scrollToItem(chunks.size + 2) } })
            }
        }
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item(key = "fields") {
                    val context = LocalContext.current
                    val scheduleSummary = scheduleCardSummary(context, row.call.description)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(status.labelRes()),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (status == ActionStatus.SUCCEEDED) colors.signalText else status.color(),
                        )
                        permissionNoteRes(row.source)?.let { note ->
                            Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = colors.text2)
                        }
                        if (scheduleSummary != null) {
                            ScheduleSummaryBlock(scheduleSummary, selectablePrompt = false)
                            CallFields(row.call.description, exclude = scheduleSummary.excludedCallFieldKeys())
                        } else {
                            CallFields(row.call.description)
                        }
                        if (row.approvalId != null) {
                            val label = row.approvalResolution?.approvalLabelRes(row.approvalProjectRule)
                                ?: if (row.taskEnd != null) R.string.approval_inactive else R.string.approval_required
                            ToolField(R.string.action_field_approval, stringResource(label))
                        }
                        if (outcome == null) {
                            Text(stringResource(R.string.tool_no_result), style = MaterialTheme.typography.bodySmall, color = colors.text3)
                        } else {
                            OutcomeFields(outcome)
                            (outcome.effect as? MemoryChange)?.let { MemoryChangeBlock(it, null) }
                            for (artifact in artifacts) PreviewCard(artifact, onOpenArtifact)
                        }
                    }
                }
                if (outcome != null && outcome.output.isNotEmpty()) {
                    item(key = "output-header") {
                        Column(Modifier.padding(top = 12.dp)) {
                            Text(stringResource(R.string.tool_field_output), style = MaterialTheme.typography.labelMedium, color = colors.text2)
                            Text(
                                stringResource(R.string.action_output_size, outcome.outputLength),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.text3,
                            )
                            val note = when {
                                loaded == null -> R.string.action_output_loading
                                loaded.missing -> R.string.action_output_missing
                                else -> null
                            }
                            if (note != null) Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = colors.text2)
                        }
                    }
                    // Each chunk is its own bounded Text, so even a very large stored result stays
                    // fully reachable by scrolling; concatenation reproduces the exact output.
                    items(chunks.size, key = { "output-$it" }) { index ->
                        Text(
                            chunks[index],
                            style = LumynoidTheme.mono,
                            color = colors.text,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    // A final anchor reaches the tail even when the last chunk is taller than the viewport.
                    item(key = "output-end") { Spacer(Modifier.height(1.dp)) }
                }
            }
        }
    }
}

@Composable
private fun OutcomeFields(outcome: ToolOutcome) {
    outcome.target?.let { ToolField(R.string.tool_field_target, it) }
    outcome.exitCode?.let { ToolField(R.string.tool_field_exit_code, it.toString()) }
    for (source in outcome.sourceUrls) ToolField(R.string.tool_field_source, source)
}

@StringRes
internal fun ActionStatus.labelRes(): Int = when (this) {
    ActionStatus.SUCCEEDED -> R.string.action_status_succeeded
    ActionStatus.FAILED -> R.string.action_status_failed
    ActionStatus.UNCONFIRMED -> R.string.action_status_unconfirmed
    ActionStatus.DENIED_PREFLIGHT -> R.string.action_status_denied_preflight
    ActionStatus.DENIED_EXECUTION -> R.string.action_status_denied_execution
    ActionStatus.NOT_RUN_BATCH -> R.string.action_status_not_run_batch
    ActionStatus.APPROVAL_DENIED -> R.string.action_status_approval_denied
    ActionStatus.APPROVAL_EXPIRED -> R.string.action_status_approval_expired
    ActionStatus.APPROVAL_CANCELLED -> R.string.action_status_approval_cancelled
    ActionStatus.AWAITING_APPROVAL -> R.string.action_status_awaiting_approval
    ActionStatus.INTERRUPTED -> R.string.action_status_interrupted
    ActionStatus.CANCELLED -> R.string.action_status_cancelled
    ActionStatus.NO_RESULT -> R.string.action_status_no_result
    ActionStatus.PENDING -> R.string.action_status_pending
}

@Composable
private fun ActionStatus.color() = when (this) {
    ActionStatus.SUCCEEDED -> LumynoidTheme.colors.signalText
    ActionStatus.FAILED, ActionStatus.DENIED_PREFLIGHT, ActionStatus.DENIED_EXECUTION,
    ActionStatus.APPROVAL_DENIED, ActionStatus.APPROVAL_EXPIRED, ActionStatus.APPROVAL_CANCELLED,
    ActionStatus.INTERRUPTED, ActionStatus.CANCELLED, ActionStatus.NOT_RUN_BATCH,
    ActionStatus.NO_RESULT,
    -> LumynoidTheme.colors.error
    else -> LumynoidTheme.colors.text3
}
