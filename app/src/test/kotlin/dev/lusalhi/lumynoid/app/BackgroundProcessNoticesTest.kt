package dev.lusalhi.lumynoid.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundProcessNoticesTest {
    private fun exit(lowMemory: Boolean, at: Long, running: Int?) =
        ExitRecord(lowMemory, at, running?.let(::processSummaryOf))

    @Test
    fun theSummaryCarriesTheRunningCountAndAnUnsetOneMeansNone() {
        assertEquals(3, runningCountOf(processSummaryOf(3)))
        assertEquals(0, runningCountOf(null))
        assertEquals(0, runningCountOf(byteArrayOf(0xFF.toByte(), 1)))
        assertEquals(0, runningCountOf("-2".encodeToByteArray()))
    }

    @Test
    fun theNewestLowMemoryExitWithProcessesNewerThanTheLastHandledOneShowsItsCount() {
        val decision = memoryKillDecision(
            listOf(exit(true, 100, 1), exit(true, 300, 4), exit(false, 400, 5), exit(true, 200, 2)), lastHandled = 0,
        )
        assertEquals(4, decision.processCount)
        assertEquals(300, decision.handledUpTo)
    }

    @Test
    fun anExitAlreadyHandledOrWithoutProcessesOrForAnotherReasonShowsNothing() {
        assertNull(memoryKillDecision(listOf(exit(true, 300, 4)), lastHandled = 300).processCount)
        assertEquals(300, memoryKillDecision(listOf(exit(true, 300, 4)), lastHandled = 300).handledUpTo)
        // No summary was set, or it said zero: nothing was running.
        assertNull(memoryKillDecision(listOf(exit(true, 300, null)), 0).processCount)
        assertNull(memoryKillDecision(listOf(exit(true, 300, 0)), 0).processCount)
        // Not a low-memory exit: not handled either, since it is none of this notice's business.
        val other = memoryKillDecision(listOf(exit(false, 300, 4)), lastHandled = 50)
        assertNull(other.processCount)
        assertEquals(50, other.handledUpTo)
        assertNull(memoryKillDecision(emptyList(), 0).processCount)
    }

    @Test
    fun aHandledExitIsNotOfferedAgainEvenWhenAnOlderOneWithProcessesStays() {
        val exits = listOf(exit(true, 100, 2), exit(true, 200, 0))
        val first = memoryKillDecision(exits, 0)
        assertEquals(2, first.processCount)
        assertEquals(200, first.handledUpTo)
        assertNull(memoryKillDecision(exits, first.handledUpTo).processCount)
    }

    @Test
    fun theServiceIsForegroundForATaskOrAProcessAndTheNotificationFollowsTheTask() {
        assertFalse(foregroundPlan(0, false, false, 0).foreground)
        val process = foregroundPlan(0, false, false, 2)
        assertTrue(process.foreground)
        assertFalse(process.taskActive)
        assertEquals(2, process.runningProcesses)
        for (plan in listOf(foregroundPlan(1, false, false, 0), foregroundPlan(0, true, false, 0), foregroundPlan(0, false, true, 0))) {
            assertTrue(plan.foreground)
            assertTrue(plan.taskActive)
        }
        // A task and processes: the task notification carries the count.
        assertEquals(ForegroundPlan(true, true, 3), foregroundPlan(0, true, false, 3))
        // A sign-in in the browser needs the process too, but is no task (AD-38).
        assertEquals(ForegroundPlan(true, false, 0, signingIn = true), foregroundPlan(0, false, false, 0, signingIn = true))
        // The notification must be posted again when only the count changes.
        assertFalse(foregroundPlan(0, false, false, 1) == foregroundPlan(0, false, false, 2))
    }
}
