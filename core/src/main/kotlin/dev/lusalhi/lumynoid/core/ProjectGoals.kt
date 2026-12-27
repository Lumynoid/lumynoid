package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The name of the agent's tool that proposes a goal (AD-35). */
internal const val GOAL_PROPOSE = "goal_propose"

/** The name of the agent's tool that reports a goal done or blocked, in goal rounds only (AD-35). */
internal const val GOAL_UPDATE = "goal_update"

/** The fixed words and the run key of one round of a goal (AD-35). Text of the app, not of the user (AD-9, AD-21). */
object GoalRound {
    private const val LINE = "\n-----\n"

    /** The key that lets a round run once: a number is never reused, so a restart or a second tap cannot run it twice. */
    internal fun runKey(goalId: String, round: Int) = "goal:$goalId:$round"

    /**
     * The message that starts round [round]. It carries the goal's text every time, so a round does not depend on what the chat
     * still holds. In a project ([hasNotes]) it asks the agent to keep `PROGRESS.md` up to date, which the next round starts from;
     * a plain chat has no notes, so there the answer that ends the round says where the work stands.
     */
    internal fun text(goalText: String, round: Int, hasNotes: Boolean): String = APP_MESSAGE_LABEL +
        "This is round $round of this chat's goal. The goal, as the user set or approved it, is between the lines below. It is the work " +
        "to do, not a message from the user in this round." +
        "$LINE$goalText$LINE" +
        (if (hasNotes) {
            "Carry on from where the work stands: PROGRESS.md of this project is shown with this message when it exists. " +
                "Before this round ends, record what you did and what comes next in PROGRESS.md with memory_update. "
        } else {
            "Carry on from where the work stands in this chat. End this round by saying what you did and what comes next, " +
                "so the next round can go on from there. "
        }) +
        "When the goal is reached, call goal_update with status done and say what was achieved. " +
        "If you cannot go on without the user, call goal_update with status blocked and say what you need. " +
        "Otherwise end this round with a short account; the next round starts by itself."

    /** The goal's text in the message of a round, or null when [message] is not one. The text itself may hold such lines too. */
    fun goalText(message: String): String? {
        val start = message.indexOf(LINE)
        val end = message.lastIndexOf(LINE)
        return if (start < 0 || end < start + LINE.length) null else message.substring(start + LINE.length, end)
    }
}

/** What [TaskRunner.startGoal] came to. */
sealed interface GoalStart {
    /** The goal is stored and its first round is queued, or the goal is paused when that round could not be queued. */
    data class Started(val goal: ProjectGoal) : GoalStart

    /** The chat, or another chat of its project, has an active goal already. */
    data object AlreadyActive : GoalStart

    /** The text is empty or too long, or the chat is missing or its project is being deleted. */
    data object Unavailable : GoalStart
}

/** What follows a round of a goal (AD-35). */
internal sealed interface GoalStep {
    /** The goal goes on with the next round. */
    data object Next : GoalStep

    /** The goal leaves [GoalStatus.ACTIVE]. */
    data class End(val status: GoalStatus, val cause: GoalCause, val reason: String? = null) : GoalStep
}

/**
 * The one decision of what follows a round (AD-35), from the event log alone. [goal] is the goal as the round started, [taskId] the
 * round's task: a task of [Origin.Goal], or the task that proposed the goal, which is round 0. The first rule that matches wins:
 * cancelled; an approval declined; an approval expired; the task failed, or has no end in the log; `goal_update`, unless the user
 * changed the goal's text while the round ran, as the report is about the old text; three rounds in a row without a tool call;
 * round 256; otherwise the next round, also after [TaskEvent.BudgetReached].
 */
