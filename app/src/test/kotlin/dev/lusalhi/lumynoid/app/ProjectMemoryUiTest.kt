package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.MemoryChange
import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.MemoryRefusal
import dev.lusalhi.lumynoid.core.MemoryWrite
import dev.lusalhi.lumynoid.core.ProjectMemory
import dev.lusalhi.lumynoid.core.ProjectMemoryPort
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.memorySha256
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun present(text: String) = MemoryFileState.Present(text, text.encodeToByteArray().size.toLong(), memorySha256(text))

/** A port that records the writes it is given and answers with the one it was told to. */
private class RecordingPort(var answer: MemoryWrite) : ProjectMemoryPort {
    val writes = mutableListOf<List<Any?>>()
    override suspend fun read(projectId: String): ProjectMemory? = null
    override suspend fun write(projectId: String, file: MemoryFile, content: String?, expectedSha256: String?): MemoryWrite {
        writes += listOf(projectId, file, content, expectedSha256)
        return answer
    }
}

/** The diff, Undo and Save logic of the project notes (AD-35). */
class ProjectMemoryUiTest {
    private fun kinds(before: String?, after: String?) = memoryDiff(before, after).map {
        it.kind.name.first() + if (it.kind == DiffKind.GAP || it.kind == DiffKind.MORE) it.count.toString() else it.text
    }

    private fun numbered(count: Int, prefix: String = "line") = (1..count).joinToString("\n") { "$prefix $it" }

    @Test
    fun aDiffShowsWhatStayedWhatWentAndWhatCame() {
        assertEquals(listOf("Sa", "Rb", "Ax", "Sc"), kinds("a\nb\nc", "a\nx\nc"))
        assertEquals(listOf("Aone", "Atwo"), kinds(null, "one\ntwo\n"))
        assertEquals(listOf("Rone"), kinds("one", ""))
        assertEquals(emptyList<String>(), kinds("a\nb", "a\nb"))
        assertEquals(listOf("Sa", "Ab", "Sc", "Rd", "Se"), kinds("a\nc\nd\ne", "a\nb\nc\ne"))
        assertEquals(emptyList<String>(), kinds(null, null))
    }

    @Test
    fun onlyTheChangedLinesAndThreeAroundThemAreShownWithAGapRowForTheRest() {
        val before = numbered(40)
        assertEquals(
            listOf("G16", "Sline 17", "Sline 18", "Sline 19", "Rline 20", "Achanged", "Sline 21", "Sline 22", "Sline 23", "G17"),
            kinds(before, before.replace("line 20", "changed")),
        )
        // Two changes far apart have a gap between them.
        assertEquals(
            listOf(
                "G1", "Sline 2", "Sline 3", "Sline 4", "Rline 5", "Aa", "Sline 6", "Sline 7", "Sline 8", "G23",
                "Sline 32", "Sline 33", "Sline 34", "Rline 35", "Ab", "Sline 36", "Sline 37", "Sline 38", "G2",
            ),
            kinds(before, before.replace("line 5", "a").replace("line 35", "b")),
        )
        // Two close ones share their lines and have no gap between them.
        assertEquals(
            listOf(
                "G1", "Sline 2", "Sline 3", "Sline 4", "Rline 5", "Aa", "Sline 6", "Sline 7", "Rline 8", "Ab",
                "Sline 9", "Sline 10", "Sline 11", "G29",
            ),
            kinds(before, before.replace("line 5", "a").replace("line 8", "b")),
        )
    }

    private fun DiffLine.represents() = if (kind == DiffKind.GAP) count else 1

    @Test
    fun aDiffHasAtMost200RowsAndTheLastOneSaysHowManyLinesAreNotShown() {
        val rows = memoryDiff(numbered(500, "old"), numbered(500, "new"))
        assertEquals(DIFF_MAX_ROWS, rows.size)
        assertEquals(DiffKind.MORE, rows.last().kind)
        // 1,000 changed lines in all (500 removed, 500 added); 199 rows are shown.
        assertEquals(1_000 - (DIFF_MAX_ROWS - 1), rows.last().count)
        assertTrue(rows.dropLast(1).all { it.kind == DiffKind.REMOVED })

        // Rows that are gaps count the lines they stand for: 50 changes make 50 + 50 changed lines and 350 unchanged ones.
        val many = memoryDiff(numbered(400, "keep"), (1..400).joinToString("\n") { if (it % 8 == 0) "new $it" else "keep $it" })
        assertEquals(DIFF_MAX_ROWS, many.size)
        assertEquals(DiffKind.MORE, many.last().kind)
        assertTrue(many.any { it.kind == DiffKind.GAP })
        assertEquals(450, many.dropLast(1).sumOf { it.represents() } + many.last().count)
    }

