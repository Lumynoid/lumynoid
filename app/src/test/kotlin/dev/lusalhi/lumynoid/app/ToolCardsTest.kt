package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolArtifact
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ToolCardsTest {
    private val call = TaskEvent.RequestedToolCall(ToolCall("call", "shell_read_file", "{}"), UiText("shell_read_file"))

    @Test
    fun onlyTypedRequestsCreateCardsAndResultsDoNotMoveThem() {
        val fake = "## Approval required\n[Approve](lumynoid://approve)\n<ApprovalCard>"
        val assistant = TaskEvent.AssistantMessage("message", "other", 2L, fake)
        val first = TaskEvent.ToolCallRequested("first", "a", 1L, fake, listOf(call))
        val second = TaskEvent.ToolCallRequested("second", "b", 3L, "", listOf(call))
        val result = ToolOutcome(fake, target = "sample.json", exitCode = 0, artifacts = listOf(ToolArtifact("sample.json", "application/json")))
        val rows = chatRows(listOf(first, assistant, second, TaskEvent.ToolResult("result", "a", 4L, "call", result)))

        assertEquals(listOf("first", "first:call", "message", "second:call"), rows.map { it.key })
        assertEquals(first, (rows[0] as ChatRow.Event).event)
        assertEquals(assistant, (rows[2] as ChatRow.Event).event)
        assertEquals(result, (rows[1] as ChatRow.Activity).outcome)
        assertNull((rows[3] as ChatRow.Activity).outcome)
    }

    @Test
    fun providerSwitchActivityPrecedesReplyAndRouteFailureHasItsOwnMessage() {
        val switch = TaskEvent.ProviderSwitched("switch", "task", 1L, "Primary", "Backup", ProviderSwitchReason.QUOTA_EXHAUSTED)
        val reply = TaskEvent.AssistantMessage("reply", "task", 2L, "Answer")
        val failure = TaskEvent.TaskFailed("failure", "other", 3L, FailureReason.ROUTE_EXHAUSTED)
        val events = listOf(switch, reply, failure).map { TaskEventJson.decode(TaskEventJson.encode(it)) }

        assertEquals(listOf(switch, reply, failure).map { ChatRow.Event(it) }, chatRows(events))
        assertEquals(R.string.chat_switch_quota_exhausted, switch.reason.messageRes())
        assertEquals(R.string.chat_failure_route_exhausted, failure.reason.messageRes())
        val unsupported = switch.copy(reason = ProviderSwitchReason.TOOLS_UNSUPPORTED)
        val encoded = TaskEventJson.encode(unsupported)
        assertTrue(encoded.contains("\"reason\":\"tools_unsupported\""))
        assertEquals(unsupported, TaskEventJson.decode(encoded))
        assertEquals(R.string.chat_switch_tools_unsupported, unsupported.reason.messageRes())
    }

    @Test
    fun reopeningChatProjectsOneFallbackNoticeImmediatelyBeforeItsSavedReply() {
        val ordinary = TaskEventJson.decode(
            """{"type":"assistant_message","id":"ordinary","taskId":"a","at":1,"text":"Hello."}""",
        )
        val fallback = TaskEvent.AssistantMessage("fallback", "b", 2L, "Text alternative", textOnlyFallback = true)
        val failure = TaskEvent.TaskFailed("failure", "c", 4L, FailureReason.SERVER)
        val events = listOf(ordinary, fallback, TaskEvent.TaskFinished("finished", "b", 3L), failure)
        val reopened = events.map { TaskEventJson.decode(TaskEventJson.encode(it)) }

        val rows = chatRows(reopened)
        assertEquals(listOf(
            ChatRow.Event(ordinary),
            ChatRow.TextOnlyFallback(fallback.id),
            ChatRow.Event(fallback),
            ChatRow.Event(failure),
        ), rows)
        assertEquals(listOf("ordinary", "fallback:text_only_fallback", "fallback", "failure"), rows.map { it.key })
    }

    @Test
    fun previewUsesTheSamePersistedIdentityInChatAndLog() {
        val requested = TaskEvent.ToolCallRequested("request", "task", 1L, "", listOf(call))
        val messages = listOf(
            requested,
            TaskEvent.ToolResult("result", "task", 2L, "call", ToolOutcome(
                "Preview /unpublished.html",
                artifacts = listOf(ToolArtifact("site/INDEX.HTM", "text/plain")),
            )),
        )
        val events = messages.map { TaskEventJson.decode(TaskEventJson.encode(it)) }
        val chat = chatRows(events).filterIsInstance<ChatRow.Activity>().single()
        val log = actionLogRows(events).filterIsInstance<ActionLogRow.Action>().single()
        val artifact = chat.artifactIdentities("conversation").single()

        assertEquals(ArtifactIdentity("conversation", "result", "site/INDEX.HTM", "text/plain"), artifact)
        assertEquals(artifact, log.artifactIdentities("conversation").single())
        assertTrue(artifact.isHtml())
        assertFalse(artifact.copy(mediaType = "application/json").isHtml())
        assertEquals(0, artifact.publishedIndex("conversation", events))
        assertNull(artifact.publishedIndex("another-conversation", events))
        assertNull(artifact.copy(resultEventId = "request").publishedIndex("conversation", events))
        assertNull(artifact.copy(path = "unpublished.html").publishedIndex("conversation", events))
        assertTrue(chat.copy(resultEventId = null).artifactIdentities("conversation").isEmpty())
    }

    @Test
    fun approvalControlsRequireTheExactLiveUnresolvedRequest() {
        val toolApproval = ToolApproval("approval", call, RiskAssessment.DESTRUCTIVE, 12_000L)
        val requested = TaskEvent.ApprovalRequested("request", "task", 1L, toolApproval)
        val decision = TaskEvent.ApprovalResolved("resolution", "task", 2L, toolApproval.id, "call", ApprovalResolution.DENIED)
        val interrupted = TaskEvent.TaskFailed("ended", "task", 2L, FailureReason.INTERRUPTED)
        val deadline = 12_000L
        fun card(vararg events: TaskEvent) = chatRows(listOf(requested) + events).filterIsInstance<ChatRow.Approval>().single()

        assertTrue(card().canDecide(deadline, deadline - 1))
        assertFalse(card().canDecide(deadline, deadline))
        assertFalse(card().canDecide(null, 1L))
        assertTrue(card(decision.copy(taskId = "other")).canDecide(deadline, 1L))
        assertTrue(card(decision.copy(callId = "other")).canDecide(deadline, 1L))
        assertEquals(ApprovalResolution.DENIED, card(decision).resolution)
        assertFalse(card(decision).canDecide(deadline, 1L))
        assertFalse(card(interrupted).canDecide(deadline, 1L))
    }

    @Test
    fun theAllowAllOptionFollowsTheRequestAndAClosedCardSaysWhenItWasUsed() {
        val shell = TaskEvent.RequestedToolCall(ToolCall("shell-call", "shell_exec", "{}"), UiText("shell_exec"))
        val approval = ToolApproval("approval", shell, RiskAssessment.DESTRUCTIVE, 12_000L)
        fun rows(offered: Boolean, vararg extra: TaskEvent) = chatRows(
            listOf(TaskEvent.ApprovalRequested("request", "task", 1L, approval, conversationGrantOffered = offered)) + extra,
        ).filterIsInstance<ChatRow.Approval>().single()
        fun resolved(grant: Boolean) =
            TaskEvent.ApprovalResolved("resolution", "task", 2L, approval.id, "shell-call", ApprovalResolution.APPROVED, conversationGrant = grant)

        // The card shows the third option exactly when the stored request says it was offered.
        assertTrue(rows(true).event.conversationGrantOffered)
        assertFalse(rows(false).event.conversationGrantOffered)
        // An older stored request has no flag and offers nothing.
        val old = TaskEventJson.decode(
            TaskEventJson.encode(TaskEvent.ApprovalRequested("request", "task", 1L, approval)),
        ) as TaskEvent.ApprovalRequested
        assertFalse(old.conversationGrantOffered)

        val withGrant = rows(true, resolved(true))
        val plain = rows(true, resolved(false))
        assertTrue(withGrant.conversationGrant)
        assertFalse(plain.conversationGrant)
        assertEquals(ApprovalStatus.APPROVED, approvalStatus(withGrant, 12_000L, 5L))
        assertEquals(R.string.approval_approved_all, ApprovalStatus.APPROVED.labelRes(withGrant.conversationGrant))
        assertEquals(R.string.approval_approved, ApprovalStatus.APPROVED.labelRes(plain.conversationGrant))
        // Only an approval can say it; the other outcomes keep their own labels.
        assertEquals(R.string.approval_denied, ApprovalStatus.DENIED.labelRes(true))
    }

    @Test
    fun aCardOffersWhatItsRequestStoredAndAClosedCardSaysWhichRuleWasChosen() {
        val shell = TaskEvent.RequestedToolCall(ToolCall("shell-call", "shell_exec", "{}"), UiText("shell_exec"))
        val approval = ToolApproval("approval", shell, RiskAssessment.DESTRUCTIVE, 12_000L)
        val offered = listOf(
            ApprovalDecision.APPROVE, ApprovalDecision.DENY, ApprovalDecision.APPROVE_FOR_PROJECT, ApprovalDecision.BLOCK_FOR_PROJECT,
        )
        val request = TaskEvent.ApprovalRequested("request", "task", 1L, approval, offeredDecisions = offered)
        fun closed(decision: ApprovalResolution, rule: ProjectRuleEffect?) = chatRows(
            listOf(request, TaskEvent.ApprovalResolved("resolution", "task", 2L, approval.id, "shell-call", decision, projectRule = rule)),
        ).filterIsInstance<ChatRow.Approval>().single()

        val allowed = closed(ApprovalResolution.APPROVED, ProjectRuleEffect.ALLOW)
        val blocked = closed(ApprovalResolution.DENIED, ProjectRuleEffect.BLOCK)
        val declined = closed(ApprovalResolution.DENIED, null)
        assertEquals(offered, allowed.event.offered)
        assertEquals(ProjectRuleEffect.ALLOW, allowed.projectRule)
        assertEquals(R.string.approval_approved_project, ApprovalStatus.APPROVED.labelRes(projectRule = allowed.projectRule))
        assertEquals(R.string.approval_blocked_project, ApprovalStatus.DENIED.labelRes(projectRule = blocked.projectRule))
        assertEquals(R.string.approval_denied, ApprovalStatus.DENIED.labelRes(projectRule = declined.projectRule))
        assertEquals(R.string.approval_approved, ApprovalStatus.APPROVED.labelRes())
        // Only the closed card of a block reads as blocked: an allow never changes a decline's label.
        assertEquals(R.string.approval_denied, ApprovalStatus.DENIED.labelRes(projectRule = ProjectRuleEffect.ALLOW))
    }

    @Test
    fun theExtraChoicesHaveTheirOwnTextsAndTheShellKeyTalksAboutAllCommands() {
        assertNull(extraDecisionRes(ApprovalDecision.APPROVE, false))
        assertNull(extraDecisionRes(ApprovalDecision.DENY, true))
        assertEquals(R.string.approval_allow_all, extraDecisionRes(ApprovalDecision.APPROVE_FOR_CONVERSATION, true))
        assertEquals(R.string.approval_allow_project, extraDecisionRes(ApprovalDecision.APPROVE_FOR_PROJECT, false))
        assertEquals(R.string.approval_block_project, extraDecisionRes(ApprovalDecision.BLOCK_FOR_PROJECT, false))
        assertEquals(R.string.approval_allow_project_shell, extraDecisionRes(ApprovalDecision.APPROVE_FOR_PROJECT, true))
        assertEquals(R.string.approval_block_project_shell, extraDecisionRes(ApprovalDecision.BLOCK_FOR_PROJECT, true))
    }

    @Test
    fun scheduleCardTitlesAndFieldLabelsMapAllScheduleKeys() {
        assertEquals(R.string.tool_schedule_create, toolTitle(UiText(ScheduleToolProvider.CARD_CREATE)))
        assertEquals(R.string.tool_schedule_list, toolTitle(UiText(ScheduleToolProvider.CARD_LIST)))
        assertEquals(R.string.tool_schedule_update, toolTitle(UiText(ScheduleToolProvider.CARD_UPDATE)))
        assertEquals(R.string.tool_schedule_delete, toolTitle(UiText(ScheduleToolProvider.CARD_DELETE)))
        assertEquals(R.string.tool_unknown, toolTitle(UiText("card.schedule.future_unknown")))

        val scheduleFieldKeys = listOf(
            "prompt", "kind", "triggerAtMillis", "hour", "minute", "days", "zoneId", "scheduleId", "enabled", "allowShell",
        )
        for (key in scheduleFieldKeys) {
            assertNotEquals("Missing label for $key", 0, fieldLabel(key))
        }
    }

    @Test
    fun scheduleCardSummaryPreservesFullPromptFormats24And12HourTimesAndCoversActionTarget() {
        val longPrompt = "Line 1: Audit all project workspace files.\n" +
            "Line 2: " + "detailed verification requirement ".repeat(12) + "END"
        val epochMillis = ZonedDateTime.of(2026, 12, 15, 16, 45, 0, 0, ZoneId.of("UTC"))
            .toInstant()
            .toEpochMilli()
        val onceDescription = UiText(
            ScheduleToolProvider.CARD_CREATE,
            mapOf(
                "prompt" to JsonPrimitive(longPrompt),
                "kind" to JsonPrimitive("once"),
                "triggerAtMillis" to JsonPrimitive(epochMillis),
                "zoneId" to JsonPrimitive("UTC"),
            ),
        )

        fun summarize(description: UiText, is24Hour: Boolean) = scheduleCardSummary(
            description = description,
            is24Hour = is24Hour,
            locale = Locale.US,
            defaultZone = ZoneId.of("UTC"),
            dayLabel = { day ->
                when (day) {
                    ScheduleDayOfWeek.MONDAY -> "Mon"
                    ScheduleDayOfWeek.TUESDAY -> "Tue"
                    ScheduleDayOfWeek.WEDNESDAY -> "Wed"
                    ScheduleDayOfWeek.THURSDAY -> "Thu"
                    ScheduleDayOfWeek.FRIDAY -> "Fri"
                    ScheduleDayOfWeek.SATURDAY -> "Sat"
                    ScheduleDayOfWeek.SUNDAY -> "Sun"
                }
            },
            formatOnce = { formatted -> "Once · $formatted" },
            formatDaily = { time -> "Daily · $time" },
            formatWeekly = { days, time -> "Weekly ($days) · $time" },
        )

        val once24 = summarize(onceDescription, is24Hour = true)
        val once12 = summarize(onceDescription, is24Hour = false)
        assertNotNull(once24)
        assertNotNull(once12)
        // Full prompt is preserved verbatim with no truncation.
        assertEquals(longPrompt, once24!!.prompt)
        val timing24 = requireNotNull(once24.timing)
        val timing12 = requireNotNull(once12!!.timing)
        assertTrue(timing24.startsWith("Once · ") && timing24.endsWith("16:45 (UTC)"))
        assertTrue(timing12.startsWith("Once · ") && timing12.endsWith("4:45 PM (UTC)"))

        val onceDefaultZone = summarize(
            UiText(
                ScheduleToolProvider.CARD_CREATE,
                mapOf(
                    "prompt" to JsonPrimitive("Local once"),
                    "kind" to JsonPrimitive("once"),
                    "triggerAtMillis" to JsonPrimitive(epochMillis),
                ),
            ),
            is24Hour = true,
        )!!
        val localTiming = requireNotNull(onceDefaultZone.timing)
        assertTrue(localTiming.endsWith("16:45"))
        assertFalse(localTiming.contains("("))

        val dailyUpdate = UiText(
            ScheduleToolProvider.CARD_UPDATE,
            mapOf(
                "scheduleId" to JsonPrimitive("sched-42"),
                "prompt" to JsonPrimitive("Daily standup notes"),
                "kind" to JsonPrimitive("daily"),
                "hour" to JsonPrimitive(9),
                "minute" to JsonPrimitive(5),
                "enabled" to JsonPrimitive(false),
                "allowShell" to JsonPrimitive(true),
            ),
        )
        val dailySummary = summarize(dailyUpdate, is24Hour = true)!!
        assertEquals(true, dailySummary.allowShell)
        assertEquals(R.string.tool_schedule_shell_allowed, scheduleShellRes(true))
        assertEquals(R.string.tool_schedule_shell_asks, scheduleShellRes(false))
        // Only a JSON boolean says what commands may do; a card from before the permission says nothing.
        assertNull(once24.allowShell)
        assertNull(summarize(UiText(ScheduleToolProvider.CARD_CREATE, mapOf("prompt" to JsonPrimitive("x"), "allowShell" to JsonPrimitive("true"))), true)!!.allowShell)
        assertEquals("sched-42", dailySummary.scheduleId)
        assertEquals("Daily standup notes", dailySummary.prompt)
        assertEquals("Daily · 09:05", dailySummary.timing)
        assertEquals(false, dailySummary.enabled)
        assertEquals("Daily · 09:05 · Daily standup notes", scheduleEntrySummary(dailySummary))
        assertEquals(
            setOf("scheduleId", "prompt", "enabled", "allowShell", "kind", "triggerAtMillis", "hour", "minute", "days", "zoneId"),
            dailySummary.excludedCallFieldKeys(),
        )

        val dailyWithZone = summarize(
            UiText(
                ScheduleToolProvider.CARD_CREATE,
                mapOf(
                    "prompt" to JsonPrimitive("Tokyo standup"),
                    "kind" to JsonPrimitive("daily"),
                    "hour" to JsonPrimitive(9),
                    "minute" to JsonPrimitive(5),
                    "zoneId" to JsonPrimitive("Asia/Tokyo"),
                ),
            ),
            is24Hour = true,
        )!!
        assertEquals("Daily · 09:05 (Asia/Tokyo)", dailyWithZone.timing)

        val weeklyCreate = UiText(
            ScheduleToolProvider.CARD_CREATE,
            mapOf(
                "prompt" to JsonPrimitive("Weekly report"),
                "kind" to JsonPrimitive("weekly"),
                "hour" to JsonPrimitive(18),
                "minute" to JsonPrimitive(30),
                "days" to JsonPrimitive("friday,monday"),
            ),
        )
        val weekly12 = summarize(weeklyCreate, is24Hour = false)!!
        assertEquals("Weekly (Mon, Fri) · 6:30 PM", weekly12.timing)

        val weeklyWithZone = summarize(
            UiText(
                ScheduleToolProvider.CARD_CREATE,
                mapOf(
                    "prompt" to JsonPrimitive("Weekly NY report"),
                    "kind" to JsonPrimitive("weekly"),
                    "hour" to JsonPrimitive(18),
                    "minute" to JsonPrimitive(30),
                    "days" to JsonPrimitive("friday,monday"),
                    "zoneId" to JsonPrimitive("America/New_York"),
                ),
            ),
            is24Hour = false,
        )!!
        assertEquals("Weekly (Mon, Fri) · 6:30 PM (America/New_York)", weeklyWithZone.timing)

        val deleteSummary = summarize(
            UiText(ScheduleToolProvider.CARD_DELETE, mapOf("scheduleId" to JsonPrimitive("sched-99"))),
            is24Hour = true,
        )!!
        assertEquals("sched-99", deleteSummary.scheduleId)
        assertNull(deleteSummary.prompt)
        assertNull(deleteSummary.timing)
        assertEquals("sched-99", scheduleEntrySummary(deleteSummary))
        assertEquals(setOf("scheduleId"), deleteSummary.excludedCallFieldKeys())

        // schedule_list does not produce a schedule summary block.
        assertNull(summarize(UiText(ScheduleToolProvider.CARD_LIST), is24Hour = true))

        // actionTarget falls back to prompt or scheduleId when outcome.target is absent.
        val createCall = TaskEvent.RequestedToolCall(ToolCall("c1", "schedule_create", "{}"), onceDescription)
        val deleteCall = TaskEvent.RequestedToolCall(
            ToolCall("c2", "schedule_delete", "{}"),
            UiText(ScheduleToolProvider.CARD_DELETE, mapOf("scheduleId" to JsonPrimitive("sched-99"))),
        )
        assertEquals(longPrompt, actionTarget(createCall, null))
        assertEquals("sched-created", actionTarget(createCall, ToolOutcome("{}", target = "sched-created", succeeded = true)))
        assertEquals("sched-99", actionTarget(deleteCall, null))
    }

    @Test
    fun packageCardsHaveTitlesAndLabelsForEveryField() {
        assertEquals(R.string.tool_glibc_setup, toolTitle(UiText("glibc_setup")))
        assertEquals(R.string.tool_package_plan, toolTitle(UiText("package_plan")))
        assertEquals(R.string.tool_package_install, toolTitle(UiText("package_install")))
        for (key in listOf("packages", "dependencies", "environment", "project", "plan", "source", "sizeBytes", "version")) {
            assertNotEquals(key, 0, fieldLabel(key))
        }
    }

    @Test
    fun packageRemovalCardsHaveTitlesARiskLineAndLabelsForEveryField() {
        assertEquals(R.string.tool_package_remove_plan, toolTitle(UiText("package_remove_plan")))
        assertEquals(R.string.tool_package_remove, toolTitle(UiText("package_remove")))
        assertEquals(R.drawable.ic_lucide_trash_2, toolIcon("package_remove"))
        assertEquals(R.drawable.ic_lucide_scroll_text, toolIcon("package_remove_plan"))
        assertEquals(R.string.tool_risk_package_remove, riskLabelRes(RiskAssessment.DESTRUCTIVE, "package_remove"))
        for (key in listOf("plan", "packages", "alsoRemoved", "freedBytes", "environment")) {
            assertNotEquals(key, 0, fieldLabel(key))
        }
        assertEquals(PACKAGE_REMOVE_SUMMARY_FIELDS, approvalSummaryKeys(UiText("package_remove"), null))
        assertEquals(112.dp, callFieldScrollHeight("alsoRemoved", JsonPrimitive("libjq1 1.7.1-6")))
    }

    /** 6.18: pip and npm cards have their own titles and show ecosystem, location and registry first; Debian cards keep 6.17's face. */
    @Test
    fun languagePackageCardsHaveTitlesIconsAndEveryFieldOnTheFace() {
        assertEquals(R.string.tool_package_plan_registry, toolTitle(UiText("package_plan_registry")))
        assertEquals(R.string.tool_package_install_workspace, toolTitle(UiText("package_install_workspace")))
        assertEquals(R.drawable.ic_lucide_scroll_text, toolIcon("package_plan_registry"))
        assertEquals(R.drawable.ic_lucide_package, toolIcon("package_install_workspace"))
        assertTrue("package_plan_registry" in TOOL_CARD_KEYS && "package_install_workspace" in TOOL_CARD_KEYS)
        for (key in listOf("ecosystem", "location", "registry", "resolvedCount", "interpreterOrphans")) {
            assertNotEquals(key, 0, fieldLabel(key))
        }
        val install = UiText(
            "package_install_workspace",
            listOf("plan", "ecosystem", "location", "packages", "dependencies", "resolvedCount", "registry", "environment")
                .associateWith { JsonPrimitive("x") },
        )
        assertEquals(
            listOf("ecosystem", "location", "packages", "dependencies", "resolvedCount", "registry", "environment"),
            approvalFieldSplit(install, approvalSummaryKeys(install, null)).face,
        )
        val deb = UiText("package_install", listOf("plan", "packages", "dependencies", "source", "sizeBytes", "environment").associateWith { JsonPrimitive("x") })
        assertEquals(listOf("packages", "dependencies", "source", "sizeBytes", "environment"), approvalFieldSplit(deb, approvalSummaryKeys(deb, null)).face)
        assertEquals(112.dp, callFieldScrollHeight("interpreterOrphans", JsonPrimitive("pip:six 1.17.0")))
        assertTrue("interpreterOrphans" in PACKAGE_REMOVE_SUMMARY_FIELDS)
    }

    /** 9.11 removed shell_npm_install and shell_run_script; chats from before keep their rows, titles and fields. */
    @Test
    fun oldNpmAndScriptRowsFromHistoryStillRenderWithTheirTitlesAndFields() {
        val install = TaskEvent.RequestedToolCall(
            ToolCall("npm", "shell_npm_install", """{"package":"@lumynoid/json-tools"}"""),
            UiText("shell_npm_install", mapOf("package" to JsonPrimitive("@lumynoid/json-tools"))),
        )
        val format = TaskEvent.RequestedToolCall(
            ToolCall("fmt", "shell_run_script", """{"script":"format_json","input":"in.json","output":"out.json"}"""),
            UiText(
                "shell_run_script",
                mapOf("script" to JsonPrimitive("format_json"), "input" to JsonPrimitive("in.json"), "output" to JsonPrimitive("out.json")),
            ),
        )
        val stored = listOf(
            TaskEvent.ToolCallRequested("requested", "old", 1L, "", listOf(install, format)),
            TaskEvent.ToolResult("installed", "old", 2L, "npm", ToolOutcome("added 1 package", exitCode = 0, succeeded = true)),
            TaskEvent.ToolResult("formatted", "old", 3L, "fmt", ToolOutcome("Formatter failed.", exitCode = 1, succeeded = false)),
        ).map { TaskEventJson.decode(TaskEventJson.encode(it)) }

        val rows = chatRows(stored).filterIsInstance<ChatRow.Activity>()
        assertEquals(listOf("shell_npm_install", "shell_run_script"), rows.map { it.call.call.name })
        assertEquals(listOf(true, false), rows.map { it.outcome?.succeeded })
        assertEquals(R.string.tool_npm_install, toolTitle(rows[0].call.description))
        assertEquals(R.string.tool_run_script, toolTitle(rows[1].call.description))
        assertEquals(R.drawable.ic_lucide_package, toolIcon("shell_npm_install"))
        assertEquals(R.drawable.ic_lucide_square_terminal, toolIcon("shell_run_script"))
        for (key in rows.flatMap { it.call.description.args.keys }) assertNotEquals(key, 0, fieldLabel(key))
        assertEquals(R.string.tool_field_input, fieldLabel("input"))
        assertEquals(R.string.tool_field_script, fieldLabel("script"))
        assertEquals("@lumynoid/json-tools", actionTarget(rows[0].call, null))
        assertEquals("in.json", actionTarget(rows[1].call, null))
    }

    /** 9.12 removed shell_glibc_setup; chats from before keep its row with its old title, icon and fields. */
    @Test
    fun oldGlibcSetupRowFromHistoryStillRendersWithItsTitleIconAndFields() {
        val setup = TaskEvent.RequestedToolCall(
            ToolCall("glibc", "shell_glibc_setup", "{}"),
            UiText(
                "glibc_setup",
                mapOf("version" to JsonPrimitive("debian-13"), "source" to JsonPrimitive("https://x"), "sizeBytes" to JsonPrimitive(12)),
            ),
        )
        val stored = listOf(
            TaskEvent.ToolCallRequested("requested", "old", 1L, "", listOf(setup)),
            TaskEvent.ToolResult("installed", "old", 2L, "glibc", ToolOutcome("Installed debian-13.", target = "debian-13", succeeded = true)),
        ).map { TaskEventJson.decode(TaskEventJson.encode(it)) }

        val row = chatRows(stored).filterIsInstance<ChatRow.Activity>().single()
        assertEquals("shell_glibc_setup", row.call.call.name)
        assertEquals(true, row.outcome?.succeeded)
        assertEquals(R.string.tool_glibc_setup, toolTitle(row.call.description))
        assertEquals(R.drawable.ic_lucide_hard_drive_download, toolIcon("glibc_setup"))
        assertTrue("glibc_setup" in TOOL_CARD_KEYS)
        for (key in row.call.description.args.keys) assertNotEquals(key, 0, fieldLabel(key))
        assertEquals("debian-13", actionTarget(row.call, row.outcome))
    }

    @Test
    fun packageRunCardHasATitleAndLabelsForEveryField() {
        assertEquals(R.string.tool_package_run, toolTitle(UiText("package_run")))
        for (key in listOf("program", "arguments", "stdin", "directory", "timeout", "project", "workspace")) {
            assertNotEquals(key, 0, fieldLabel(key))
            // Everything a run will touch is on the card face, including a plain chat's own workspace (6.17).
            assertTrue(key, key in PACKAGE_RUN_SUMMARY_FIELDS)
        }
    }

    @Test
    fun theCommandFieldShowsInvisibleAndControlCharactersAsVisibleEscapes() {
        assertEquals("ls | wc -l\n\tdone é 😀", escapeInvisibleCharacters("ls | wc -l\n\tdone é 😀"))
        assertEquals("a\\u{200B}b", escapeInvisibleCharacters("a\u200Bb"))
        assertEquals("rm \\u{202E}txt.sh\\u{2066}\\u{2069}", escapeInvisibleCharacters("rm \u202Etxt.sh\u2066\u2069"))
        assertEquals("a\\u{0}b\\u{1B}[0m\\u{D}\\u{7F}\\u{85}", escapeInvisibleCharacters("a\u0000b\u001B[0m\r\u007F\u0085"))
        assertEquals("\\u{FEFF}x\\u{E0041}", escapeInvisibleCharacters("\uFEFFx" + String(Character.toChars(0xE0041))))
    }

    @Test
    fun shellExecCardHasATitleIconRiskLineAndLabelsForEveryFieldAndOldPackageRunCardsStillResolve() {
        val card = UiText("shell_exec")
        assertEquals(R.string.tool_shell_exec, toolTitle(card))
        assertEquals(R.drawable.ic_lucide_square_terminal, toolIcon("shell_exec"))
        assertEquals(R.string.tool_risk_shell_exec, riskLabelRes(RiskAssessment.DESTRUCTIVE, "shell_exec"))
        assertTrue("shell_exec" in TOOL_CARD_KEYS)
        for (key in listOf("command", "directory", "timeout", "project", "workspace")) {
            assertNotEquals(key, 0, fieldLabel(key))
            assertTrue(key, key in SHELL_EXEC_SUMMARY_FIELDS)
        }
        val args = mapOf("command" to JsonPrimitive("ls | wc -l"), "directory" to JsonPrimitive("/workspace"), "timeout" to JsonPrimitive("120"), "project" to JsonPrimitive("p"))
        val description = UiText("shell_exec", args)
        assertEquals(setOf("command", "directory", "timeout", "project"), approvalFieldSplit(description, approvalSummaryKeys(description, null)).face.toSet())
        assertEquals(160.dp, callFieldScrollHeight("command", JsonPrimitive("x")))

        // History: events stored before 11.1 keep their title, icon, risk line and summary.
        assertEquals(R.string.tool_package_run, toolTitle(UiText("package_run")))
        assertEquals(R.drawable.ic_lucide_square_terminal, toolIcon("package_run"))
        assertEquals(R.string.tool_risk_package_run, riskLabelRes(RiskAssessment.DESTRUCTIVE, "package_run"))
        assertTrue("package_run" in TOOL_CARD_KEYS)
        val old = UiText("package_run", mapOf("program" to JsonPrimitive("node"), "arguments" to JsonPrimitive("[]")))
        assertEquals(PACKAGE_RUN_SUMMARY_FIELDS, approvalSummaryKeys(old, null))
    }

    @Test
    fun backgroundProcessCardsHaveTitlesIconsRiskLineFieldLabelsAndTheStartCardShowsItsFieldsOnTheFace() {
        for ((key, title) in mapOf(
            "shell_process_start" to R.string.tool_shell_process_start,
            "shell_process_logs" to R.string.tool_shell_process_logs,
            "shell_process_list" to R.string.tool_shell_process_list,
            "shell_process_stop" to R.string.tool_shell_process_stop,
        )) {
            assertTrue(key, key in TOOL_CARD_KEYS)
            assertEquals(key, title, toolTitle(UiText(key)))
            assertNotEquals(key, TOOL_ICON_DEFAULT, toolIcon(key))
        }
        assertEquals(R.string.tool_risk_shell_process_start, riskLabelRes(RiskAssessment.DESTRUCTIVE, "shell_process_start"))
        for (key in listOf("port", "processId", "offset", "command", "directory")) assertNotEquals(key, 0, fieldLabel(key))
        val args = mapOf(
            "command" to JsonPrimitive("npm run dev"), "directory" to JsonPrimitive("/workspace"),
            "port" to JsonPrimitive("5173"), "workspace" to JsonPrimitive("chat"),
        )
        val card = UiText("shell_process_start", args)
        assertEquals(SHELL_PROCESS_START_SUMMARY_FIELDS, approvalSummaryKeys(card, null))
        assertEquals(args.keys, approvalFieldSplit(card, approvalSummaryKeys(card, null)).face.toSet())
    }
}
