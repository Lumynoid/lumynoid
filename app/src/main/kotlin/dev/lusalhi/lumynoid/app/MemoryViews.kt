package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.ProjectMemory
import dev.lusalhi.lumynoid.core.ProjectMemoryLimits
import java.text.NumberFormat

/** The card key of `memory_update`; the log keeps it as the call's description key. */
internal const val MEMORY_UPDATE_CARD = "memory_update"

/** What a card of the chat needs of the project's notes (AD-35): the files as they are now, and what Undo does. */
internal class MemoryUi(val files: ProjectMemory?, val onUndo: (MemoryChange) -> Unit)

/**
 * What an update of a note changed, as plain text lines (never Markdown), and Undo while the file is still what the update wrote.
 * With no [memory] (the log) it shows the difference only.
 */
@Composable
internal fun MemoryChangeBlock(change: MemoryChange, memory: MemoryUi?) {
    val colors = LumynoidTheme.colors
    val lines = remember(change) { memoryDiff(change.before, change.after) }
    val file = MemoryFile.fromName(change.file)
    val undo = if (memory != null && file != null) undoOffer(change, memory.files?.get(file)) else UndoOffer.NONE
    Column(
        Modifier.fillMaxWidth().border(1.dp, colors.border, LumynoidShapes.card).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(change.file, Modifier.weight(1f), style = LumynoidTheme.mono.copy(fontSize = 12.5.sp), color = colors.text2)
            if (change.before == null) {
                Text(stringResource(R.string.memory_created), style = MaterialTheme.typography.labelSmall, color = colors.text3)
            }
        }
        if (change.isNoop()) {
            Text(stringResource(R.string.memory_diff_unchanged), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        } else {
            SelectionContainer(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                Column {
                    for (line in lines) {
                        val note = when (line.kind) {
                            DiffKind.GAP -> pluralStringResource(R.plurals.memory_diff_gap, line.count, line.count)
                            DiffKind.MORE -> pluralStringResource(R.plurals.memory_diff_more, line.count, line.count)
                            DiffKind.FINAL_NEWLINE -> stringResource(R.string.memory_diff_final_newline)
                            DiffKind.EMPTY -> stringResource(R.string.memory_diff_empty)
                            else -> null
                        }
                        if (note != null) {
                            Text(note, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = colors.text3)
                            continue
                        }
                        val (mark, color, background) = when (line.kind) {
                            DiffKind.ADDED -> Triple("+ ", colors.signalText, colors.signalSoft)
                            DiffKind.REMOVED -> Triple("- ", colors.error, colors.errorSoft)
                            else -> Triple("  ", colors.text2, colors.bg)
                        }
                        Text(
                            mark + line.text,
                            Modifier.fillMaxWidth().background(background),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = LumynoidTheme.monoFamily,
                            color = color,
                        )
                    }
                }
            }
        }
        when (undo) {
            UndoOffer.AVAILABLE -> SmallPill(stringResource(R.string.memory_undo), onClick = { memory?.onUndo?.invoke(change) })
            UndoOffer.EARLIER_TOO_BIG ->
                Text(stringResource(R.string.memory_undo_too_big), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            UndoOffer.NONE -> Unit
        }
    }
}

private fun MemoryFile.titleRes() = if (this == MemoryFile.MEMORY) R.string.memory_file_memory_title else R.string.memory_file_progress_title

private fun MemoryFile.helpRes() = if (this == MemoryFile.MEMORY) R.string.memory_file_memory_help else R.string.memory_file_progress_help

/** The notes of a project once they have been read: [files] is null when the read failed. */
internal class MemoryTabState(val files: ProjectMemory?)

/**
 * The two files of a project as cards; a tap opens the editor. [state] is null while the notes are still being read, which shows
 * nothing, and has no files when the read failed, which shows the error with a retry.
 */
@Composable
internal fun MemoryTab(state: MemoryTabState?, onRefresh: () -> Unit, onEdit: (MemoryFile, MemoryFileState) -> Unit) {
    val colors = LumynoidTheme.colors
    if (state == null) return
    val files = state.files
    if (files == null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.memory_unreadable), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, color = colors.text3,
            )
            SmallPill(stringResource(R.string.memory_retry), onRefresh)
        }
        return
    }
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (file in MemoryFile.entries) MemoryFileCard(file, files[file], onClick = { onEdit(file, files[file]) })
    }
}

