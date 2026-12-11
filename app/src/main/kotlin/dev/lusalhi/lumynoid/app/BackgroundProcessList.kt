package dev.lusalhi.lumynoid.app

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.ProcessStatus
import dev.lusalhi.lumynoid.core.StopReason

/** The latest output of one background process, as the registry's log tail gives it (read-only, AD-24). */
internal data class ProcessLogTail(val processId: String, val text: String)

/** What the one-line strip above the status row says: how many processes of the chat run, or how many ended. */
internal sealed interface ProcessStrip {
    data class Running(val count: Int) : ProcessStrip

    data class Ended(val count: Int) : ProcessStrip
}

/** The open chat's entries of the registry, in start order; another chat's processes never show (none while no chat is open). */
internal fun processesOf(all: List<BackgroundProcess>, chatId: String?): List<BackgroundProcess> =
    if (chatId == null) emptyList() else all.filter { it.conversationId == chatId }

/** How many of [processes] are RUNNING. */
internal fun runningCount(processes: List<BackgroundProcess>): Int = processes.count { it.status is ProcessStatus.Running }

/** The strip for a chat's processes, or null when it has none: the strip is only shown when there is something to list. */
internal fun processStrip(processes: List<BackgroundProcess>): ProcessStrip? {
    if (processes.isEmpty()) return null
    val running = runningCount(processes)
    return if (running > 0) ProcessStrip.Running(running) else ProcessStrip.Ended(processes.size)
}

/** A status line of a process: a string resource and the exit code it names, if any. */
internal data class ProcessStatusLabel(@StringRes val res: Int, val code: Int? = null)

internal fun processStatusLabel(status: ProcessStatus): ProcessStatusLabel = when (status) {
    ProcessStatus.Running -> ProcessStatusLabel(R.string.process_status_running)
    is ProcessStatus.Exited -> ProcessStatusLabel(R.string.process_status_exited, status.code)
    is ProcessStatus.Stopped -> ProcessStatusLabel(
        when (status.reason) {
            StopReason.USER -> R.string.process_status_stopped_user
            StopReason.AGENT -> R.string.process_status_stopped_agent
            StopReason.CHAT_DELETED -> R.string.process_status_stopped_chat_deleted
            StopReason.PROJECT_DELETED -> R.string.process_status_stopped_project_deleted
            StopReason.KILLED_BY_SYSTEM -> R.string.process_status_stopped_system
        },
    )
}

/** Only a running process can be stopped; an ended one has nothing left to stop. */
internal fun canStopProcess(process: BackgroundProcess): Boolean = process.status is ProcessStatus.Running

/**
 * The port to preview for [processId], or null. The process must be one of the open chat [chatId], RUNNING, and have declared
 * a port; another chat's process, an ended one and one without a port all give null (AD-29).
 */
internal fun serverPreviewPort(all: List<BackgroundProcess>, chatId: String?, processId: String): Int? {
    if (chatId == null) return null
    return all.firstOrNull { it.processId == processId && it.conversationId == chatId }?.let(::runningPort)
}

/** The declared port of [processId] if it is RUNNING, whatever chat it belongs to; for the main process's own answer. */
internal fun runningServerPort(all: List<BackgroundProcess>, processId: String): Int? =
    all.firstOrNull { it.processId == processId }?.let(::runningPort)

private fun runningPort(process: BackgroundProcess): Int? =
    process.port?.takeIf { process.status is ProcessStatus.Running && it in 1..65535 }

/** The one-line strip: a dot, how many processes run (or ended) and a chevron. Tapping opens the list. */
@Composable
internal fun ProcessStripRow(strip: ProcessStrip, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    val running = strip is ProcessStrip.Running
    val label = when (strip) {
        is ProcessStrip.Running -> pluralStringResource(R.plurals.process_strip_running, strip.count, strip.count)
        is ProcessStrip.Ended -> stringResource(R.string.process_strip_ended, strip.count)
    }
    val description = stringResource(R.string.process_strip_description)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(7.dp).background(if (running) colors.signal else colors.text3, CircleShape))
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = if (running) colors.text else colors.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = colors.text3)
    }
}