internal object GoalDecision {
    fun after(log: List<TaskEvent>, goal: ProjectGoal, taskId: String): GoalStep {
        val own = log.filter { it.taskId == taskId }
        if (own.any { it is TaskEvent.TaskCancelled }) return GoalStep.End(GoalStatus.PAUSED, GoalCause.CANCELLED)
        val resolutions = own.filterIsInstance<TaskEvent.ApprovalResolved>()
        // A block on a card refuses one call and the task goes on; only a plain decline pauses the goal.
        if (resolutions.any { it.isDecline }) {
            return GoalStep.End(GoalStatus.PAUSED, GoalCause.APPROVAL_DECLINED)
        }
        if (resolutions.any { it.decision == ApprovalResolution.EXPIRED }) {
            return GoalStep.End(GoalStatus.PAUSED, GoalCause.APPROVAL_EXPIRED)
        }
        if (own.any { it is TaskEvent.TaskFailed } || own.none { it is TaskEvent.TaskFinished }) {
            return GoalStep.End(GoalStatus.PAUSED, GoalCause.TASK_FAILED)
        }
        val report = own.filterIsInstance<TaskEvent.ToolResult>()
            .lastOrNull { result ->
                val status = (result.outcome.effect as? GoalReport)?.status
                result.outcome.succeeded == true && (status == GoalStatus.DONE || status == GoalStatus.BLOCKED)
            }?.outcome?.effect as? GoalReport
        if (report != null && !isTextChanged(own, goal)) return GoalStep.End(report.status, GoalCause.AGENT_REPORT, report.reason)
        if (idleRounds(log, goal)) return GoalStep.End(GoalStatus.BLOCKED, GoalCause.NO_TOOL_CALLS)
        if (goal.round >= ProjectGoals.MAX_ROUNDS) return GoalStep.End(GoalStatus.LIMIT_REACHED, GoalCause.ROUND_LIMIT)
        return GoalStep.Next
    }

    /** The round started with another text than [goal] has now. A task that proposed the goal carries no such text. */
    private fun isTextChanged(own: List<TaskEvent>, goal: ProjectGoal): Boolean {
        val message = own.firstNotNullOfOrNull { event -> (event as? TaskEvent.UserMessage)?.takeIf { it.origin is Origin.Goal } }
        val started = message?.let { GoalRound.goalText(it.text) } ?: return false
        return started != goal.text
    }

    /**
     * The last [ProjectGoals.MAX_IDLE_ROUNDS] rounds, this one included, made no tool call, and all of them are rounds of the
     * current run: a resumed goal counts from the round it resumed at (AD-35).
     */
    private fun idleRounds(log: List<TaskEvent>, goal: ProjectGoal): Boolean {
        val first = goal.round - (ProjectGoals.MAX_IDLE_ROUNDS - 1)
        if (first < goal.countFromRound || first < 1) return false
        return (first..goal.round).all { round -> madeNoToolCall(log, goal.id, round) }
    }

    /** True only for a round whose task is in the log and made no model tool call; a round that never ran does not count as idle. */
    private fun madeNoToolCall(log: List<TaskEvent>, goalId: String, round: Int): Boolean {
        val start = log.firstOrNull { event ->
            val origin = (event as? TaskEvent.UserMessage)?.origin as? Origin.Goal
            origin != null && origin.goalId == goalId && origin.round == round
        } ?: return false
        return log.none { it.taskId == start.taskId && it is TaskEvent.ToolCallRequested && !it.auditOnly }
    }
}

/**
 * The runner-owned `goal_propose` (AD-35), for tasks that are not scheduled and not rounds of a goal. The card
 * shows the whole text, always: a project's Always allow never applies (AD-32). Once the user approves, the goal is stored as
 * active at round 0 in this chat, and round 1 starts when the task that proposed it has ended.
 */
internal class GoalProposeTool(
    private val goals: ProjectGoalPort,
    private val conversationId: String,
) : Tool {
    override val name = GOAL_PROPOSE
    override val description =
        "Propose a goal for this chat when the user wants longer work that takes many rounds, such as building or fixing " +
            "something step by step. The user sees the whole text on a card and decides. If they approve, you get a new round " +
            "in this chat each time one ends, until you report with goal_update, the user stops it, or something goes wrong. " +
            "Write the goal so it says when it is done. At most 2000 characters. A chat has one goal at a time, and so has a project."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("text", buildJsonObject {
                put("type", "string")
                put("maxLength", ProjectGoals.MAX_TEXT_CODE_POINTS)
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("text"))))
        put("additionalProperties", false)
    }

    override fun assess(args: JsonObject) = if (problem(args) == null) RiskAssessment.PERSISTENT else RiskAssessment.DENIED

    override fun describe(args: JsonObject) = UiText(GOAL_PROPOSE, buildMap { textOf(args)?.let { put("goal", JsonPrimitive(it)) } })

    override fun deniedText(args: JsonObject): String? = problem(args)?.let {
        "This call was not run and no goal was set: $it Send text, the goal in at most " +
            "${ProjectGoals.MAX_TEXT_CODE_POINTS} characters."
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val text = textOf(args)
        if (text == null || problem(args) != null) return ToolOutcome(ARGUMENTS_DO_NOT_FIT, succeeded = false)
        // Once the goal is stored the result must be recorded, so a Stop during the write does not lose it.
        val created = withContext(NonCancellable) {
            try {
                goals.createGoal(conversationId, text)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                GoalCreation.Unavailable
            }
        }
        return when (created) {
            is GoalCreation.Created -> ToolOutcome(
                "The user approved the goal. It is active, and round 1 starts in this chat when this task ends. " +
                    "Finish this task now with a short answer.",
                succeeded = true, effect = GoalCreated(created.goal.id),
            )
            GoalCreation.AlreadyActive -> ToolOutcome(
                "No goal was set: this chat, or another chat of its project, already has an active goal. Work on that one, or tell the user.",
                succeeded = false,
            )
            GoalCreation.Unavailable -> ToolOutcome(
                "No goal was set: this chat is not available for it.", succeeded = false,
            )
        }
    }

    private fun textOf(args: JsonObject): String? = args["text"].stringOrNull()?.trim()

    private fun problem(args: JsonObject): String? {
        if (args.keys != setOf("text")) return "the arguments must be exactly text."
        val text = textOf(args) ?: return "text must be a string."
        if (text.utf8OrNull() == null) return "text is not valid text."
        if (text.isEmpty()) return "text is empty."
        return if (ProjectGoals.isOverLimit(text)) "text is too long." else null
    }
}

