package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.MemoryRefusal
import dev.lusalhi.lumynoid.core.MemoryWrite
import dev.lusalhi.lumynoid.core.ProjectMemoryLimits
import dev.lusalhi.lumynoid.core.ProjectMemoryPort
import dev.lusalhi.lumynoid.core.memorySha256

/** The project notes as the UI shows and changes them (AD-35). Everything here is plain text; no note is ever parsed as Markdown. */
internal enum class DiffKind {
    SAME, ADDED, REMOVED,

    /** Unchanged lines left out; [DiffLine.count] says how many. */
    GAP,

    /** Lines left out because the diff has too many rows; [DiffLine.count] says how many. */
    MORE,

    /** The two texts differ only in the line break at the end. */
    FINAL_NEWLINE,

    /** The file is empty (it was created empty, or an empty file was deleted). */
    EMPTY,
}

internal data class DiffLine(val kind: DiffKind, val text: String = "", val count: Int = 0)

/**
 * The most lines times lines the difference is computed for. A note is at most 16 KiB, but 16 thousand one-character lines would
 * need a table of 256 million cells; above this bound the diff does not look for what stayed and shows the whole old text as removed
 * and the whole new text as added.
 */
internal const val DIFF_CELL_LIMIT = 250_000L

/** Unchanged lines shown on each side of a change. */
internal const val DIFF_CONTEXT = 3

/** The most rows a diff gives, the last of them the count of the lines not shown. */
internal const val DIFF_MAX_ROWS = 200

/** The most characters of one line that are drawn. */
internal const val DIFF_LINE_CHARS = 500

/**
 * What the card of an update shows of [before] to [after] (null counts as no text): only the changed lines with [DIFF_CONTEXT]
 * unchanged ones around them, a [DiffKind.GAP] row for the unchanged lines between, at most [DIFF_MAX_ROWS] rows with a last
 * [DiffKind.MORE] row, and no line longer than [DIFF_LINE_CHARS] characters.
 */
internal fun memoryDiff(before: String?, after: String?): List<DiffLine> {
    val all = fullDiff(linesOf(before), linesOf(after))
    if (all.none { it.kind == DiffKind.ADDED || it.kind == DiffKind.REMOVED }) {
        if (before == after) return emptyList()
        return listOf(DiffLine(if ((before ?: "").isEmpty() && (after ?: "").isEmpty()) DiffKind.EMPTY else DiffKind.FINAL_NEWLINE))
    }
    val near = BooleanArray(all.size)
    for (i in all.indices) {
        if (all[i].kind != DiffKind.SAME) {
            for (j in maxOf(0, i - DIFF_CONTEXT)..minOf(all.lastIndex, i + DIFF_CONTEXT)) near[j] = true
        }
    }
    val rows = ArrayList<DiffLine>()
    var skipped = 0
    for (i in all.indices) {
        if (near[i]) {
            if (skipped > 0) rows += DiffLine(DiffKind.GAP, count = skipped)
            skipped = 0
            rows += all[i].copy(text = cutLine(all[i].text))
        } else {
            skipped++
        }
    }
    if (skipped > 0) rows += DiffLine(DiffKind.GAP, count = skipped)
    if (rows.size <= DIFF_MAX_ROWS) return rows
    val shown = rows.subList(0, DIFF_MAX_ROWS - 1)
    val left = rows.subList(DIFF_MAX_ROWS - 1, rows.size).sumOf { if (it.kind == DiffKind.GAP) it.count else 1 }
    return shown + DiffLine(DiffKind.MORE, count = left)
}

/** [text] cut to [DIFF_LINE_CHARS] characters with an ellipsis, never between the halves of a surrogate pair. */
internal fun cutLine(text: String): String {
    if (text.length <= DIFF_LINE_CHARS) return text
    val end = if (text[DIFF_LINE_CHARS - 1].isHighSurrogate()) DIFF_LINE_CHARS - 1 else DIFF_LINE_CHARS
    return text.substring(0, end) + "\u2026"
}

/** Every line of the two texts: the common start and end, then the longest common lines between. */
private fun fullDiff(old: List<String>, new: List<String>): List<DiffLine> {
    var start = 0
    while (start < old.size && start < new.size && old[start] == new[start]) start++
    var oldEnd = old.size
    var newEnd = new.size
    while (oldEnd > start && newEnd > start && old[oldEnd - 1] == new[newEnd - 1]) {
        oldEnd--
        newEnd--
    }
    val result = ArrayList<DiffLine>()
    for (i in 0 until start) result += DiffLine(DiffKind.SAME, old[i])
    val oldMid = old.subList(start, oldEnd)
    val newMid = new.subList(start, newEnd)
    if (oldMid.size.toLong() * newMid.size > DIFF_CELL_LIMIT) {
        oldMid.forEach { result += DiffLine(DiffKind.REMOVED, it) }
        newMid.forEach { result += DiffLine(DiffKind.ADDED, it) }
    } else {
        // lengths[i][j]: the longest common run of oldMid[i..] and newMid[j..].
        val lengths = Array(oldMid.size + 1) { IntArray(newMid.size + 1) }
        for (i in oldMid.indices.reversed()) {
            for (j in newMid.indices.reversed()) {
                lengths[i][j] = if (oldMid[i] == newMid[j]) lengths[i + 1][j + 1] + 1 else maxOf(lengths[i + 1][j], lengths[i][j + 1])
            }
        }
        var i = 0
        var j = 0
        while (i < oldMid.size && j < newMid.size) {
            when {
                oldMid[i] == newMid[j] -> { result += DiffLine(DiffKind.SAME, oldMid[i]); i++; j++ }
                lengths[i + 1][j] >= lengths[i][j + 1] -> result += DiffLine(DiffKind.REMOVED, oldMid[i++])
                else -> result += DiffLine(DiffKind.ADDED, newMid[j++])
            }
        }
        while (i < oldMid.size) result += DiffLine(DiffKind.REMOVED, oldMid[i++])
        while (j < newMid.size) result += DiffLine(DiffKind.ADDED, newMid[j++])
    }
    for (i in oldEnd until old.size) result += DiffLine(DiffKind.SAME, old[i])
    return result
}