@Composable
private fun MemoryFileCard(file: MemoryFile, state: MemoryFileState, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val number = remember { NumberFormat.getIntegerInstance() }
    val cannotEdit = state.notEditableRes()
    val text = (state as? MemoryFileState.Present)?.text.orEmpty()
    val size = (state as? MemoryFileState.Present)?.sizeBytes ?: 0L
    Column(
        Modifier.fillMaxWidth()
            .background(colors.bg, LumynoidShapes.card)
            .border(1.dp, colors.border, LumynoidShapes.card)
            .clickable(enabled = cannotEdit == null, role = Role.Button, onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LucideIcon(R.drawable.ic_lucide_file_text, contentDescription = null, size = 18.dp, tint = colors.text)
            Text(
                stringResource(file.titleRes()), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.text,
            )
            if (state is MemoryFileState.Present) {
                Text(
                    stringResource(
                        R.string.memory_file_size, number.format(size), number.format(ProjectMemoryLimits.NOTE_BYTES),
                    ),
                    style = LumynoidTheme.mono.copy(fontSize = 12.sp), color = if (size > ProjectMemoryLimits.NOTE_BYTES) colors.error else colors.text3,
                )
            }
            if (cannotEdit == null) LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = colors.text3)
        }
        Text(stringResource(file.helpRes()), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        // Plain text: a note is the agent's or the shell's text, so it is never read as Markdown.
        Text(
            cannotEdit?.let { stringResource(it) } ?: text.ifBlank { stringResource(R.string.memory_file_empty) },
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            color = if (cannotEdit == null && text.isNotBlank()) colors.text2 else colors.text3,
            maxLines = 5,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The full-screen editor of one note. Save is off when nothing changed or the draft is over 16 KiB. When the file changed after the
 * editor opened it, nothing is saved and the draft stays, with a way to load the current file (AD-35).
 */
@Composable
internal fun MemoryEditor(
    file: MemoryFile,
    initial: MemoryFileState,
    onSave: (String, MemoryFileState, (MemoryOutcome) -> Unit) -> Unit,
    onClose: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var opened by remember { mutableStateOf(initial) }
    var draft by remember { mutableStateOf(initial.editorText()) }
    var saving by remember { mutableStateOf(false) }
    var conflict by remember { mutableStateOf<MemoryFileState?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val bytes = memoryBytes(draft)
    val overLimit = bytes > ProjectMemoryLimits.NOTE_BYTES
    val number = remember { NumberFormat.getIntegerInstance() }
    BackHandler(enabled = !saving, onBack = onClose)

    Column(
        Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding().imePadding()
            .padding(horizontal = 20.dp),
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            LumynoidIconButton(
                R.drawable.ic_lucide_x, stringResource(R.string.conversation_cancel), onClose,
                modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp, enabled = !saving,
            )
            Spacer(Modifier.weight(1f))
            PrimaryButton(
                stringResource(R.string.conversation_save),
                onClick = {
                    if (saving || conflict != null || !canSaveMemory(draft, opened)) return@PrimaryButton
                    saving = true
                    failure = null
                    onSave(draft, opened) { outcome ->
                        saving = false
                        when (outcome) {
                            is MemoryOutcome.Saved -> onClose()
                            is MemoryOutcome.Changed -> conflict = outcome.current
                            is MemoryOutcome.Refused -> failure = outcome.reason.reasonRes() ?: R.string.memory_editor_save_failed
                        }
                    }
                },
                enabled = !saving && conflict == null && canSaveMemory(draft, opened),
            )
        }
        Text(
            stringResource(file.titleRes()), Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.headlineMedium, color = colors.text,
        )
        Text(
            stringResource(file.helpRes()), Modifier.padding(top = 8.dp, bottom = 16.dp),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text2,
        )
        OnboardingField(
            label = stringResource(R.string.memory_editor_label),
            value = draft,
            onValueChange = { draft = it; failure = null },
            mono = true,
            keyboardOptions = SentenceKeyboard,
            errorText = when {
                // A file the tab cannot edit is not offered as the new text: the draft stays and the reason is told.
                conflict != null -> stringResource(conflict?.notEditableRes() ?: R.string.memory_editor_changed)
                overLimit -> stringResource(R.string.memory_editor_over_limit)
                failure != null -> stringResource(checkNotNull(failure))
                else -> null
            },
            enabled = !saving,
            minLines = 3,
            fill = true,
            modifier = Modifier.weight(1f),
        )
        conflict?.takeIf { it.editable() }?.let { current ->
            SmallPill(
                stringResource(R.string.memory_editor_load_current),
                onClick = {
                    draft = current.editorText()
                    opened = current
                    conflict = null
                },
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        Text(
            stringResource(R.string.memory_editor_count, number.format(bytes), number.format(ProjectMemoryLimits.NOTE_BYTES)),
            Modifier.padding(top = 8.dp),
            style = LumynoidTheme.mono.copy(fontSize = 12.sp),
            color = if (overLimit) colors.error else colors.text3,
        )
        Spacer(Modifier.height(16.dp))
    }
}