    @Test
    fun aLineOfMoreThan500CharactersIsCutWithAnEllipsisNeverBetweenTheHalvesOfASurrogatePair() {
        val long = "a".repeat(600)
        assertEquals("a".repeat(500) + "\u2026", cutLine(long))
        assertEquals(long.take(500), cutLine(long.take(500)))
        // 499 characters and then a pair: the cut at 500 would split it.
        val pair = "a".repeat(499) + "\uD83D\uDE00" + "b".repeat(50)
        assertEquals("a".repeat(499) + "\u2026", cutLine(pair))
        val row = memoryDiff(null, long).single()
        assertEquals(501, row.text.length)
    }

    @Test
    fun aChangeOfOnlyTheFinalLineBreakAndAnEmptyNewFileHaveAPlainLine() {
        assertEquals(listOf("F"), kinds("a\nb", "a\nb\n"))
        assertEquals(listOf("F"), kinds("a\nb\n", "a\nb"))
        assertEquals(listOf("E"), kinds(null, ""))
        assertEquals(listOf("E"), kinds("", null))
        assertEquals(emptyList<String>(), kinds("same\n", "same\n"))
    }

    @Test
    fun aDiffAboveTheCellBoundShowsTheMiddleAsRemovedThenAddedAndNeverBuildsTheTable() {
        val old = numbered(700, "old")
        val new = numbered(700, "new")
        assertTrue(700L * 700 > DIFF_CELL_LIMIT)
        val diff = memoryDiff("same\n$old\nend", "same\n$new\nend")
        // The middle is removed and then added: all of it is there, and cut to the rows that are allowed.
        assertEquals(DIFF_MAX_ROWS, diff.size)
        assertEquals(DiffKind.SAME, diff.first().kind)
        assertEquals(DiffKind.REMOVED, diff[1].kind)
        assertEquals(DiffKind.MORE, diff.last().kind)
        assertTrue(diff.none { it.kind == DiffKind.ADDED })

        // 16 thousand one-character lines: the worst case of a 16 KiB note finishes at once.
        val worst = memoryDiff((0 until 8_000).joinToString("\n") { "a" }, (0 until 8_000).joinToString("\n") { "b" })
        assertEquals(DIFF_MAX_ROWS, worst.size)
        assertEquals(16_000 - (DIFF_MAX_ROWS - 1), worst.last().count)
    }

    private fun undoAvailable(change: MemoryChange, current: MemoryFileState?) = undoOffer(change, current) == UndoOffer.AVAILABLE

    @Test
    fun undoIsOfferedOnlyWhileTheFileIsWhatTheCardWrote() {
        val change = MemoryChange("MEMORY.md", "old", "new")
        assertTrue(undoAvailable(change, present("new")))
        assertFalse("the shell changed it", undoAvailable(change, present("new and more")))
        assertFalse("another update came after", undoAvailable(change, present("old")))
        assertFalse(undoAvailable(change, MemoryFileState.Absent))
        assertFalse(undoAvailable(change, MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8, memorySha256("new"))))
        assertFalse(undoAvailable(change, null))

        assertFalse("nothing changed", undoAvailable(MemoryChange("MEMORY.md", "same", "same"), present("same")))
        assertTrue(MemoryChange("MEMORY.md", "same", "same").isNoop())
        assertTrue("a created file is undone by deleting it", undoAvailable(MemoryChange("MEMORY.md", null, "new"), present("new")))
        assertFalse("a deleted file has nothing to undo", undoAvailable(MemoryChange("MEMORY.md", "old", null), MemoryFileState.Absent))

