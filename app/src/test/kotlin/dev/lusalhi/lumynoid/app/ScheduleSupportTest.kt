package dev.lusalhi.lumynoid.app

import android.content.Intent
import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ScheduleSupportTest {

    @Test
    fun resultPreviewCollapsesWhitespaceAndTruncatesWithEllipsis() {
        assertEquals("Hello world", resultPreview("  Hello\n   world  "))
        val longText = "a".repeat(250)
        val preview = resultPreview(longText, maxChars = 20)
        assertEquals("a".repeat(20) + "…", preview)
    }

    @Test
    fun formatDateTimeAndTimeRespectSystem24HourPreference() {
        val dt = ZonedDateTime.of(2026, 12, 1, 15, 7, 0, 0, ZoneId.of("UTC"))
        val twentyFour = Formatters.formatDateTime(dt, is24Hour = true, locale = Locale.US)
        val twelve = Formatters.formatDateTime(dt, is24Hour = false, locale = Locale.US)

        assertTrue("Expected 15:07 in $twentyFour", twentyFour.endsWith("15:07"))
        assertTrue("Expected 3:07 PM in $twelve", twelve.endsWith("3:07 PM"))
        assertEquals("15:07", Formatters.formatTime(15, 7, is24Hour = true, locale = Locale.US))
        assertEquals("3:07 PM", Formatters.formatTime(15, 7, is24Hour = false, locale = Locale.US))
    }

    @Test
    fun defaultOnceTriggerMillisIsAlwaysInTheFutureOnMinuteBoundary() {
        val zone = ZoneId.of("UTC")
        val now = ZonedDateTime.of(2026, 12, 1, 12, 0, 45, 0, zone).toInstant().toEpochMilli()
        val trigger = defaultOnceTriggerMillis(now, zone)
        assertTrue(trigger > now)
        assertEquals(0L, trigger % 60_000L)
    }

    @Test
    fun manifestDeclaresPrivateAlarmReceiverExportedLifecycleReceiverWithFiveBroadcastsAndResultLink() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val receivers = (0 until doc.getElementsByTagName("receiver").length)
            .map { doc.getElementsByTagName("receiver").item(it) as Element }

        val alarmReceiver = receivers.single { it.getAttribute("android:name") == ".ScheduleAlarmReceiver" }
        assertEquals("false", alarmReceiver.getAttribute("android:exported"))

        val lifecycleReceiver = receivers.single { it.getAttribute("android:name") == ".ScheduleLifecycleReceiver" }
        assertEquals("true", lifecycleReceiver.getAttribute("android:exported"))
        val actions = (0 until lifecycleReceiver.getElementsByTagName("action").length)
            .map { (lifecycleReceiver.getElementsByTagName("action").item(it) as Element).getAttribute("android:name") }
            .toSet()
        assertEquals(
            setOf(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.MY_PACKAGE_REPLACED",
                "android.intent.action.TIME_SET",
                "android.intent.action.TIMEZONE_CHANGED",
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            ),
            actions,
        )

        val activities = (0 until doc.getElementsByTagName("activity").length)
            .map { doc.getElementsByTagName("activity").item(it) as Element }
        val resultLink = activities.single { it.getAttribute("android:name") == ".ResultLinkActivity" }
        assertEquals("false", resultLink.getAttribute("android:exported"))
    }

    @Test
    fun lifecycleReceiverActionAllowlistAndZoneShiftFlagMatchSpec() {
        assertEquals(
            setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                ScheduleLifecycleReceiver.ACTION_EXACT_ALARM_PERMISSION_CHANGED,
            ),
            ScheduleLifecycleReceiver.HANDLED_ACTIONS,
        )
        assertTrue(ScheduleLifecycleReceiver.shouldUpdateSystemZone(Intent.ACTION_TIMEZONE_CHANGED))
        assertFalse(ScheduleLifecycleReceiver.shouldUpdateSystemZone(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(ScheduleLifecycleReceiver.shouldUpdateSystemZone(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(ScheduleLifecycleReceiver.shouldUpdateSystemZone(Intent.ACTION_TIME_CHANGED))
        assertFalse(
            ScheduleLifecycleReceiver.shouldUpdateSystemZone(
                ScheduleLifecycleReceiver.ACTION_EXACT_ALARM_PERMISSION_CHANGED,
            ),
        )
        assertEquals(
            "Asia/Tokyo",
            ScheduleLifecycleReceiver.extractOverrideZoneId(Intent.ACTION_TIMEZONE_CHANGED, "Asia/Tokyo"),
        )
        assertEquals(
            null,
            ScheduleLifecycleReceiver.extractOverrideZoneId(Intent.ACTION_TIMEZONE_CHANGED, "Not/A_Zone"),
        )
        assertEquals(
            null,
            ScheduleLifecycleReceiver.extractOverrideZoneId(Intent.ACTION_TIMEZONE_CHANGED, ""),
        )
        assertEquals(
            null,
            ScheduleLifecycleReceiver.extractOverrideZoneId(Intent.ACTION_BOOT_COMPLETED, "Asia/Tokyo"),
        )
    }

    @Test
    fun catchUpDispatchFallsBackToOneSecondExactAlarmOnlyWhenFgsBlockedAndExactAllowed() {
        val run = CatchUpRun(scheduleId = "sched-1", fireAtMillis = 50_000L)

        // When FGS succeeds, no fallback alarm is scheduled.
        var fgStarts = 0
        val fallbacks = mutableListOf<Pair<CatchUpRun, Long>>()
        dispatchCatchUpWithFallback(
            run = run,
            nowMillis = { 100_000L },
            canScheduleExactAlarms = { true },
            startForeground = { fgStarts++ },
            scheduleExactFallback = { r, trigger -> fallbacks += r to trigger },
        )
        assertEquals(1, fgStarts)
        assertTrue(fallbacks.isEmpty())

        // When FGS is blocked and exact alarm is allowed, schedules 1s exact fallback with missed fireAtMillis.
        dispatchCatchUpWithFallback(
            run = run,
            nowMillis = { 100_000L },
            canScheduleExactAlarms = { true },
            startForeground = { throw IllegalStateException("FGS blocked") },
            scheduleExactFallback = { r, trigger -> fallbacks += r to trigger },
        )
        assertEquals(listOf(run to (100_000L + CATCH_UP_FALLBACK_DELAY_MS)), fallbacks)

        // When FGS is blocked and exact alarm is denied, schedules nothing (no inexact fallback).
        fallbacks.clear()
        dispatchCatchUpWithFallback(
            run = run,
            nowMillis = { 100_000L },
            canScheduleExactAlarms = { false },
            startForeground = { throw IllegalStateException("FGS blocked") },
            scheduleExactFallback = { r, trigger -> fallbacks += r to trigger },
        )
        assertTrue(fallbacks.isEmpty())
    }

    @Test
    fun activeScheduleProjectsExcludesDeletingProjectsAndTargetResolutionHandlesAllCases() {
        val active = Project(id = "p1", name = "Alpha", workspaceId = "w1", instructions = "", deleting = false)
        val deleting = Project(id = "p2", name = "Old", workspaceId = "w2", instructions = "", deleting = true)
        val projects = listOf(active, deleting)
        val byId = projects.associateBy { it.id }

        assertEquals(listOf(active), activeScheduleProjects(projects))
        assertEquals(ScheduleTargetDisplay.None, resolveScheduleTarget(null, byId))
        assertEquals(ScheduleTargetDisplay.ProjectName("Alpha"), resolveScheduleTarget("p1", byId))
        assertEquals(ScheduleTargetDisplay.Unavailable, resolveScheduleTarget("p2", byId))
        assertEquals(ScheduleTargetDisplay.Unavailable, resolveScheduleTarget("missing", byId))
    }

    @Test
    fun canDeleteConversationBlocksScheduledResultChatsPendingTasksAndUnreadyRunner() {
        val scheduledIds = setOf("conv-sched")
        assertFalse(canDeleteConversation("conv-plain", pendingIds = null, scheduledConversationIds = scheduledIds))
        assertFalse(canDeleteConversation("conv-busy", pendingIds = setOf("conv-busy"), scheduledConversationIds = scheduledIds))
        assertFalse(canDeleteConversation("conv-sched", pendingIds = emptySet(), scheduledConversationIds = scheduledIds))
        assertTrue(canDeleteConversation("conv-plain", pendingIds = emptySet(), scheduledConversationIds = scheduledIds))
        // Once the schedule is deleted, its result conversation leaves scheduledConversationIds and becomes deletable.
        assertTrue(canDeleteConversation("conv-sched", pendingIds = emptySet(), scheduledConversationIds = emptySet()))
    }
}