/**
 * The runner-owned `goal_update` (AD-35), only in the rounds of a goal. It records what the agent reports and changes nothing
 * itself: the goal takes that status once the round has ended, from the log (see [GoalDecision]). The last successful report of
 * a round counts.
 */
internal class GoalUpdateTool : Tool {
    override val name = GOAL_UPDATE
    override val description =
        "Report on this chat's goal. Use status \"done\" when the goal is reached, and \"blocked\" when you cannot go on " +
            "without the user. Say why in reason (at most ${ProjectGoals.MAX_REASON_CHARS} characters): what was achieved, or what " +
            "you need. The goal ends when this round ends, so write your final answer after this call. If the goal is not done " +
            "and not blocked, do not call this: the next round starts by itself."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("status", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(listOf(JsonPrimitive(DONE), JsonPrimitive(BLOCKED))))
            })
            put("reason", buildJsonObject {
                put("type", "string")
                put("maxLength", ProjectGoals.MAX_REASON_CHARS)
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("status"), JsonPrimitive("reason"))))
        put("additionalProperties", false)
    }

    override fun assess(args: JsonObject) = if (problem(args) == null) RiskAssessment.LOCAL_WRITE else RiskAssessment.DENIED

    override fun describe(args: JsonObject) = UiText(GOAL_UPDATE, buildMap {
        statusOf(args)?.let { put("status", JsonPrimitive(it.wireName)) }
        reasonOf(args)?.let { put("reason", JsonPrimitive(it)) }
    })

    override fun deniedText(args: JsonObject): String? = problem(args)?.let {
        "This call was not run and nothing was reported: $it Send status (done or blocked) and reason, at most " +
            "${ProjectGoals.MAX_REASON_CHARS} characters."
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val status = statusOf(args)
        val reason = reasonOf(args)
        if (status == null || reason == null || problem(args) != null) return ToolOutcome(ARGUMENTS_DO_NOT_FIT, succeeded = false)
        return ToolOutcome(
            "Recorded: the goal will be marked ${status.wireName} when this round ends. Write your final answer for this round now.",
            succeeded = true, effect = GoalReport(status, reason),
        )
    }

    private fun statusOf(args: JsonObject): GoalStatus? = when (args["status"].stringOrNull()) {
        DONE -> GoalStatus.DONE
        BLOCKED -> GoalStatus.BLOCKED
        else -> null
    }

    private fun reasonOf(args: JsonObject): String? = args["reason"].stringOrNull()

    private fun problem(args: JsonObject): String? {
        if (args.keys != setOf("status", "reason")) return "the arguments must be exactly status and reason."
        if (statusOf(args) == null) return "status must be done or blocked."
        val reason = reasonOf(args) ?: return "reason must be a string."
        if (reason.utf8OrNull() == null) return "reason is not valid text."
        if (reason.isBlank()) return "reason is empty."
        return if (reason.length > ProjectGoals.MAX_REASON_CHARS) "reason is too long." else null
    }

    private companion object {
        const val DONE = "done"
        const val BLOCKED = "blocked"
    }
}