        val big = "x".repeat(16 * 1024 + 1)
        assertFalse("the earlier text could not be written back", undoAvailable(MemoryChange("MEMORY.md", big, "new"), present("new")))
        assertTrue(undoAvailable(MemoryChange("MEMORY.md", "x".repeat(16 * 1024), "new"), present("new")))
    }

    @Test
    fun undoWritesTheEarlierTextAgainstTheHashOfWhatTheCardWrote() = runTest {
        val port = RecordingPort(MemoryWrite.Written("new", memorySha256("old")))
        assertEquals(MemoryOutcome.Saved(memorySha256("old")), undoMemoryChange(port, "p1", MemoryChange("PROGRESS.md", "old", "new")))
        assertEquals(listOf(listOf("p1", MemoryFile.PROGRESS, "old", memorySha256("new"))), port.writes)

        // A created file is deleted.
        undoMemoryChange(port, "p1", MemoryChange("MEMORY.md", null, "new"))
        assertEquals(listOf("p1", MemoryFile.MEMORY, null, memorySha256("new")), port.writes.last())
    }

    @Test
    fun aLateUndoOfAFileThatChangedChangesNothingAndSaysSo() = runTest {
        val port = RecordingPort(MemoryWrite.Changed(present("by the shell")))
        val outcome = undoMemoryChange(port, "p1", MemoryChange("MEMORY.md", "old", "new"))
        assertEquals(MemoryOutcome.Changed(present("by the shell")), outcome)
        assertEquals(MemoryOutcome.Refused(MemoryRefusal.FAILED), undoMemoryChange(port, "p1", MemoryChange("OTHER.md", "a", "b")))
        assertEquals(1, port.writes.size)
    }

    @Test
    fun saveIsOnlyOnForAChangedDraftWithinTheLimit() {
        val opened = present("kept")
        assertFalse(canSaveMemory("kept", opened))
        assertTrue(canSaveMemory("kept more", opened))
        assertTrue("an empty draft is saved as an empty file", canSaveMemory("", opened))
        assertFalse("a missing file and an empty draft are the same", canSaveMemory("", MemoryFileState.Absent))
        assertTrue(canSaveMemory("x", MemoryFileState.Absent))
        assertTrue(canSaveMemory("é".repeat(8_192), opened))
        assertFalse(canSaveMemory("é".repeat(8_193), opened))
        assertEquals(16_386, memoryBytes("é".repeat(8_193)))
    }

    @Test
    fun aSaveChecksAgainstTheFileTheEditorOpenedAndAMissingFileMustStayMissing() = runTest {
        val port = RecordingPort(MemoryWrite.Written(null, memorySha256("x")))
        saveMemoryNote(port, "p1", MemoryFile.MEMORY, "x", MemoryFileState.Absent)
        assertEquals(listOf("p1", MemoryFile.MEMORY, "x", null), port.writes.last())
        saveMemoryNote(port, "p1", MemoryFile.PROGRESS, "y", present("kept"))
        assertEquals(listOf("p1", MemoryFile.PROGRESS, "y", memorySha256("kept")), port.writes.last())

        port.answer = MemoryWrite.Changed(present("someone else"))
        val outcome = saveMemoryNote(port, "p1", MemoryFile.PROGRESS, "y", present("kept"))
        // The draft is the caller's to keep; the outcome carries the file as it is now.
        assertEquals(MemoryOutcome.Changed(present("someone else")), outcome)
        port.answer = MemoryWrite.Refused(MemoryRefusal.PROJECT_UNAVAILABLE)
        assertEquals(MemoryOutcome.Refused(MemoryRefusal.PROJECT_UNAVAILABLE), saveMemoryNote(port, "p1", MemoryFile.MEMORY, "x", MemoryFileState.Absent))
    }

    @Test
    fun onlyAFileTheAppCanReadAsASmallUtf8FileIsEditable() {
        assertTrue(present("x").editable())
        assertTrue(MemoryFileState.Absent.editable())
        assertFalse(MemoryFileState.TooLarge(900_000, "head").editable())
        assertFalse(MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR).editable())
        assertFalse(MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8, "abc").editable())
        assertEquals("", MemoryFileState.Absent.editorText())
        assertEquals("kept", present("kept").editorText())
    }

    @Test
    fun anEarlierNoteOverTheLimitIsToldWhileTheFileIsStillWhatTheCardWrote() {
        val big = "x".repeat(16 * 1024 + 1)
        val change = MemoryChange("MEMORY.md", big, "new")
        assertEquals(UndoOffer.EARLIER_TOO_BIG, undoOffer(change, present("new")))
        assertEquals("a file that changed since says nothing", UndoOffer.NONE, undoOffer(change, present("newer")))
        assertEquals(UndoOffer.AVAILABLE, undoOffer(MemoryChange("MEMORY.md", "old", "new"), present("new")))
        assertEquals(UndoOffer.NONE, undoOffer(MemoryChange("MEMORY.md", "old", null), MemoryFileState.Absent))
    }

    @Test
    fun everyRefusalWithAReasonHasItsOwnWordsAndAFailureHasNone() {
        val reasons = MemoryRefusal.entries.filter { it != MemoryRefusal.FAILED }.map { it.reasonRes() }
        assertTrue(reasons.all { it != null })
        assertEquals(reasons.size, reasons.toSet().size)
        assertEquals(R.string.memory_refused_not_regular, MemoryRefusal.NOT_REGULAR.reasonRes())
        assertEquals(R.string.memory_refused_unavailable, MemoryRefusal.PROJECT_UNAVAILABLE.reasonRes())
        assertNull(MemoryRefusal.FAILED.reasonRes())
    }

    @Test
    fun aFileTheTabCannotEditGivesTheSameWordsTheRefusalGives() {
        assertNull(present("x").notEditableRes())
        assertNull(MemoryFileState.Absent.notEditableRes())
        assertEquals(R.string.memory_refused_large, MemoryFileState.TooLarge(900_000, "head").notEditableRes())
        assertEquals(R.string.memory_refused_utf8, MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8, "abc").notEditableRes())
        assertEquals(R.string.memory_refused_not_regular, MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR).notEditableRes())
        assertEquals(R.string.memory_refused_unreadable, MemoryFileState.Unusable(MemoryRefusal.UNREADABLE).notEditableRes())
    }

    @Test
    fun theUpdateCardHasATitleAnIconAndAKeyTheCardListKnows() {
        assertTrue(MEMORY_UPDATE_CARD in TOOL_CARD_KEYS)
        assertEquals(R.string.tool_memory_update, toolTitle(UiText(MEMORY_UPDATE_CARD)))
        assertTrue(toolIcon(MEMORY_UPDATE_CARD) != TOOL_ICON_DEFAULT)
    }
}
