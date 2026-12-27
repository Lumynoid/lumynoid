package dev.lusalhi.lumynoid.app

/** One earlier exit of this app's main process, as `ApplicationExitInfo` reports it. */
internal class ExitRecord(val lowMemory: Boolean, val timestampMillis: Long, val stateSummary: ByteArray?)

/**
 * What to show at start: [processCount] is the number of background processes a memory kill stopped (null: nothing to
 * show), and [handledUpTo] is the newest low-memory exit now dealt with, to be stored so it is never offered again.
 */
internal data class MemoryKillDecision(val processCount: Int?, val handledUpTo: Long)

/** The process state summary the registry keeps set (API 30+): the number of RUNNING background processes, as text. */
internal fun processSummaryOf(runningCount: Int): ByteArray = runningCount.toString().encodeToByteArray()

/** The count a [processSummaryOf] summary carries; an unset or unreadable summary means no processes. */
internal fun runningCountOf(summary: ByteArray?): Int = summary?.decodeToString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0

/**
 * The newest low-memory exit that had background processes running and is newer than [lastHandled] decides the notice
 * (AD-29). A low-memory exit with no processes shows nothing, but counts as handled, so it is not looked at again.
 */
internal fun memoryKillDecision(exits: List<ExitRecord>, lastHandled: Long): MemoryKillDecision {
    val fresh = exits.filter { it.lowMemory && it.timestampMillis > lastHandled }
    val handledUpTo = fresh.maxOfOrNull { it.timestampMillis } ?: lastHandled
    val newest = fresh.filter { runningCountOf(it.stateSummary) > 0 }.maxByOrNull { it.timestampMillis }
    return MemoryKillDecision(newest?.let { runningCountOf(it.stateSummary) }, handledUpTo)
}

/** What the foreground service must do for the current state of tasks and background processes (AD-29). */
internal data class ForegroundPlan(
    /** Foreground with a wake lock: a task, a handoff or a settling approval is active, a process is RUNNING, or a sign-in waits. */
    val foreground: Boolean,
    /**
     * A task, a handoff or a settling approval is active, so the notification is the task one (channel `task_running`). Otherwise it is
     * the `background_process` one, or, when only a sign-in waits, one of its own on the task channel.
     */
    val taskActive: Boolean,
    val runningProcesses: Int,
    /** A connector's sign-in waits for the browser, which brings its answer to this process (AD-38). */
    val signingIn: Boolean = false,
)

internal fun foregroundPlan(
    activeHandoffs: Int,
    busy: Boolean,
    hasUnsettledApprovals: Boolean,
    runningProcesses: Int,
    signingIn: Boolean = false,
): ForegroundPlan {
    val taskActive = activeHandoffs > 0 || busy || hasUnsettledApprovals
    return ForegroundPlan(taskActive || runningProcesses > 0 || signingIn, taskActive, runningProcesses, signingIn)
}