/**
 * This chat's background processes, in start order: command, status, declared port and Stop while running. A row opens to
 * the full command and the latest output as selectable text. It is a list, not a terminal: nothing can be typed into a
 * process (AD-24, AD-29). [onWatchLog] names the open row (null when none), so the output is only read while it is shown.
 */
@Composable
internal fun BackgroundProcessSheet(
    processes: List<BackgroundProcess>,
    chatId: String?,
    log: ProcessLogTail?,
    onStop: (String) -> Unit,
    onPreview: (String) -> Unit,
    onWatchLog: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(expandedId) { onWatchLog(expandedId) }
    DisposableEffect(Unit) { onDispose { onWatchLog(null) } }
    LumynoidBottomSheet(onDismiss) {
        Text(
            stringResource(R.string.process_sheet_title),
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = (-0.22).sp),
            color = colors.text,
            modifier = Modifier.padding(top = 10.dp, bottom = 12.dp),
        )
        Column(Modifier.padding(bottom = 30.dp)) {
            processes.forEachIndexed { index, process ->
                if (index > 0) HorizontalDivider(thickness = 1.dp, color = colors.border)
                ProcessRow(
                    process = process,
                    expanded = expandedId == process.processId,
                    log = log?.takeIf { it.processId == process.processId },
                    onToggle = { expandedId = if (expandedId == process.processId) null else process.processId },
                    previewable = serverPreviewPort(processes, chatId, process.processId) != null,
                    onPreview = { onPreview(process.processId) },
                    onStop = { onStop(process.processId) },
                )
            }
        }
    }
}

@Composable
private fun ProcessRow(
    process: BackgroundProcess,
    expanded: Boolean,
    log: ProcessLogTail?,
    previewable: Boolean,
    onToggle: () -> Unit,
    onPreview: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val status = processStatusLabel(process.status)
    val statusText = if (status.code != null) stringResource(status.res, status.code) else stringResource(status.res)
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(
                Modifier.weight(1f).clickable(role = Role.Button, onClick = onToggle),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        process.command,
                        style = LumynoidTheme.mono,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    ExpandChevron(expanded, 16.dp, colors.text3)
                }
                val port = process.port?.let { stringResource(R.string.process_port, it) }
                Text(
                    listOfNotNull(statusText, port).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (process.status is ProcessStatus.Running) colors.signalText else colors.text2,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (previewable) SmallPill(stringResource(R.string.process_preview), onPreview)
                if (canStopProcess(process)) SmallPill(stringResource(R.string.process_stop), onStop)
            }
        }
        ExpandableSection(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectionContainer {
                    Text(process.command, style = LumynoidTheme.mono, color = colors.text2)
                }
                ProcessLogBox(log?.text.orEmpty())
            }
        }
    }
}

/** The latest output: read-only monospace text that stays selectable and follows the end until the user scrolls up. */
@Composable
private fun ProcessLogBox(text: String) {
    val colors = LumynoidTheme.colors
    val scroll = rememberScrollState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress }.collect { if (!it) follow = scroll.value >= scroll.maxValue - 8 }
    }
    // Follows the laid-out height, not the text: the new text is not measured yet when it arrives.
    LaunchedEffect(scroll) { snapshotFlow { scroll.maxValue }.collect { if (follow) scroll.scrollTo(it) } }
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 240.dp)
            .background(colors.fill, MaterialTheme.shapes.small)
            .verticalScroll(scroll)
            .padding(12.dp),
    ) {
        SelectionContainer {
            Text(
                text.ifEmpty { stringResource(R.string.process_log_empty) },
                style = LumynoidTheme.mono.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = if (text.isEmpty()) colors.text3 else colors.text,
            )
        }
    }
}
