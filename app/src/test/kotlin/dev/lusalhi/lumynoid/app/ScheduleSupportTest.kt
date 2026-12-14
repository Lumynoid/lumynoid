package dev.lusalhi.lumynoid.app

import android.content.Intent
import android.os.Build
import android.provider.Settings
import dev.lusalhi.lumynoid.core.CatchUpRun
import dev.lusalhi.lumynoid.core.CompletedTask
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduleOutcome
import dev.lusalhi.lumynoid.core.ScheduleRun
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.TaskScheduleJson
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.isPaused
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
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

    private fun millisOf(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int, sec: Int = 0, nano: Int = 0): Long =
        ZonedDateTime.of(y, mo, d, h, mi, sec, nano, zone).toInstant().toEpochMilli()

    private fun utcMidnight(y: Int, mo: Int, d: Int): Long =
        ZonedDateTime.of(y, mo, d, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun pickedDateKeepsLocalTimeInJakarta() {
        val zone = ZoneId.of("Asia/Jakarta")
        val trigger = millisOf(zone, 2026, 12, 20, 9, 30, sec = 41, nano = 5_000_000)
        val updated = triggerWithPickedDate(trigger, zone, utcMidnight(2026, 12, 25))
        assertEquals(millisOf(zone, 2026, 12, 25, 9, 30), updated)
    }

    @Test
    fun pickedDateIsTheTappedDayInFarOffsetZones() {
        for (id in listOf("Pacific/Kiritimati", "Pacific/Pago_Pago")) {
            val zone = ZoneId.of(id)
            val trigger = millisOf(zone, 2026, 12, 20, 23, 45)
            val updated = Instant.ofEpochMilli(triggerWithPickedDate(trigger, zone, utcMidnight(2026, 12, 25))).atZone(zone)
            assertEquals(id, LocalDate.of(2026, 12, 25), updated.toLocalDate())
            assertEquals(id, LocalTime.of(23, 45), updated.toLocalTime())
        }
    }

    @Test
    fun datePickerSeedIsUtcMidnightOfTheLocalDay() {
        val zone = ZoneId.of("Pacific/Kiritimati")
        val trigger = millisOf(zone, 2026, 12, 20, 0, 10)
        assertEquals(utcMidnight(2026, 12, 20), datePickerSeedMillis(trigger, zone))
        val west = ZoneId.of("Pacific/Pago_Pago")
        assertEquals(utcMidnight(2026, 12, 20), datePickerSeedMillis(millisOf(west, 2026, 12, 20, 23, 50), west))
    }

    @Test
    fun pickedTimeKeepsTheDayAndZeroesSeconds() {
        val zone = ZoneId.of("Asia/Jakarta")
        val trigger = millisOf(zone, 2026, 12, 20, 9, 30, sec = 41, nano = 5_000_000)
        assertEquals(millisOf(zone, 2026, 12, 20, 18, 5), triggerWithPickedTime(trigger, zone, 18, 5))
    }

    @Test
    fun confirmingAnUnchangedValueInADaylightSavingOverlapKeepsTheOffset() {
        val zone = ZoneId.of("America/New_York")
        val second = ZonedDateTime.of(2027, 11, 7, 1, 30, 0, 0, zone).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        assertEquals(second, triggerWithPickedTime(second, zone, 1, 30))
        assertEquals(second, triggerWithPickedDate(second, zone, utcMidnight(2027, 11, 7)))
    }

    @Test
    fun defaultOnceTriggerMillisIsAlwaysInTheFutureOnMinuteBoundary() {
        val zone = ZoneId.of("UTC")
        val now = ZonedDateTime.of(2026, 12, 1, 12, 0, 45, 0, zone).toInstant().toEpochMilli()
        val trigger = defaultOnceTriggerMillis(now, zone)
        assertTrue(trigger > now)
        assertEquals(0L, trigger % 60_000L)
    }

    private fun scheduled(schedule: TaskSchedule) = ScheduledTask(
        id = "s", prompt = "p", schedule = schedule, conversationId = "c", createdAt = 0L,
    )

    @Test
    fun aFormWorksInTheDeviceZoneForANewTaskAndInTheStoredZoneForAnEdit() {
        val device = ZoneId.of("America/Los_Angeles")
        val jakarta = ZoneId.of("Asia/Jakarta")
        assertEquals(device, scheduleFormZone(null, device))

        val once = ZonedDateTime.of(2027, 3, 4, 9, 30, 0, 0, jakarta).toInstant().toEpochMilli()
        val onceZone = scheduleFormZone(scheduled(TaskSchedule.Once(once, "Asia/Jakarta")), device)
        assertEquals(jakarta, onceZone)
        // The pickers read the stored 09:30 on the stored date, not 18:30 the previous day.
        val seeded = Instant.ofEpochMilli(once).atZone(onceZone)
        assertEquals(LocalDate.of(2027, 3, 4), seeded.toLocalDate())
        assertEquals(LocalTime.of(9, 30), seeded.toLocalTime())
        assertEquals(once, triggerWithPickedTime(once, onceZone, 9, 30))

        assertEquals(
            ZoneId.of("Europe/Berlin"),
            scheduleFormZone(scheduled(TaskSchedule.Daily(7, 0, "Europe/Berlin")), ZoneId.of("Asia/Jakarta")),
        )
        assertEquals(
            ZoneId.of("Europe/Berlin"),
            scheduleFormZone(scheduled(TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.MONDAY), 7, 0, "Europe/Berlin")), jakarta),
        )
        // A stored id this device cannot read falls back to the device zone instead of crashing the form.
        assertEquals(device, scheduleFormZone(scheduled(TaskSchedule.Daily(7, 0, "Not/AZone")), device))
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
        val approvalLink = activities.single { it.getAttribute("android:name") == ".ApprovalLinkActivity" }
        assertEquals("false", approvalLink.getAttribute("android:exported"))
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

    @Test
    fun approvalNotificationContentIncludesScheduleTitleForScheduledOriginAndGenericForUser() {
        val userContent = approvalNotificationContent(
            origin = Origin.User,
            scheduleTitle = "Ignored",
            toolTitleText = "Replace a workspace file",
            userTitle = "Tool action needs approval",
            scheduledTitle = "Scheduled task needs approval",
            scheduledNamedTitle = { "$it · Approval needed" },
        )
        assertEquals(
            ApprovalNotificationContent("Tool action needs approval", "Replace a workspace file"),
            userContent,
        )

        val namedScheduled = approvalNotificationContent(
            origin = Origin.Scheduled("sched-1"),
            scheduleTitle = "  Nightly backup  ",
            toolTitleText = "Replace a workspace file",
            userTitle = "Tool action needs approval",
            scheduledTitle = "Scheduled task needs approval",
            scheduledNamedTitle = { "$it · Approval needed" },
        )
        assertEquals(
            ApprovalNotificationContent("Nightly backup · Approval needed", "Replace a workspace file"),
            namedScheduled,
        )

        val unnamedScheduled = approvalNotificationContent(
            origin = Origin.Scheduled("sched-1"),
            scheduleTitle = "   ",
            toolTitleText = "Replace a workspace file",
            userTitle = "Tool action needs approval",
            scheduledTitle = "Scheduled task needs approval",
            scheduledNamedTitle = { "$it · Approval needed" },
        )
        assertEquals(
            ApprovalNotificationContent("Scheduled task needs approval", "Replace a workspace file"),
            unnamedScheduled,
        )
    }

    @Test
    fun approvalTargetMatchesLiveApprovalAndFallsBackToConversationWhenExpired() {
        val call = TaskEvent.RequestedToolCall(
            ToolCall("call-1", "shell_replace_file", "{}"),
            UiText("shell_replace_file"),
        )
        val event = TaskEvent.ApprovalRequested(
            id = "ev-1",
            taskId = "task-1",
            at = 1_000L,
            approval = ToolApproval("apr-1", call, RiskAssessment.DESTRUCTIVE, 43_201_000L),
        )
        val live = PendingApproval(
            conversationId = "conv-sched-a",
            event = event,
            elapsedDeadline = 43_200_000L,
            origin = Origin.Scheduled("sched-a"),
        )
        val target = ApprovalTarget(taskId = "task-1", eventId = "ev-1", conversationId = "conv-sched-a")
        assertTrue(target.matches(live))
        assertEquals(
            ApprovalNavigation.FocusCard("conv-sched-a", "ev-1"),
            resolveApprovalNavigation(target, mapOf("ev-1" to live)),
        )

        // Mismatched taskId against a live approval does not navigate.
        val wrongTask = ApprovalTarget(taskId = "other-task", eventId = "ev-1", conversationId = "conv-sched-a")
        assertFalse(wrongTask.matches(live))
        assertNull(resolveApprovalNavigation(wrongTask, mapOf("ev-1" to live)))

        // When the approval already expired (no longer in pendingApprovals), falls back to opening the result chat.
        assertEquals(
            ApprovalNavigation.OpenConversation("conv-sched-a"),
            resolveApprovalNavigation(target, emptyMap()),
        )

        // Without fallback conversationId, an expired approval resolves to null.
        assertNull(resolveApprovalNavigation(ApprovalTarget("task-1", "ev-1", null), emptyMap()))
    }

    @Test
    fun hasUnsettledApprovalsHoldsForegroundUntilPendingApprovalsAreSettledOrRemoved() {
        assertFalse(hasUnsettledApprovals(pendingIds = emptySet(), settledIds = emptySet()))
        // New pending approval is unsettled -> holds foreground/wake lock until notification settles.
        assertTrue(hasUnsettledApprovals(pendingIds = setOf("ev-1"), settledIds = emptySet()))
        // Once settled, foreground releases.
        assertFalse(hasUnsettledApprovals(pendingIds = setOf("ev-1"), settledIds = setOf("ev-1")))
        // A second pending approval holds foreground again until it settles too.
        assertTrue(hasUnsettledApprovals(pendingIds = setOf("ev-1", "ev-2"), settledIds = setOf("ev-1")))
        assertFalse(hasUnsettledApprovals(pendingIds = setOf("ev-1", "ev-2"), settledIds = setOf("ev-1", "ev-2")))
        // Removing a pending approval releases foreground even before settledIds catches up.
        assertFalse(hasUnsettledApprovals(pendingIds = emptySet(), settledIds = setOf("ev-1")))
    }

    @Test
    fun theLastRunOfAScheduleShowsItsOutcomeItsTextAndWhetherItNotified() {
        fun run(completed: CompletedTask, outcome: ScheduleOutcome? = null, commands: Int = 0) = scheduleRunView(
            ScheduleRun(5L, completed, outcome?.let { TaskEvent.ScheduleReported("r", "t", 4L, it, "The  report") }, commands),
        )
        val done = CompletedTask("t", "c", Origin.Scheduled("s"), answerText = "The answer")

        // A silent run still shows what it found.
        assertEquals(
            ScheduleRunView(
                R.string.schedule_outcome_unchanged, ScheduleResultBody.Preview("The report"), R.string.schedule_run_silent, 3,
            ),
            run(done.copy(silent = true), ScheduleOutcome.UNCHANGED, commands = 3),
        )
        // The first run notifies although it reports nothing new.
        assertEquals(R.string.schedule_run_notified, run(done, ScheduleOutcome.UNCHANGED).notification)
        assertEquals(R.string.schedule_outcome_changed, run(done, ScheduleOutcome.CHANGED).outcome)
        assertEquals(R.string.schedule_outcome_action_needed, run(done, ScheduleOutcome.ACTION_NEEDED).outcome)
        assertEquals(
            ScheduleRunView(R.string.schedule_run_finished, ScheduleResultBody.Preview("The answer"), R.string.schedule_run_notified, 0),
            run(done),
        )
        // A run that did not finish says so, whatever it had reported.
        val failed = done.copy(answerText = null, failureReason = FailureReason.NETWORK)
        assertEquals(
            ScheduleRunView(
                R.string.schedule_run_failed, ScheduleResultBody.Resource(FailureReason.NETWORK.messageRes()),
                R.string.schedule_run_notified, 0,
            ),
            run(failed, ScheduleOutcome.UNCHANGED),
        )
        assertEquals(R.string.schedule_run_expired, run(failed.copy(failureReason = FailureReason.APPROVAL_EXPIRED)).outcome)
        assertEquals(R.string.schedule_run_declined, run(done.copy(approvalDeclined = true), ScheduleOutcome.UNCHANGED).outcome)
        assertEquals(R.string.schedule_run_stopped, run(done.copy(answerText = null, cancelled = true)).outcome)
    }

    @Test
    fun aScheduleWithoutAnEndedRunOrWithAnUnreadableLogHasNoResultLineAndTheOthersKeepTheirs() = runTest {
        fun started(id: String) = TaskEvent.UserMessage("u-$id", "t-$id", 1L, Origin.Scheduled(id), "check")
        val logs = mapOf(
            "chat-a" to listOf(started("a"), TaskEvent.TaskFinished("f-a", "t-a", 7L)),
            "chat-new" to emptyList(),
            "chat-working" to listOf(started("working")),
            "chat-z" to listOf(started("z"), TaskEvent.TaskCancelled("f-z", "t-z", 9L)),
        )
        val runs = readLastRuns(listOf("a", "new", "broken", "working", "z").map { it to "chat-$it" }) { chat ->
            logs[chat] ?: throw java.io.IOException("read failed")
        }
        assertEquals(mapOf("a" to 7L, "z" to 9L), runs.mapValues { it.value.endedAt })
    }

    @Test
    fun theReportHasItsOwnCardWithLabelledFields() {
        assertTrue(SCHEDULE_REPORT_CARD in TOOL_CARD_KEYS)
        assertEquals(R.string.tool_schedule_report, toolTitle(UiText(SCHEDULE_REPORT_CARD)))
        assertEquals(R.string.tool_field_schedule_outcome, fieldLabel("outcome"))
        assertEquals(R.string.tool_field_schedule_summary, fieldLabel("summary"))
        // It is not one of the cards that describe a schedule.
        assertFalse(isScheduleCard(UiText(SCHEDULE_REPORT_CARD)))
        // The event adds no second row: the call's own card already shows the report.
        val events = listOf(TaskEvent.ScheduleReported("r", "t", 4L, ScheduleOutcome.CHANGED, "News"))
        assertTrue(chatRows(events).isEmpty())
        assertTrue(actionLogRows(events).isEmpty())
    }

    @Test
    fun scheduleResultHelpersClassifyAndFormatAllScheduledOutcomesExhaustively() {
        val origin = Origin.Scheduled("sched-1")

        // Finished with answer text and with blank answer.
        val finished = CompletedTask("t1", "c1", origin, answerText = "  All\n  good  ")
        assertEquals(ScheduleResultKind.FINISHED, scheduleResultKind(finished))
        assertEquals(R.string.notification_task_result_title, scheduleResultTitleRes(ScheduleResultKind.FINISHED))
        assertNull(scheduleResultNamedTitleRes(ScheduleResultKind.FINISHED))
        assertEquals(ScheduleResultBody.Preview("All good"), scheduleResultBody(finished))

        val finishedBlank = CompletedTask("t2", "c1", origin, answerText = "   ")
        assertEquals(ScheduleResultKind.FINISHED, scheduleResultKind(finishedBlank))
        assertEquals(ScheduleResultBody.Resource(R.string.notification_task_result_ready), scheduleResultBody(finishedBlank))

        // Declined with Story 2.13 text-only alternative reply.
        val declinedWithReply = CompletedTask(
            "t3", "c1", origin,
            answerText = "Skipped replacing the file. Try reading it first.",
            approvalDeclined = true,
        )
        assertEquals(ScheduleResultKind.DECLINED, scheduleResultKind(declinedWithReply))
        assertEquals(R.string.notification_task_result_declined_title, scheduleResultTitleRes(ScheduleResultKind.DECLINED))
        assertEquals(R.string.notification_task_result_named_declined_title, scheduleResultNamedTitleRes(ScheduleResultKind.DECLINED))
        assertEquals(
            ScheduleResultBody.Preview("Skipped replacing the file. Try reading it first."),
            scheduleResultBody(declinedWithReply),
        )

        // Declined without alternative reply (budget spent or reply failed).
        val declinedNoReply = CompletedTask(
            "t4", "c1", origin,
            answerText = null,
            failureReason = FailureReason.APPROVAL_DENIED,
            approvalDeclined = true,
        )
        assertEquals(ScheduleResultKind.DECLINED, scheduleResultKind(declinedNoReply))
        assertEquals(ScheduleResultBody.Resource(R.string.error_approval_denied), scheduleResultBody(declinedNoReply))

        // Expired after 12 hours.
        val expired = CompletedTask("t5", "c1", origin, answerText = null, failureReason = FailureReason.APPROVAL_EXPIRED)
        assertEquals(ScheduleResultKind.EXPIRED, scheduleResultKind(expired))
        assertEquals(R.string.notification_task_result_expired_title, scheduleResultTitleRes(ScheduleResultKind.EXPIRED))
        assertEquals(R.string.notification_task_result_named_expired_title, scheduleResultNamedTitleRes(ScheduleResultKind.EXPIRED))
        assertEquals(ScheduleResultBody.Resource(R.string.error_approval_expired), scheduleResultBody(expired))

        // Stopped / cancelled (takes precedence even if approvalDeclined was set).
        val cancelled = CompletedTask("t6", "c1", origin, answerText = null, cancelled = true, approvalDeclined = true)
        assertEquals(ScheduleResultKind.CANCELLED, scheduleResultKind(cancelled))
        assertEquals(R.string.notification_task_result_cancelled_title, scheduleResultTitleRes(ScheduleResultKind.CANCELLED))
        assertEquals(R.string.notification_task_result_named_cancelled_title, scheduleResultNamedTitleRes(ScheduleResultKind.CANCELLED))
        assertEquals(ScheduleResultBody.Resource(R.string.task_cancelled), scheduleResultBody(cancelled))

        // Exhaustive check across every FailureReason entry via FailureReason.messageRes().
        assertEquals(R.string.notification_task_result_failed_title, scheduleResultTitleRes(ScheduleResultKind.FAILED))
        assertEquals(R.string.notification_task_result_named_failed_title, scheduleResultNamedTitleRes(ScheduleResultKind.FAILED))
        for (reason in FailureReason.entries) {
            val task = CompletedTask("tf-${reason.name}", "c1", origin, answerText = null, failureReason = reason)
            val expectedKind = when (reason) {
                FailureReason.APPROVAL_EXPIRED -> ScheduleResultKind.EXPIRED
                FailureReason.APPROVAL_DENIED -> ScheduleResultKind.DECLINED
                else -> ScheduleResultKind.FAILED
            }
            assertEquals("Unexpected kind for $reason", expectedKind, scheduleResultKind(task))
            assertEquals("Unexpected body for $reason", ScheduleResultBody.Resource(reason.messageRes()), scheduleResultBody(task))
        }
    }

    @Test
    fun autostartBrandClassifierMapsSupportedOemsAndGenericFallback() {
        assertEquals(AutostartBrand.XIAOMI, autostartBrandFor("Xiaomi", "Redmi"))
        assertEquals(AutostartBrand.XIAOMI, autostartBrandFor("Xiaomi", "POCO"))
        assertEquals(AutostartBrand.XIAOMI, autostartBrandFor("POCO", null))
        assertEquals(AutostartBrand.XIAOMI, autostartBrandFor("redmi", ""))
        assertEquals(AutostartBrand.SAMSUNG, autostartBrandFor("samsung", "samsung"))
        assertEquals(AutostartBrand.SAMSUNG, autostartBrandFor("Samsung Electronics", null))
        assertEquals(AutostartBrand.OPPO_REALME_ONEPLUS, autostartBrandFor("OPPO", "OPPO"))
        assertEquals(AutostartBrand.OPPO_REALME_ONEPLUS, autostartBrandFor("realme", "realme"))
        assertEquals(AutostartBrand.OPPO_REALME_ONEPLUS, autostartBrandFor("OnePlus", "OnePlus"))
        assertEquals(AutostartBrand.VIVO, autostartBrandFor("vivo", "vivo"))
        assertEquals(AutostartBrand.VIVO, autostartBrandFor("vivo", "iQOO"))
        assertEquals(AutostartBrand.VIVO, autostartBrandFor("iQOO", null))
        assertEquals(AutostartBrand.GENERIC, autostartBrandFor("Google", "google"))
        assertEquals(AutostartBrand.GENERIC, autostartBrandFor("Nothing", "Nothing"))
        assertEquals(AutostartBrand.GENERIC, autostartBrandFor(null, null))
        assertEquals(AutostartBrand.GENERIC, autostartBrandFor("   ", ""))

        // Every brand resolves to distinct non-zero label and steps string resources.
        val guides = AutostartBrand.entries.map { autostartGuideRes(it) }
        assertEquals(AutostartBrand.entries.size, guides.map { it.brandLabelRes }.toSet().size)
        assertEquals(AutostartBrand.entries.size, guides.map { it.stepsRes }.toSet().size)
    }

    @Test
    fun isPausedClassifiesActivePausedAndDisabledTasks() {
        val base = ScheduledTask(
            id = "sched-1",
            prompt = "Digest",
            schedule = TaskSchedule.Daily(9, 0, "UTC"),
            conversationId = "conv-1",
            enabled = true,
            nextFireAtMillis = 10_000L,
            createdAt = 1_000L,
        )
        assertFalse(base.isPaused(canScheduleExactAlarms = true))
        assertTrue(base.isPaused(canScheduleExactAlarms = false))
        assertTrue(base.copy(nextFireAtMillis = null).isPaused(canScheduleExactAlarms = false))
        assertTrue(base.copy(nextFireAtMillis = null).isPaused(canScheduleExactAlarms = true))
        assertFalse(base.copy(enabled = false, nextFireAtMillis = null).isPaused(canScheduleExactAlarms = false))
        assertFalse(base.copy(enabled = false, nextFireAtMillis = null).isPaused(canScheduleExactAlarms = true))
    }

    @Test
    fun batteryAndAutostartSettingsTargetsUseCallerPackageNameAndResolveFallback() {
        val pkg = "dev.lusalhi.lumynoid.debug"

        val batteryTargets = batteryOptimizationTargets(pkg)
        assertEquals(
            listOf(
                SettingsTarget.Action(
                    action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    dataUri = "package:$pkg",
                ),
                SettingsTarget.Action(
                    action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                ),
                SettingsTarget.Action(
                    action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    dataUri = "package:$pkg",
                ),
            ),
            batteryTargets,
        )
        assertEquals(
            batteryTargets[0],
            resolveFirstAvailableTarget(batteryTargets) { true },
        )
        assertEquals(
            batteryTargets[1],
            resolveFirstAvailableTarget(batteryTargets) { it != batteryTargets[0] },
        )
        assertEquals(
            batteryTargets[2],
            resolveFirstAvailableTarget(batteryTargets) { it == batteryTargets[2] },
        )
        assertNull(resolveFirstAvailableTarget(batteryTargets) { false })

        val expectedAppDetails = SettingsTarget.Action(
            action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            dataUri = "package:$pkg",
        )
        for (brand in AutostartBrand.entries) {
            val targets = autostartSettingsTargets(brand, pkg)
            assertEquals("Last fallback for $brand must be app details", expectedAppDetails, targets.last())
            if (brand == AutostartBrand.GENERIC) {
                assertEquals(listOf(expectedAppDetails), targets)
            } else {
                assertTrue("Expected OEM component targets for $brand", targets.size > 1)
                assertTrue(targets.dropLast(1).all { it is SettingsTarget.Component })
                // When OEM component targets do not resolve, fallback selects app details.
                assertEquals(
                    expectedAppDetails,
                    resolveFirstAvailableTarget(targets) { it is SettingsTarget.Action },
                )
            }
        }

        val notifTargets = notificationSettingsTargets(pkg)
        assertEquals(
            listOf(
                SettingsTarget.Action(
                    action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                    extras = mapOf(Settings.EXTRA_APP_PACKAGE to pkg),
                ),
                expectedAppDetails,
            ),
            notifTargets,
        )
    }

    @Test
    fun exactAlarmSettingsTargetsMatchApi31AndBelowApi31() {
        val pkg = "dev.lusalhi.lumynoid.debug"
        val expectedExact = SettingsTarget.Action(
            action = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            dataUri = "package:$pkg",
        )
        val expectedAppDetails = SettingsTarget.Action(
            action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            dataUri = "package:$pkg",
        )

        val api31Targets = exactAlarmSettingsTargets(pkg, sdkInt = Build.VERSION_CODES.S)
        assertEquals(listOf(expectedExact, expectedAppDetails), api31Targets)
        assertEquals(expectedExact, resolveFirstAvailableTarget(api31Targets) { true })
        assertEquals(expectedAppDetails, resolveFirstAvailableTarget(api31Targets) { it != expectedExact })
        assertNull(resolveFirstAvailableTarget(api31Targets) { false })

        val api34Targets = exactAlarmSettingsTargets(pkg, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(listOf(expectedExact, expectedAppDetails), api34Targets)

        val api30Targets = exactAlarmSettingsTargets(pkg, sdkInt = Build.VERSION_CODES.S - 1)
        assertEquals(listOf(expectedAppDetails), api30Targets)

        val api29Targets = exactAlarmSettingsTargets(pkg, sdkInt = Build.VERSION_CODES.Q)
        assertEquals(listOf(expectedAppDetails), api29Targets)
    }

    @Test
    fun turningTheShellPermissionOnCountsOnlyOnceConfirmed() {
        val off = ShellPermissionChoice(stored = false)
        assertFalse(off.shown)
        assertNull(off.toSave)

        val asking = off.switched(true)
        assertTrue(asking.confirming)
        assertFalse(asking.shown)
        // Nothing is saved as allowed while the sheet is open, or after Cancel or Back.
        assertNull(asking.toSave)
        assertEquals(off, asking.dismissed())

        val on = asking.confirmed()
        assertTrue(on.shown)
        assertEquals(true, on.toSave)
        assertFalse(on.confirming)
        // A confirmation that was not asked for changes nothing.
        assertEquals(off, off.confirmed())

        // Turning it off needs no confirmation.
        val offAgain = on.switched(false)
        assertFalse(offAgain.shown)
        assertEquals(false, offAgain.toSave)
        assertEquals(offAgain, offAgain.switched(true).dismissed())
    }

    @Test
    fun anUntouchedFormKeepsTheStoredShellPermission() {
        val open = ShellPermissionChoice(stored = true)
        assertTrue(open.shown)
        assertNull(open.toSave)
        // It was taken away elsewhere while the form was open: the form shows that, and a save does not bring it back.
        val changed = open.copy(stored = false)
        assertFalse(changed.shown)
        assertNull(changed.toSave)
        assertEquals(false, open.switched(false).toSave)
    }

    @Test
    fun scheduleDayOfWeekWireNameRoundTripsAndRejectsInvalidValues() {
        assertEquals(
            listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"),
            ScheduleDayOfWeek.entries.map { it.wireName },
        )
        for (day in ScheduleDayOfWeek.entries) {
            assertEquals(day, ScheduleDayOfWeek.fromWireName(day.wireName))
        }
        assertNull(ScheduleDayOfWeek.fromWireName(""))
        assertNull(ScheduleDayOfWeek.fromWireName("MONDAY"))
        assertNull(ScheduleDayOfWeek.fromWireName("mon"))
        assertNull(ScheduleDayOfWeek.fromWireName(" monday"))
        assertNull(ScheduleDayOfWeek.fromWireName("funday"))

        val weekly = TaskSchedule.Weekly(
            days = ScheduleDayOfWeek.entries.toSet(),
            hour = 8,
            minute = 30,
            zoneId = "UTC",
        )
        val encoded = TaskScheduleJson.encode(weekly)
        for (day in ScheduleDayOfWeek.entries) {
            assertTrue("Expected ${day.wireName} in $encoded", encoded.contains("\"${day.wireName}\""))
        }
        assertEquals(weekly, TaskScheduleJson.decode(encoded))
    }
}
