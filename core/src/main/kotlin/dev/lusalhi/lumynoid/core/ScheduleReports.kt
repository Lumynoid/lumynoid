package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.charset.CharacterCodingException

/** The name of the agent's tool that says what a scheduled run found, in scheduled runs only (AD-34). */
internal const val SCHEDULE_REPORT = "schedule_report"

/** What the agent says a scheduled run found (AD-34). It comes from the model, so it can be wrong. */
@Serializable
enum class ScheduleOutcome(val wireName: String) {
    @SerialName("changed") CHANGED("changed"),
    @SerialName("unchanged") UNCHANGED("unchanged"),
    @SerialName("action_needed") ACTION_NEEDED("action_needed"),
}

/** An ended run of a schedule, read from the log of its conversation. */
data class ScheduleRun(
    val endedAt: Long,
    /** The run as its completion was announced; [CompletedTask.silent] says whether it posted no result notification. */
    val completed: CompletedTask,
    /** The last report of the run, or null when the agent made none. */
    val report: TaskEvent.ScheduleReported?,
    /** How many shell commands ran without a card because the schedule may run them (AD-34). */
    val commandsWithoutCard: Int,
)

/** What the event log says about the runs of a schedule (AD-34). Pure: the notification and the Schedules screen both ask here. */
object ScheduleRuns {
    /**
     * The one decision whether the run [taskId] posts no result notification. Only when it finished, its last report says
     * [ScheduleOutcome.UNCHANGED], it did not reach its call limit, no card of it was refused, and an earlier run of the same
     * schedule finished with the same task text. Anything else, also a run the log does not show whole, notifies.
     */
    fun isSilent(log: List<TaskEvent>, taskId: String): Boolean {
        val own = log.filter { it.taskId == taskId }
        if (own.none { it is TaskEvent.TaskFinished } || own.any { it is TaskEvent.BudgetReached }) return false
        if (own.any { it is TaskEvent.ApprovalResolved && it.decision != ApprovalResolution.APPROVED }) return false
        val report = own.filterIsInstance<TaskEvent.ScheduleReported>().lastOrNull()
        if (report?.outcome != ScheduleOutcome.UNCHANGED) return false
        val message = own.firstNotNullOfOrNull { it as? TaskEvent.UserMessage } ?: return false
        return finishedBefore(log, taskId, message)
    }

    /** The last run of [scheduleId] that has ended, or null when none has. A run that is working or waiting does not count. */
    fun lastEnded(log: List<TaskEvent>, conversationId: String, scheduleId: String): ScheduleRun? {
        val origins = log.filterIsInstance<TaskEvent.UserMessage>()
            .filter { it.scheduleId == scheduleId }.associate { it.taskId to it.origin }
        val end = log.lastOrNull { it.taskId in origins && it.isEnd } ?: return null
        val own = log.filter { it.taskId == end.taskId }
        return ScheduleRun(
            endedAt = end.at,
            completed = CompletedTask(
                taskId = end.taskId,
                conversationId = conversationId,
                origin = origins.getValue(end.taskId),
                answerText = own.filterIsInstance<TaskEvent.AssistantMessage>().lastOrNull()?.text,
                failureReason = (end as? TaskEvent.TaskFailed)?.reason,
                cancelled = end is TaskEvent.TaskCancelled,
                // As the runner counts it: a Block on a card refuses one call and is not a decline.
                approvalDeclined = own.any {
                    it is TaskEvent.ApprovalResolved && it.decision == ApprovalResolution.DENIED && !it.isBlock
                },
                silent = isSilent(log, end.taskId),
            ),
            report = own.filterIsInstance<TaskEvent.ScheduleReported>().lastOrNull(),
            commandsWithoutCard = own.count { it is TaskEvent.ToolResult && it.source == PermissionSource.SCHEDULE },
        )
    }

