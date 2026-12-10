package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.scheduler.ScheduleToolProvider
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ChatDesignTest {
    private val call = TaskEvent.RequestedToolCall(ToolCall("call", "shell_read_file", "{}"), UiText("shell_read_file"))

    private fun activity(outcome: ToolOutcome? = null, taskId: String = "task") =
        ChatRow.Activity("row", taskId, call, outcome)

    @Test
    fun everyToolTitleKeyHasItsOwnIconAndTitle() {
        for (key in TOOL_CARD_KEYS) {
            assertNotEquals("title for $key", R.string.tool_unknown, toolTitle(UiText(key)))
            assertNotEquals("icon for $key", TOOL_ICON_DEFAULT, toolIcon(key))
        }
        assertEquals(TOOL_ICON_DEFAULT, toolIcon("something_new"))
        assertEquals(TOOL_CARD_KEYS.size, TOOL_CARD_KEYS.toSet().size)
    }

    @Test
    fun everyFailureReasonHasAnIconAndOnlyGaugeAndKeyReadInTextColour() {
        for (reason in FailureReason.entries) assertNotEquals(reason.name, 0, failureIcon(reason))
        assertTrue(failureIconUsesText(failureIcon(FailureReason.AUTH_FAILED)))
        assertTrue(failureIconUsesText(failureIcon(FailureReason.BUDGET_EXHAUSTED)))
        assertFalse(failureIconUsesText(failureIcon(FailureReason.SERVER)))
        assertFalse(failureIconUsesText(failureIcon(FailureReason.INTERRUPTED)))
    }

    @Test
    fun activityStatusNeverShowsMissingEvidenceAsSuccess() {
        assertEquals(ActivityStatus.RUNNING, activityStatus(activity(), "task"))
        assertEquals(ActivityStatus.NO_RESULT, activityStatus(activity(), null))
        assertEquals(ActivityStatus.NO_RESULT, activityStatus(activity(), "other-task"))
        assertEquals(ActivityStatus.SUCCEEDED, activityStatus(activity(ToolOutcome("ok", succeeded = true)), "task"))
        assertEquals(ActivityStatus.FAILED, activityStatus(activity(ToolOutcome("no", succeeded = false)), null))
        assertEquals(ActivityStatus.FAILED, activityStatus(activity(ToolOutcome("no", exitCode = 2)), null))
        // A nonzero exit wins over a tool that still marked success; this is the safer reading.
        assertEquals(ActivityStatus.FAILED, activityStatus(activity(ToolOutcome("x", exitCode = 1, succeeded = true)), null))
        assertEquals(ActivityStatus.SUCCEEDED, activityStatus(activity(ToolOutcome("ok", exitCode = 0, succeeded = true)), null))
        // No typed verdict and no exit code, or a zero exit without a verdict: not confirmed.
        assertEquals(ActivityStatus.UNCONFIRMED, activityStatus(activity(ToolOutcome("?")), null))
        assertEquals(ActivityStatus.UNCONFIRMED, activityStatus(activity(ToolOutcome("?", exitCode = 0)), null))
        // A result ends the running state even while the task is still running.
        assertEquals(ActivityStatus.UNCONFIRMED, activityStatus(activity(ToolOutcome("?")), "task"))
    }

    @Test
    fun chatRowsCarryTheRequestingTask() {
        val requested = TaskEvent.ToolCallRequested("request", "task-9", 1L, "", listOf(call))
        val row = chatRows(listOf(requested)).single() as ChatRow.Activity
        assertEquals("task-9", row.taskId)
        val result = TaskEvent.ToolResult("result", "task-9", 2L, "call", ToolOutcome("done", succeeded = true))
        assertEquals("task-9", (chatRows(listOf(requested, result)).single() as ChatRow.Activity).taskId)
    }

    private fun approvalRow(
        key: String,
        args: Map<String, JsonPrimitive>,
        id: String = "approval-$key",
        risk: RiskAssessment = RiskAssessment.EGRESS,
        resolution: ApprovalResolution? = null,
        closed: Boolean = false,
        taskId: String = "task",
    ): ChatRow.Approval {
        val description = UiText(key, args)
        val approval = ToolApproval(id, TaskEvent.RequestedToolCall(ToolCall("call-$id", "tool", "{}"), description), risk, 10_000L)
        return ChatRow.Approval(TaskEvent.ApprovalRequested("event-$id", taskId, 1L, approval), resolution, closed)
    }

    private fun prim(vararg pairs: Pair<String, String>) = pairs.associate { (k, v) -> k to JsonPrimitive(v) }

    @Test
    fun approvalFaceAndDetailsTogetherShowEveryArgumentOfEveryKind() {
        val extra = "unexpectedField" to "kept"
        val kinds = mapOf(
            "shell_create_file" to prim("path" to "a.txt", "expectedSha256" to "abc", extra),
            "shell_replace_file" to prim("path" to "a.txt", "expectedSha256" to "abc", extra),
            "runtime_setup" to prim("version" to "1", "source" to "https://x", "sizeBytes" to "12", extra),
            "glibc_setup" to prim("version" to "1", "source" to "https://x", "sizeBytes" to "12", extra),
            "package_plan" to prim("packages" to "[]", "dependencies" to "[]", "source" to "s", "environment" to "e", "project" to "p", "plan" to "digest", extra),
            "package_install" to prim("packages" to "[]", "sizeBytes" to "9", "plan" to "digest", "project" to "p", extra),
            "package_run" to prim("program" to "node", "arguments" to "[]", "stdin" to "", "directory" to "/", "timeout" to "5", "project" to "p", extra),
            "shell_exec" to prim("command" to "ls | wc -l", "directory" to "/workspace", "timeout" to "120", "project" to "p", extra),
            "package_remove" to prim("plan" to "digest", "packages" to "jq 1", "alsoRemoved" to "none", "freedBytes" to "9", "environment" to "e", extra),
            // 6.18: pip and npm cards.
            "package_plan_registry" to prim("packages" to "six", "ecosystem" to "pip", "location" to "global", "registry" to "pypi.org", "environment" to "e", extra),
            "package_install_workspace" to prim(
                "plan" to "digest", "ecosystem" to "npm", "location" to "chat_workspace", "packages" to "cowsay 1.6.0",
                "dependencies" to "none", "resolvedCount" to "2", "registry" to "registry.npmjs.org", "environment" to "e", extra,
            ),
            "skill_install" to prim("skill" to "s", "skillVersion" to "1", "skillSha256" to "h", "skillArchiveSha256" to "h2", "skillSourceDocument" to "d", extra),
            "skill_run" to prim("skill" to "s", "skillCommand" to "c", "skillInput" to "i", "skillInputSha256" to "h", "skillInternet" to "true", extra),
            "web_read" to prim("url" to "https://example.com/page", extra),
            "web_search" to prim("query" to "q", "destination" to "d", extra),
            // 6.14: the skill source tools.
            "skill_search" to prim("query" to "pdf", "destination" to "skills.sh", extra),
            "skill_install_plan" to prim("locator" to "acme/skills/pdf", "host" to "github.com", extra),
        )
        for ((key, args) in kinds) {
            val description = UiText(key, args)
            val split = approvalFieldSplit(description, approvalSummaryKeys(description, null))
            assertEquals(key, args.keys, (split.face + split.details).toSet())
            assertEquals("$key lists no field twice", args.size, split.face.size + split.details.size)
            assertTrue("$key keeps the unknown field in the details", "unexpectedField" in split.details)
        }
        val url = UiText("web_read", kinds.getValue("web_read"))
        assertEquals(listOf("url"), approvalFieldSplit(url, approvalSummaryKeys(url, null)).face)
        val replace = UiText("shell_replace_file", kinds.getValue("shell_replace_file"))
        assertEquals(listOf("expectedSha256", "unexpectedField"), approvalFieldSplit(replace, approvalSummaryKeys(replace, null)).details)
    }

    /** 6.13: the install card names the folder's revision, file count, size and files; skill_read has its own label. */
    @Test
    fun folderInstallCardsShowEveryFieldOnTheFaceAndSkillReadHasALabel() {
        val card = UiText("skill_install", prim(
            "skill" to "fixture", "skillVersion" to "1.0.0", "source" to "local-document", "skillSourceDocument" to "fixture.zip",
            "package" to "p", "skillRevision" to "97e5", "skillFileCount" to "4", "skillTotalBytes" to "612",
            "skillFiles" to "SKILL.md\nscripts/hello.py",
        ))
        val split = approvalFieldSplit(card, approvalSummaryKeys(card, null))
        assertEquals(card.args.keys, split.face.toSet())
        assertTrue(split.details.isEmpty())
        for ((key, label) in mapOf(
            "skillRevision" to R.string.tool_field_skill_revision,
            "skillFileCount" to R.string.tool_field_skill_file_count,
            "skillTotalBytes" to R.string.tool_field_skill_total_bytes,
            "skillFiles" to R.string.tool_field_skill_files,
            "offset" to R.string.tool_field_offset,
        )) assertEquals(key, label, fieldLabel(key))
        assertTrue("skill_read" in TOOL_CARD_KEYS)
        assertEquals(R.string.tool_skill_read, toolTitle(UiText("skill_read")))
        assertEquals("fixture · local file · 1.0.0", skillMeta("fixture", "local file", "1.0.0", "97e5".repeat(16)))
        assertEquals("legacy · bundled · 97e597e597e5", skillMeta("legacy", "bundled", null, "97e5".repeat(16)))
    }

    /** 6.14: search and download cards have their own titles and icons; a GitHub install card shows its commit on the face. */
    @Test
    fun skillSourceCardsHaveTitlesIconsAndLabelsAndTheCommitIsOnTheInstallCardFace() {
        for ((key, expected) in mapOf(
            "skill_search" to (R.string.tool_skill_search to R.drawable.ic_lucide_search),
            "skill_install_plan" to (R.string.tool_skill_install_plan to R.drawable.ic_lucide_hard_drive_download),
        )) {
            assertTrue(key in TOOL_CARD_KEYS)
            assertEquals(key, expected.first, toolTitle(UiText(key)))
            assertEquals(key, expected.second, toolIcon(key))
        }
        for ((key, label) in mapOf(
            "locator" to R.string.tool_field_locator,
            "host" to R.string.tool_field_host,
            "skillCommit" to R.string.tool_field_skill_commit,
        )) assertEquals(key, label, fieldLabel(key))
        val card = UiText("skill_install", prim(
            "skill" to "pdf", "skillVersion" to "1.0", "source" to "https://github.com/acme/skills/tree/${"a".repeat(40)}/skills/pdf",
            "skillCommit" to "a".repeat(40), "skillRevision" to "97e5", "skillFileCount" to "3", "skillTotalBytes" to "90",
            "skillFiles" to "SKILL.md",
        ))
        val split = approvalFieldSplit(card, approvalSummaryKeys(card, null))
        assertEquals(card.args.keys, split.face.toSet())
        val plan = UiText("skill_install_plan", prim("locator" to "acme/skills/pdf", "host" to "github.com"))
        assertEquals(listOf("locator", "host"), approvalFieldSplit(plan, approvalSummaryKeys(plan, null)).face)
        assertEquals(R.string.tool_risk_egress, riskLabelRes(RiskAssessment.EGRESS, "skill_install_plan"))
    }

    /** 6.12 removed the skill runtime; chats that hold its cards and FINANCIAL approvals still open with their labels. */
    @Test
    fun oldSkillRuntimeCardsKeepTheirLabelsIconsAndFields() {
        val history = mapOf(
            "skill_run" to (R.string.tool_skill_run to R.drawable.ic_lucide_puzzle),
            "skill_account_pair" to (R.string.tool_skill_account_pair to R.drawable.ic_lucide_key_round),
            "skill_account_read" to (R.string.tool_skill_account_read to R.drawable.ic_lucide_key_round),
            "skill_financial_preview" to (R.string.tool_skill_financial_preview to R.drawable.ic_lucide_shield_check),
            "skill_financial_execute" to (R.string.tool_skill_financial_execute to R.drawable.ic_lucide_shield_check),
        )
        for ((key, labels) in history) {
            assertTrue(key, key in TOOL_CARD_KEYS)
            assertEquals(key, labels.first, toolTitle(UiText(key)))
            assertEquals(key, labels.second, toolIcon(key))
        }
        assertEquals(R.string.tool_risk_skill_run, riskLabelRes(RiskAssessment.EGRESS, "skill_run"))
        assertEquals(R.string.tool_risk_financial, riskLabelRes(RiskAssessment.FINANCIAL, "skill_financial_execute"))
        assertEquals(R.drawable.ic_lucide_triangle_alert, riskIcon(RiskAssessment.FINANCIAL))
        // Install cards from before 6.12 named an entrypoint and an offline command grant.
        for ((key, label) in mapOf(
            "skillEntrypoint" to R.string.tool_field_skill_entrypoint,
            "skillOfflineCommands" to R.string.tool_field_skill_offline_commands,
            "skillCommand" to R.string.tool_field_skill_command,
            "skillInternet" to R.string.tool_field_skill_internet,
            "skillAccountReads" to R.string.tool_field_skill_account_reads,
            "financialAsset" to R.string.tool_field_financial_asset,
            "financialAmount" to R.string.tool_field_financial_amount,
            "financialDestination" to R.string.tool_field_financial_destination,
            "financialNetwork" to R.string.tool_field_financial_network,
        )) assertEquals(key, label, fieldLabel(key))

        val stored = listOf(
            approvalRow("skill_install", prim(
                "skill" to "s", "skillVersion" to "1", "skillSha256" to "h", "source" to "local-document",
                "package" to "p", "skillArchiveSha256" to "h2", "skillEntrypoint" to "index.cjs",
                "skillOfflineCommands" to "[[\"status\"]]",
            ), risk = RiskAssessment.PERSISTENT),
            approvalRow("skill_run", prim(
                "skill" to "s", "skillVersion" to "1", "skillSha256" to "h", "skillArchiveSha256" to "h2",
                "skillCommand" to "[\"node\",\"index.cjs\",\"status\"]", "skillInternet" to "true",
            )),
            approvalRow("skill_account_read", prim("skill" to "s", "skillAccountReads" to "1")),
            approvalRow("skill_financial_execute", prim(
                "skill" to "s", "financialAsset" to "TST", "financialAmount" to "1000.5",
                "financialDestination" to "d", "financialNetwork" to "n",
            ), risk = RiskAssessment.FINANCIAL, resolution = ApprovalResolution.APPROVED),
        )
        for (row in stored) {
            val description = row.event.approval.call.description
            val split = approvalFieldSplit(description, approvalSummaryKeys(description, null))
            assertEquals(description.key, description.args.keys, (split.face + split.details).toSet())
            val expected = if (row.resolution == ApprovalResolution.APPROVED) ApprovalStatus.APPROVED else ApprovalStatus.INACTIVE
            assertEquals(description.key, expected, approvalStatus(row, null, 1L))
        }
    }

    @Test
    fun scheduleApprovalFieldsAreSummarisedOrKept() {
        fun summary(description: UiText) = scheduleCardSummary(
            description, is24Hour = true, locale = Locale.US,
            dayLabel = { it.name }, formatOnce = { "once $it" }, formatDaily = { "daily $it" }, formatWeekly = { d, t -> "$d $t" },
        )
        val withTiming = UiText(
            ScheduleToolProvider.CARD_CREATE,
            prim(
                ScheduleToolProvider.UI_PROMPT to "Water the plants",
                ScheduleToolProvider.UI_KIND to "daily",
                ScheduleToolProvider.UI_HOUR to "8",
                ScheduleToolProvider.UI_MINUTE to "30",
                "unexpectedField" to "kept",
            ),
        )
        val summarised = summary(withTiming)!!
        val split = approvalFieldSplit(withTiming, approvalSummaryKeys(withTiming, summarised))
        assertEquals(withTiming.args.keys, (split.face + split.details).toSet())
        assertEquals(listOf("unexpectedField"), split.details)
        assertEquals("daily 08:30", summarised.timing)

        // Timing that cannot be read stays visible as its raw fields instead of vanishing.
        val broken = UiText(
            ScheduleToolProvider.CARD_CREATE,
            prim(ScheduleToolProvider.UI_PROMPT to "Task", ScheduleToolProvider.UI_KIND to "weekly", ScheduleToolProvider.UI_HOUR to "8"),
        )
        val brokenSummary = summary(broken)!!
        assertNull(brokenSummary.timing)
        val brokenSplit = approvalFieldSplit(broken, approvalSummaryKeys(broken, brokenSummary))
        assertEquals(broken.args.keys, (brokenSplit.face + brokenSplit.details).toSet())
        assertEquals(setOf(ScheduleToolProvider.UI_KIND, ScheduleToolProvider.UI_HOUR), brokenSplit.details.toSet())
    }

    @Test
    fun approvalStatusFollowsTheRecordAndTheClock() {
        val deadline = 5_000L
        val pending = approvalRow("shell_read_file", emptyMap())
        assertEquals(ApprovalStatus.PENDING, approvalStatus(pending, deadline, 4_999L))
        assertEquals(ApprovalStatus.EXPIRED, approvalStatus(pending, deadline, 5_000L))
        assertEquals(ApprovalStatus.INACTIVE, approvalStatus(pending, null, 1L))
        assertEquals(ApprovalStatus.INACTIVE, approvalStatus(pending.copy(closed = true), deadline, 1L))
        assertEquals(ApprovalStatus.APPROVED, approvalStatus(pending.copy(resolution = ApprovalResolution.APPROVED), deadline, 1L))
        assertEquals(ApprovalStatus.DENIED, approvalStatus(pending.copy(resolution = ApprovalResolution.DENIED), null, 9L))
        assertEquals(ApprovalStatus.EXPIRED, approvalStatus(pending.copy(resolution = ApprovalResolution.EXPIRED), null, 9L))
        assertEquals(ApprovalStatus.CANCELLED, approvalStatus(pending.copy(resolution = ApprovalResolution.CANCELLED), null, 9L))
    }

    @Test
    fun statusLineWaitsOnlyForAnApprovalOfTheRunningTask() {
        val deadlines = mapOf("event-approval-a" to 5_000L)
        val waiting = approvalRow("shell_read_file", emptyMap(), id = "approval-a")
        val rows = listOf<ChatRow>(waiting)
        assertEquals(StatusLine.NONE, statusLine(rows, null, deadlines, 1L))
        assertEquals(StatusLine.WAITING, statusLine(rows, "task", deadlines, 4_999L))
        // Expired, resolved or another task's approval is not something the user is being waited on for.
        assertEquals(StatusLine.WORKING, statusLine(rows, "task", deadlines, 5_000L))
        assertEquals(StatusLine.WORKING, statusLine(rows, "other", deadlines, 1L))
        assertEquals(StatusLine.WORKING, statusLine(listOf(waiting.copy(resolution = ApprovalResolution.APPROVED)), "task", deadlines, 1L))
        assertEquals(StatusLine.WORKING, statusLine(listOf(activity()), "task", deadlines, 1L))
        assertEquals(StatusLine.WORKING, statusLine(emptyList(), "task", emptyMap(), 1L))
    }

    @Test
    fun setupSheetOffersOnlyAPendingSetupApprovalOnce() {
        val runtime = approvalRow("runtime_setup", prim("sizeBytes" to "1048576"), id = "a-runtime")
        val glibc = approvalRow("glibc_setup", prim("sizeBytes" to "2097152"), id = "a-glibc")
        val other = approvalRow("shell_read_file", prim("path" to "a"), id = "a-other")
        val deadlines = listOf(runtime, glibc, other).associate { it.event.id to 5_000L }
        val rows = listOf<ChatRow>(other, runtime, glibc)

        assertEquals(runtime, setupSheetApproval(rows, deadlines, 1L, emptySet()))
        // Dismissed ids are remembered by approval id, so the same approval never reopens the sheet.
        assertEquals(glibc, setupSheetApproval(rows, deadlines, 1L, listOf("a-runtime")))
        assertNull(setupSheetApproval(rows, deadlines, 1L, listOf("a-runtime", "a-glibc")))
        assertNull(setupSheetApproval(listOf(other), deadlines, 1L, emptySet()))
        assertNull(setupSheetApproval(rows, deadlines, 5_000L, emptySet()))
        assertNull(setupSheetApproval(rows, emptyMap(), 1L, emptySet()))
        assertNull(setupSheetApproval(listOf(runtime.copy(resolution = ApprovalResolution.DENIED)), deadlines, 1L, emptySet()))
        assertNull(setupSheetApproval(listOf(runtime.copy(closed = true)), deadlines, 1L, emptySet()))
        assertNull(setupSheetApproval(emptyList(), deadlines, 1L, emptySet()))
    }

    @Test
    fun setupSizeIsNeverInvented() {
        assertEquals(1_048_576L, setupDownloadBytes(approvalRow("runtime_setup", prim("sizeBytes" to "1048576"))))
        assertNull(setupDownloadBytes(approvalRow("runtime_setup", emptyMap())))
        assertNull(setupDownloadBytes(approvalRow("runtime_setup", prim("sizeBytes" to "many"))))
        assertNull(setupDownloadBytes(approvalRow("runtime_setup", prim("sizeBytes" to "0"))))
    }

    @Test
    fun riskLineAndDomain() {
        assertNull(riskLabelRes(RiskAssessment.LOCAL_WRITE, "shell_create_file"))
        assertNull(riskLabelRes(RiskAssessment.READ_ONLY, "shell_read_file"))
        assertEquals(R.string.tool_risk_package_run, riskLabelRes(RiskAssessment.DESTRUCTIVE, "package_run"))
        assertEquals(R.string.tool_risk_package_remove, riskLabelRes(RiskAssessment.DESTRUCTIVE, "package_remove"))
        assertEquals(R.string.tool_risk_destructive, riskLabelRes(RiskAssessment.DESTRUCTIVE, "shell_replace_file"))
        assertEquals(R.string.tool_risk_skill_run, riskLabelRes(RiskAssessment.EGRESS, "skill_run"))
        assertEquals("example.com", urlDomain("https://example.com/a/b?q=1"))
        assertEquals("example.com", urlDomain(" https://user@example.com:8443/x "))
        assertNull(urlDomain("mailto:someone@example.com"))
        assertNull(urlDomain("not an address"))
        assertNull(urlDomain(""))
    }
}