private fun linesOf(text: String?): List<String> = if (text.isNullOrEmpty()) emptyList() else text.removeSuffix("\n").split('\n')

/** True when the card of [change] shows a diff that changes something. */
internal fun MemoryChange.isNoop() = before == after

/** What the card of an update offers about Undo. */
internal enum class UndoOffer {
    NONE,
    AVAILABLE,

    /** The file is still what the card wrote, but the earlier text is over 16 KiB, so the write back would be refused. */
    EARLIER_TOO_BIG,
}

/**
 * What the card of [change] offers about Undo, from the file as it is now ([current], null when it is not known): only while the
 * file is exactly what the update wrote (AD-35). An update that changed nothing has nothing to undo.
 */
internal fun undoOffer(change: MemoryChange, current: MemoryFileState?): UndoOffer {
    val after = change.after ?: return UndoOffer.NONE
    if (change.isNoop()) return UndoOffer.NONE
    if (current !is MemoryFileState.Present || current.sha256 != memorySha256(after)) return UndoOffer.NONE
    return if ((change.before?.encodeToByteArray()?.size ?: 0) > ProjectMemoryLimits.NOTE_BYTES) UndoOffer.EARLIER_TOO_BIG else UndoOffer.AVAILABLE
}

/** Why a write was refused, in words (one string for every place that says it), or null for a failure with no reason to give. */
internal fun MemoryRefusal.reasonRes(): Int? = when (this) {
    MemoryRefusal.CONTENT_TOO_BIG -> R.string.memory_editor_over_limit
    MemoryRefusal.NOT_REGULAR -> R.string.memory_refused_not_regular
    MemoryRefusal.NOT_UTF8 -> R.string.memory_refused_utf8
    MemoryRefusal.FILE_TOO_LARGE -> R.string.memory_refused_large
    MemoryRefusal.UNREADABLE -> R.string.memory_refused_unreadable
    MemoryRefusal.PROJECT_UNAVAILABLE -> R.string.memory_refused_unavailable
    MemoryRefusal.FAILED -> null
}

/** The words for a file the app does not edit, or null for a file it edits ([editable]). */
internal fun MemoryFileState.notEditableRes(): Int? = when (this) {
    is MemoryFileState.Unusable -> reason.reasonRes()
    is MemoryFileState.TooLarge -> MemoryRefusal.FILE_TOO_LARGE.reasonRes()
    is MemoryFileState.Present, MemoryFileState.Absent -> null
}

/** What an app write to a note came to, for the UI to word. */
internal sealed interface MemoryOutcome {
    data class Saved(val sha256: String?) : MemoryOutcome

    /** The file is not the version that was seen; [current] is what it is now. */
    data class Changed(val current: MemoryFileState) : MemoryOutcome

    data class Refused(val reason: MemoryRefusal) : MemoryOutcome
}

internal fun MemoryWrite.toOutcome(): MemoryOutcome = when (this) {
    is MemoryWrite.Written -> MemoryOutcome.Saved(sha256)
    is MemoryWrite.Changed -> MemoryOutcome.Changed(current)
    is MemoryWrite.Refused -> MemoryOutcome.Refused(reason)
}

/** Undo of [change]: the earlier text back (or the file gone), only when the file is still what the update wrote. */
internal suspend fun undoMemoryChange(port: ProjectMemoryPort, projectId: String, change: MemoryChange): MemoryOutcome {
    val file = MemoryFile.fromName(change.file) ?: return MemoryOutcome.Refused(MemoryRefusal.FAILED)
    val after = change.after ?: return MemoryOutcome.Refused(MemoryRefusal.FAILED)
    return port.write(projectId, file, change.before, memorySha256(after)).toOutcome()
}

/** The version a tab save checks against: the hash of the file the editor opened, null for a file that did not exist. */
internal fun MemoryFileState.openedVersion(): String? = (this as? MemoryFileState.Present)?.sha256

/** The text a tab editor starts with. */
internal fun MemoryFileState.editorText(): String = (this as? MemoryFileState.Present)?.text.orEmpty()

/** True for a file the tab can edit: one that exists as a small UTF-8 file, or does not exist. */
internal fun MemoryFileState.editable(): Boolean = this is MemoryFileState.Present || this == MemoryFileState.Absent

/** The tab's Save is on when the draft differs from what was opened and is within the limit of a note (AD-35). */
internal fun canSaveMemory(draft: String, opened: MemoryFileState): Boolean =
    draft != opened.editorText() && draft.encodeToByteArray().size <= ProjectMemoryLimits.NOTE_BYTES

internal fun memoryBytes(text: String): Int = text.encodeToByteArray().size

/** Saves the tab's [draft] of [file], checked against the file as the editor opened it. */
internal suspend fun saveMemoryNote(
    port: ProjectMemoryPort, projectId: String, file: MemoryFile, draft: String, opened: MemoryFileState,
): MemoryOutcome = port.write(projectId, file, draft, opened.openedVersion()).toOutcome()