    /** Runs compare by schedule ID and their own text: the origin also holds the shell permission, which may have changed since. */
    private fun finishedBefore(log: List<TaskEvent>, taskId: String, message: TaskEvent.UserMessage): Boolean {
        val scheduleId = message.scheduleId ?: return false
        val sameTask = log.filterIsInstance<TaskEvent.UserMessage>()
            .filter { it.taskId != taskId && it.scheduleId == scheduleId && it.text == message.text }
            .mapTo(HashSet()) { it.taskId }
        val before = log.take(log.indexOfLast { it.taskId == taskId && it is TaskEvent.TaskFinished })
        return before.any { it is TaskEvent.TaskFinished && it.taskId in sameTask }
    }

    private val TaskEvent.UserMessage.scheduleId: String? get() = (origin as? Origin.Scheduled)?.scheduleId

    private val TaskEvent.isEnd: Boolean
        get() = this is TaskEvent.TaskFinished || this is TaskEvent.TaskFailed || this is TaskEvent.TaskCancelled
}

/**
 * The runner-owned `schedule_report` (AD-34), only in scheduled runs. It changes nothing itself: the runner stores the report as
 * [TaskEvent.ScheduleReported], and the last one of a run counts (see [ScheduleRuns]).
 */
internal class ScheduleReportTool : Tool {
    override val name = SCHEDULE_REPORT
    override val description =
        "Report what this scheduled run found, once, just before your final answer. Use outcome \"unchanged\" only when there is " +
            "nothing new for the user since the last result of this task in this chat: the user then gets no notification. Use " +
            "\"changed\" when something is new or you are not sure, and \"action_needed\" when the user has to do or decide " +
            "something. Say the result in one or two sentences in summary (at most $MAX_SUMMARY_CHARS characters)."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("outcome", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(ScheduleOutcome.entries.map { JsonPrimitive(it.wireName) }))
            })
            put("summary", buildJsonObject {
                put("type", "string")
                put("maxLength", MAX_SUMMARY_CHARS)
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("outcome"), JsonPrimitive("summary"))))
        put("additionalProperties", false)
    }

    override fun assess(args: JsonObject) = if (problem(args) == null) RiskAssessment.READ_ONLY else RiskAssessment.DENIED

    override fun describe(args: JsonObject) = UiText(SCHEDULE_REPORT, buildMap {
        outcomeOf(args)?.let { put("outcome", JsonPrimitive(it.wireName)) }
        summaryOf(args)?.let { put("summary", JsonPrimitive(it)) }
    })

    override fun deniedText(args: JsonObject): String? = problem(args)?.let {
        "This call was not run and nothing was reported: $it Send outcome (changed, unchanged or action_needed) and summary, at most " +
            "$MAX_SUMMARY_CHARS characters."
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val outcome = outcomeOf(args)
        val summary = summaryOf(args)
        if (outcome == null || summary == null || problem(args) != null) {
            return ToolOutcome("This call was not run: its arguments do not fit this tool.", succeeded = false)
        }
        return ToolOutcome(
            "Recorded: ${outcome.wireName}. Write your final answer now.", succeeded = true, effect = ScheduleReport(outcome, summary),
        )
    }

    private fun outcomeOf(args: JsonObject): ScheduleOutcome? {
        val name = (args["outcome"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return ScheduleOutcome.entries.firstOrNull { it.wireName == name }
    }

    private fun summaryOf(args: JsonObject): String? = (args["summary"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    private fun problem(args: JsonObject): String? {
        if (args.keys != setOf("outcome", "summary")) return "the arguments must be exactly outcome and summary."
        if (outcomeOf(args) == null) return "outcome must be changed, unchanged or action_needed."
        val summary = summaryOf(args) ?: return "summary must be a string."
        try {
            summary.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return "summary is not valid text."
        }
        if (summary.isEmpty()) return "summary is empty."
        return if (summary.length > MAX_SUMMARY_CHARS) "summary is too long." else null
    }

    private companion object {
        const val MAX_SUMMARY_CHARS = 500
    }
}
