package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PermissionSource
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolArtifact
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.withExcerpt
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionLogTest {
    private fun call(id: String, name: String = "shell_read_file", args: Map<String, String> = emptyMap()) =
        TaskEvent.RequestedToolCall(
            ToolCall(id, name, "{}"),
            UiText(name, args.mapValues { (_, value) -> JsonPrimitive(value) }),
        )

    private fun requested(id: String, taskId: String, vararg calls: TaskEvent.RequestedToolCall, denied: List<String> = emptyList()) =
        TaskEvent.ToolCallRequested(id, taskId, 1L, "", calls.toList(), denied)

    private fun result(
        id: String, taskId: String, callId: String, outcome: ToolOutcome,
        viaConversationGrant: Boolean = false, permissionSource: PermissionSource? = null,
    ) = TaskEvent.ToolResult(id, taskId, 2L, callId, outcome, viaConversationGrant = viaConversationGrant, permissionSource = permissionSource)

    private fun actions(events: List<TaskEvent>) = actionLogRows(events).filterIsInstance<ActionLogRow.Action>()

    @Test
    fun resultsJoinByTaskAndCallWithoutMovingRequests() {
        val a = call("a")
        val b = call("b")
        val outcomeA = ToolOutcome("output a", target = "a.txt", succeeded = true)
        val outcomeB = ToolOutcome("output b", succeeded = false)
        val events = listOf(
            requested("r1", "t1", a, b),
            requested("r2", "t2", call("a")),
            result("res-b", "t1", "b", outcomeB),
            result("res-a", "t1", "a", outcomeA),
            result("res-other", "t2", "a", ToolOutcome("other task")),
        )
        val rows = actions(events)

        assertEquals(listOf("r1:a", "r1:b", "r2:a"), rows.map { it.key })
        assertEquals(outcomeA, rows[0].outcome)
        assertEquals("res-a", rows[0].resultEventId)
        assertEquals(outcomeB, rows[1].outcome)
        assertEquals("res-b", rows[1].resultEventId)
        assertEquals("other task", rows[2].outcome?.output)
        assertEquals(ActionStatus.SUCCEEDED, rows[0].status())
        assertEquals(ActionStatus.FAILED, rows[1].status())
    }

    @Test
    fun modelGetsAMarkedFileExcerptWhileActionLogStillDisplaysAll200KiB() {
        val prefix = "first line\n"
        val tail = "\nlast line"
        val content = prefix + "x".repeat(200 * 1024 - prefix.length - tail.length) + tail
        val digest = "ae".repeat(32)
        val output = buildJsonObject {
            put("content", content)
            put("sha256", digest)
        }.toString()
        val instructions = "  Use the project conventions.\n"
        val read = call("read")
        val events = listOf(
            TaskEvent.UserMessage("u1", "old", 0L, Origin.User, "read the file"),
            requested("r1", "old", read),
            result("res", "old", "read", ToolOutcome(output, truncationHint = TruncationHint.FILE_CONTENT)),
            TaskEvent.AssistantMessage("a1", "old", 3L, "read it"),
            TaskEvent.UserMessage("u2", "current", 4L, Origin.User, "next question"),
        )

        val fitted = requireNotNull(ContextAssembler.capture(events, "current", instructions).fit(contextLimit = 12_000))
        // The app's base prompt comes first, then the project's instructions.
        assertTrue(fitted.messages.first().content.startsWith("You are Lumy"))
        val messages = fitted.messages.drop(1)
        assertEquals(
            listOf(Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER),
            messages.map { it.role },
        )
        assertEquals(instructions, messages.first().content)
        assertEquals(read.call, messages[2].toolCalls.single())
        val reply = messages[3]
        assertEquals(read.call.id, reply.toolCallId)
        val modelResult = Json.parseToJsonElement(reply.content).jsonObject
        val excerpt = modelResult.getValue("content").jsonPrimitive.content
        assertEquals(digest, modelResult.getValue("sha256").jsonPrimitive.content)
        assertEquals(content.take(32 * 1024), excerpt)
        assertEquals((32 * 1024).toString(), modelResult.getValue("nextOffset").jsonPrimitive.content)

        val storedOutput = requireNotNull(actions(events).single().outcome).output
        assertEquals(output, outputChunks(storedOutput).joinToString(""))
    }

    @Test
    fun explicitVerdictsWinAndLegacyNonzeroExitIsFailed() {
        val events = listOf(
            requested("r1", "t", call("a"), call("b"), call("c"), call("d")),
            result("x1", "t", "a", ToolOutcome("ran", exitCode = 0, succeeded = false)),
            result("x2", "t", "b", ToolOutcome("legacy zero", exitCode = 0)),
            result("x3", "t", "c", ToolOutcome("legacy failure", exitCode = 1)),
            result("x4", "t", "d", ToolOutcome("legacy unknown")),
        )
        assertEquals(
            listOf(ActionStatus.FAILED, ActionStatus.UNCONFIRMED, ActionStatus.FAILED, ActionStatus.UNCONFIRMED),
            actions(events).map { it.status() },
        )
    }

    @Test
    fun preflightDenialMarksTheAssessedCallAndBlocksTheWholeBatch() {
        val events = listOf(
            requested("r1", "t", call("first"), call("denied"), call("later"), denied = listOf("denied")),
            TaskEvent.TaskFailed("end", "t", 3L, FailureReason.TOOL_DENIED),
        )
        val rows = actions(events)
        assertEquals(
            listOf(ActionStatus.NOT_RUN_BATCH, ActionStatus.DENIED_PREFLIGHT, ActionStatus.NOT_RUN_BATCH),
            rows.map { it.status() },
        )
        assertTrue(rows.all { it.outcome == null })

        // Chat keeps its existing blocked error instead of result-less activity cards.
        val chat = chatRows(events)
        assertEquals(listOf("end"), chat.map { it.key })
        assertTrue(chat.single() is ChatRow.Event)
    }

    @Test
    fun executionDenialIsDistinctAndNeverOverwritesAStoredResult() {
        val events = listOf(
            requested("r1", "t", call("a"), call("b")),
            TaskEvent.ToolExecutionDenied("d1", "t", 2L, "a"),
            result("x1", "t", "b", ToolOutcome("kept", succeeded = true)),
            TaskEvent.ToolExecutionDenied("d2", "t", 3L, "b"),
        )
        val rows = actions(events)
        assertEquals(ActionStatus.DENIED_EXECUTION, rows[0].status())
        assertEquals(ActionStatus.SUCCEEDED, rows[1].status())
        assertEquals("kept", rows[1].outcome?.output)
    }

    @Test
    fun approvalDecisionsJoinOnlyTheExactApprovalAndCall() {
        val approval = ToolApproval("ap", call("a"), RiskAssessment.DESTRUCTIVE, 10L)
        val base = listOf(
            requested("r1", "t", call("a")),
            TaskEvent.ApprovalRequested("ar", "t", 2L, approval),
        )
        fun statusWith(vararg extra: TaskEvent) = actions(base + extra).single().status()

        assertEquals(ActionStatus.AWAITING_APPROVAL, statusWith())
        assertEquals(
            ActionStatus.AWAITING_APPROVAL,
            statusWith(TaskEvent.ApprovalResolved("wrong", "t", 3L, "other-approval", "a", ApprovalResolution.DENIED)),
        )
        assertEquals(
            ActionStatus.AWAITING_APPROVAL,
            statusWith(TaskEvent.ApprovalResolved("wrong", "t", 3L, "ap", "other-call", ApprovalResolution.DENIED)),
        )
        assertEquals(
            ActionStatus.APPROVAL_DENIED,
            statusWith(TaskEvent.ApprovalResolved("ok", "t", 3L, "ap", "a", ApprovalResolution.DENIED)),
        )
        assertEquals(
            ActionStatus.APPROVAL_EXPIRED,
            statusWith(TaskEvent.ApprovalResolved("ok", "t", 3L, "ap", "a", ApprovalResolution.EXPIRED)),
        )
        assertEquals(
            ActionStatus.APPROVAL_CANCELLED,
            statusWith(TaskEvent.ApprovalResolved("ok", "t", 3L, "ap", "a", ApprovalResolution.CANCELLED)),
        )
        assertEquals(
            ActionStatus.SUCCEEDED,
            statusWith(
                TaskEvent.ApprovalResolved("ok", "t", 3L, "ap", "a", ApprovalResolution.APPROVED),
                result("x", "t", "a", ToolOutcome("done", succeeded = true)),
            ),
        )
    }

    @Test
    fun aCallThatRanUnderTheChatGrantIsMarkedAndAnOrdinaryOneIsNot() {
        val events = listOf(
            requested("r1", "t", call("a")),
            result("x1", "t", "a", ToolOutcome("one", succeeded = true), viaConversationGrant = true),
            requested("r2", "t", call("b")),
            result("x2", "t", "b", ToolOutcome("two", succeeded = true)),
        )
        val rows = actions(events)

        // The old flag reads as the chat permission.
        assertEquals(listOf(PermissionSource.CONVERSATION, null), rows.map { it.source })
        // A stored result without its request keeps the marker too.
        val orphan = actions(listOf(result("x3", "t", "lost", ToolOutcome("three"), viaConversationGrant = true))).single()
        assertEquals(PermissionSource.CONVERSATION, orphan.source)
        // An older stored result has no marker.
        val oldResult = TaskEventJson.decode(TaskEventJson.encode(result("x4", "t", "a", ToolOutcome("four"))))
        assertFalse((oldResult as TaskEvent.ToolResult).viaConversationGrant)
        assertNull(oldResult.source)
    }

    @Test
    fun theLogWordsAnApprovalAsTheClosedCardDoes() {
        fun row(decision: ApprovalResolution, rule: ProjectRuleEffect?): ActionLogRow.Action {
            val approval = ToolApproval("a", call("a"), RiskAssessment.DESTRUCTIVE, 9L)
            return actions(
                listOf(
                    TaskEvent.ApprovalRequested("q", "t", 1L, approval),
                    TaskEvent.ApprovalResolved("x", "t", 2L, "a", "a", decision, projectRule = rule),
                ),
            ).single()
        }
        val allowed = row(ApprovalResolution.APPROVED, ProjectRuleEffect.ALLOW)
        val blocked = row(ApprovalResolution.DENIED, ProjectRuleEffect.BLOCK)
        assertEquals(ProjectRuleEffect.ALLOW, allowed.approvalProjectRule)
        assertEquals(R.string.approval_approved_project, allowed.approvalResolution!!.approvalLabelRes(allowed.approvalProjectRule))
        assertEquals(R.string.approval_blocked_project, blocked.approvalResolution!!.approvalLabelRes(blocked.approvalProjectRule))
        val plain = row(ApprovalResolution.DENIED, null)
        assertEquals(R.string.approval_denied, plain.approvalResolution!!.approvalLabelRes(plain.approvalProjectRule))
        assertEquals(R.string.approval_approved, ApprovalResolution.APPROVED.approvalLabelRes())
    }

    @Test
    fun aCallThatRanUnderAProjectRuleSaysSoInTheLog() {
        val events = listOf(
            requested("r1", "t", call("a")),
            result("x1", "t", "a", ToolOutcome("one", succeeded = true), permissionSource = PermissionSource.PROJECT_RULE),
        )
        val row = actions(events).single()
        assertEquals(PermissionSource.PROJECT_RULE, row.source)
        assertEquals(R.string.action_log_via_project_rule, permissionNoteRes(row.source))
        assertEquals(R.string.action_log_via_grant, permissionNoteRes(PermissionSource.CONVERSATION))
        assertNull(permissionNoteRes(null))
        assertEquals(R.string.action_log_via_schedule, permissionNoteRes(PermissionSource.SCHEDULE))
    }

    @Test
    fun terminalEventsNeverInferThatAnActionWithNoResultDidNotRun() {
        fun ended(vararg end: TaskEvent) = actions(listOf(requested("r1", "t", call("a"))) + end).single().status()

        assertEquals(ActionStatus.PENDING, ended())
        assertEquals(ActionStatus.INTERRUPTED, ended(TaskEvent.TaskFailed("e", "t", 2L, FailureReason.INTERRUPTED)))
        assertEquals(ActionStatus.NO_RESULT, ended(TaskEvent.TaskFailed("e", "t", 2L, FailureReason.NETWORK)))
        assertEquals(ActionStatus.CANCELLED, ended(TaskEvent.TaskCancelled("e", "t", 2L)))
        assertEquals(ActionStatus.NO_RESULT, ended(TaskEvent.TaskFinished("e", "t", 2L)))
        // A stored result still speaks after the task ended.
        assertEquals(
            ActionStatus.SUCCEEDED,
            actions(
                listOf(
                    requested("r1", "t", call("a")),
                    result("x", "t", "a", ToolOutcome("done", succeeded = true)),
                    TaskEvent.TaskCancelled("e", "t", 2L),
                ),
            ).single().status(),
        )
    }

    @Test
    fun anUnresolvedApprovalDoesNotStayPendingAfterTheTaskEnds() {
        val approval = ToolApproval("ap", call("a"), RiskAssessment.EGRESS, 10L)
        val rows = actions(
            listOf(
                requested("r1", "t", call("a")),
                TaskEvent.ApprovalRequested("ar", "t", 2L, approval),
                TaskEvent.TaskCancelled("e", "t", 3L),
            ),
        )
        assertEquals(ActionStatus.CANCELLED, rows.single().status())
    }

    @Test
    fun malformedRetriesAndUnknownEventsStayVisibleWithUniqueKeys() {
        val events = listOf(
            TaskEvent.ToolCallRejected("rej", "t", 1L, 2),
            TaskEvent.LlmRetry("retry", "t", 2L, 3),
            TaskEvent.Unknown(),
            TaskEvent.Unknown(),
            TaskEvent.TaskFinished("fin", "t", 3L),
        )
        val rows = actionLogRows(events)
        assertEquals(listOf("rej", "retry", "unknown-2", "unknown-3", "fin"), rows.map { it.key })
        assertEquals(events.size, rows.map { it.key }.toSet().size)
        val notices = rows.filterIsInstance<ActionLogRow.Notice>()
        assertEquals(2, notices.count { it.event is TaskEvent.ToolCallRejected || it.event is TaskEvent.LlmRetry })
    }

    @Test
    fun anApprovalWithoutItsRequestStillAppearsAtItsStoredPosition() {
        val approval = ToolApproval("ap", call("a"), RiskAssessment.DESTRUCTIVE, 10L)
        val rows = actions(
            listOf(
                TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hi"),
                TaskEvent.ApprovalRequested("ar", "t", 2L, approval),
                TaskEvent.ApprovalResolved("ok", "t", 3L, "ap", "a", ApprovalResolution.DENIED),
            ),
        )
        val row = rows.single()
        assertEquals("ar:a", row.key)
        assertEquals(ActionStatus.APPROVAL_DENIED, row.status())
    }

    @Test
    fun artifactIdentitiesComeFromTheStoredResultAndRelativePath() {
        val outcome = ToolOutcome(
            "formatted",
            artifacts = listOf(ToolArtifact("out/formatted.json", "application/json")),
            succeeded = true,
        )
        val row = actions(listOf(requested("r1", "t", call("a")), result("res-1", "t", "a", outcome))).single()
        assertEquals(
            listOf(ArtifactIdentity("conv-a", "res-1", "out/formatted.json", "application/json")),
            row.artifactIdentities("conv-a"),
        )
        assertTrue(actions(listOf(requested("r1", "t", call("a")))).single().artifactIdentities("conv-a").isEmpty())
    }

    @Test
    fun entryTargetFallsBackAcrossToolSubjects() {
        assertEquals("recorded.txt", actionTarget(call("a"), ToolOutcome("o", target = "recorded.txt")))
        assertEquals("src.json", actionTarget(call("a", args = mapOf("path" to "src.json")), null))
        // shell_run_script and shell_npm_install were removed in 9.11; their old rows still name a target.
        assertEquals("in.json", actionTarget(call("a", "shell_run_script", mapOf("input" to "in.json", "output" to "out.json")), null))
        assertEquals("out.json", actionTarget(call("a", "shell_run_script", mapOf("output" to "out.json")), null))
        assertEquals("left-pad", actionTarget(call("a", "shell_npm_install", mapOf("package" to "left-pad")), null))
        assertEquals("version", actionTarget(call("a", "runtime_probe", mapOf("operation" to "version")), null))
        assertEquals("24.1", actionTarget(call("a", "runtime_setup", mapOf("version" to "24.1")), null))
        assertNull(actionTarget(call("a"), null))
    }

    @Test
    fun everyStatusHasItsOwnLabel() {
        val labels = ActionStatus.entries.map { it.labelRes() }
        assertEquals(labels.size, labels.toSet().size)
        assertNotEquals(0, labels.first())
    }

    @Test
    fun chunksReproduceTheExactOutputIncludingTheFinalCharacter() {
        val output = buildString {
            repeat(45_000) { append("line ").append(it).append('\n') }
            append("final byte \uD83D\uDE00")
        }
        val chunks = outputChunks(output)

        assertTrue(chunks.size > 1)
        assertEquals(output, chunks.joinToString(""))
        assertEquals(output.last(), chunks.last().last())
        assertTrue(chunks.all { it.length <= OUTPUT_CHUNK_CHARS })
        assertTrue(chunks.all { it.isNotEmpty() })
        // No chunk may end mid surrogate pair.
        assertTrue(chunks.dropLast(1).none { it.last().isHighSurrogate() })
    }

    @Test
    fun chunksNeverSplitSurrogatePairsEvenOnOddBoundaries() {
        val emoji = "\uD83D\uDE00"
        val output = emoji.repeat(10)
        val chunks = outputChunks(output, maxChars = 3)

        assertEquals(output, chunks.joinToString(""))
        assertTrue(chunks.all { it.length <= 3 })
        assertTrue(chunks.none { it.last().isHighSurrogate() })
        assertTrue(chunks.none { it.first().isLowSurrogate() })
        assertEquals(emoji, chunks.last())
    }

    @Test
    fun chunkEdgeCases() {
        assertTrue(outputChunks("").isEmpty())
        assertEquals(listOf("abc"), outputChunks("abc", maxChars = 10))
        assertEquals(listOf("ab", "cd"), outputChunks("abcd", maxChars = 2))
        // A trailing lone high surrogate is preserved, not dropped.
        assertEquals(listOf("a\uD83D"), outputChunks("a\uD83D", maxChars = 2))
        var failed = false
        try {
            outputChunks("abc", maxChars = 1)
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun anOrphanResultKeepsItsEvidenceAsAnUnknownCall() {
        val outcome = ToolOutcome("stored output", target = "data.json", succeeded = true)
        val rows = actions(
            listOf(
                result("orphan", "t", "lost-call", outcome),
                TaskEvent.TaskFinished("fin", "t", 3L),
            ),
        )
        val row = rows.single()
        assertEquals("orphan:lost-call", row.key)
        assertEquals(outcome, row.outcome)
        assertEquals("orphan", row.resultEventId)
        assertEquals(ActionStatus.SUCCEEDED, row.status())
        assertEquals("data.json", actionTarget(row.call, row.outcome))
    }

    @Test
    fun chunksSupportRandomAccessWithoutLosingContent() {
        val output = buildString { repeat(20_000) { append(it).append(' ') } }
        val chunks = outputChunks(output, maxChars = 100)

        assertTrue(chunks.size > 1)
        assertEquals(output.substring(0, chunks[0].length), chunks[0])
        val middle = chunks.size / 2
        val middleStart = chunks.take(middle).sumOf { it.length }
        assertEquals(output.substring(middleStart, middleStart + chunks[middle].length), chunks[middle])
        val lastStart = chunks.dropLast(1).sumOf { it.length }
        assertEquals(output.substring(lastStart), chunks.last())
        assertEquals(output.length, chunks.sumOf { it.length })
    }

    private fun usage(id: String, call: Int, input: Int? = null, output: Int? = null, cached: Int? = null, task: String = "t") =
        TaskEvent.LlmUsage(id, task, 2L, call, "p", "m", input, output, cached, null)

    private fun usageRows(events: List<TaskEvent>) = actionLogRows(events).filterIsInstance<ActionLogRow.Usage>()

    @Test
    fun oneUsageRowPerTaskSitsRightBeforeItsEndNotice() {
        val events = listOf(
            TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hi"),
            usage("l1", 1, 20_000, 400, 19_000),
            usage("l2", 2, 21_200, 750, 19_900),
            TaskEvent.TaskFinished("end", "t", 5L),
            TaskEvent.UserMessage("u2", "t2", 6L, Origin.User, "again"),
            usage("l3", 1, 100, 10, task = "t2"),
            TaskEvent.TaskFailed("end2", "t2", 7L, FailureReason.NETWORK),
        )

        val rows = actionLogRows(events)

        assertEquals(listOf("usage-t", "end", "usage-t2", "end2"), rows.map { it.key })
        assertEquals(
            listOf(ActionLogRow.Usage("usage-t", 2, 41_200L, 38_900L, 1_150L), ActionLogRow.Usage("usage-t2", 1, 100L, null, 10L)),
            rows.filterIsInstance<ActionLogRow.Usage>(),
        )
    }

    @Test
    fun aCancelledTaskGetsItsLineToo() {
        val rows = actionLogRows(listOf(usage("l1", 1, 5, 1), TaskEvent.TaskCancelled("end", "t", 3L)))
        assertEquals(listOf("usage-t", "end"), rows.map { it.key })
    }

    @Test
    fun aTaskWithoutRecordsOrStillRunningHasNoLine() {
        assertEquals(emptyList<ActionLogRow.Usage>(), usageRows(listOf(TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hi"), TaskEvent.TaskFinished("end", "t", 2L))))
        assertEquals(emptyList<ActionLogRow.Usage>(), usageRows(listOf(usage("l1", 1, 5, 1))))
    }

    @Test
    fun partsNobodyReportedAreLeftOutAndPartialReportsAddUpOnlyWhatWasReported() {
        // Rule: every record counts as a call; each part is the sum of the records that reported it, and a part no record
        // reported is null (left out), never shown as zero.
        val rows = usageRows(
            listOf(
                usage("l1", 1),
                usage("l2", 2, input = 300, cached = 100),
                usage("l3", 3, output = 20),
                TaskEvent.TaskFinished("end", "t", 5L),
            ),
        )
        assertEquals(ActionLogRow.Usage("usage-t", 3, 300L, 100L, 20L), rows.single())

        val none = usageRows(listOf(usage("l1", 1), usage("l2", 2), TaskEvent.TaskFinished("end", "t", 5L))).single()
        assertEquals(ActionLogRow.Usage("usage-t", 2, null, null, null), none)
    }

    @Test
    fun theChatShowsTheSameLineAfterTheAnswerOrTheErrorOnlyWhenTokensWereReported() {
        val answered = listOf(
            TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hi"), usage("l1", 1, 20_000, 400, 19_000), usage("l2", 2, 100, 10),
            TaskEvent.AssistantMessage("a", "t", 3L, "answer"), TaskEvent.TaskFinished("end", "t", 5L),
        )
        assertEquals(listOf("u", "a", "usage-t"), chatRows(answered).map { it.key })
        assertEquals(usageRows(answered).single(), chatRows(answered).filterIsInstance<ChatRow.Usage>().single().usage)

        val failed = listOf(usage("l1", 1, 5), TaskEvent.TaskFailed("end", "t", 3L, FailureReason.NETWORK))
        assertEquals(listOf("end", "usage-t"), chatRows(failed).map { it.key })

        val unreported = listOf(usage("l1", 1), TaskEvent.AssistantMessage("a", "t", 3L, "answer"), TaskEvent.TaskFinished("end", "t", 5L))
        assertEquals(listOf("a"), chatRows(unreported).map { it.key })
        // The text shows a cache count only beside the input count, so alone it would be a line without tokens.
        val cachedOnly = listOf(usage("l1", 1, cached = 50), TaskEvent.TaskFailed("end", "t", 3L, FailureReason.NETWORK))
        assertEquals(listOf("end"), chatRows(cachedOnly).map { it.key })
        val outputOnly = listOf(usage("l1", 1, output = 5), TaskEvent.TaskFailed("end", "t", 3L, FailureReason.NETWORK))
        assertEquals(listOf("end", "usage-t"), chatRows(outputOnly).map { it.key })
        // A task that is still running has no line yet.
        assertEquals(listOf("a"), chatRows(listOf(usage("l1", 1, 5, 1), TaskEvent.AssistantMessage("a", "t", 3L, "part"))).map { it.key })
    }

    @Test
    fun onlyTheOpenedLargeResultReadsItsWholeOutputAndAMissingCopyLeavesTheExcerpt() = runBlocking {
        val output = "x".repeat(300_000)
        val stored = result("res", "t", "read", ToolOutcome(output, truncationHint = TruncationHint.TEXT))
        val excerpt = stored.withExcerpt()
        val row = actions(listOf(requested("r1", "t", call("read")), excerpt)).single()
        assertEquals(300_000, row.outcome?.outputLength)
        assertEquals(DetailOutput.Loading, row.outcome.detailOutput())

        val asked = mutableListOf<String>()
        assertEquals(DetailOutput.Loaded(output), row.loadDetailOutput { asked += it; stored })
        assertEquals(listOf("res"), asked)
        for (gone in listOf(null, excerpt, TaskEvent.Unknown("res", "t", 2L))) {
            assertEquals(DetailOutput.Loaded(excerpt.outcome.output, missing = true), row.loadDetailOutput { gone })
        }

        val small = actions(listOf(requested("r1", "t", call("read")), result("res", "t", "read", ToolOutcome("small")))).single()
        assertEquals(DetailOutput.Loaded("small"), small.outcome.detailOutput())
        assertEquals(DetailOutput.Loaded("small"), small.loadDetailOutput { error("a small result is in its row") })
    }

    @Test
    fun tokenCountsUseTheGroupingOfTheLocale() {
        assertEquals("41,200", Formatters.formatCount(41_200L, java.util.Locale.US))
        assertEquals("41.200", Formatters.formatCount(41_200L, java.util.Locale.GERMANY))
        assertEquals("1,150", Formatters.formatCount(1_150L, java.util.Locale.US))
        assertEquals("0", Formatters.formatCount(0L, java.util.Locale.US))
    }
}
