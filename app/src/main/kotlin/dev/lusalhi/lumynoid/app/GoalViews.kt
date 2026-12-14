package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.core.GoalCause
import dev.lusalhi.lumynoid.core.GoalStart
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectGoals

/** The card keys of the two goal tools (AD-35); they are the tool names. */
internal const val GOAL_PROPOSE_CARD = "goal_propose"
internal const val GOAL_UPDATE_CARD = "goal_update"

/**
 * Whether the composer's button is Stop. While a task of the chat runs it is, except in the chat of an active goal, where rounds
 * follow each other and a task is nearly always running: there Send shows as soon as a message can be sent (AD-35). A message sent
 * then runs between rounds; the chat's Stop is back when the composer is empty.
 */
internal fun composerShowsStop(taskRunning: Boolean, goalActive: Boolean, canSend: Boolean): Boolean =
    taskRunning && !(goalActive && canSend)

/** What the page and the chat strip offer for a goal; every button follows from the stored status alone. */
internal data class GoalActions(val canResume: Boolean, val canStop: Boolean, val canStartNew: Boolean)

internal fun goalActions(goal: ProjectGoal?): GoalActions = GoalActions(
    canResume = goal?.status?.isResumable == true,
    // A paused or blocked goal can be ended too, so the page never holds a goal the user cannot get rid of.
    canStop = goal?.status == GoalStatus.ACTIVE || goal?.status?.isResumable == true,
    canStartNew = goal == null || goal.status != GoalStatus.ACTIVE,
)

@StringRes
internal fun goalStatusRes(status: GoalStatus): Int = when (status) {
    GoalStatus.ACTIVE -> R.string.project_goal_status_active
    GoalStatus.PAUSED -> R.string.project_goal_status_paused
    GoalStatus.DONE -> R.string.project_goal_status_done
    GoalStatus.BLOCKED -> R.string.project_goal_status_blocked
    GoalStatus.STOPPED -> R.string.project_goal_status_stopped
    GoalStatus.LIMIT_REACHED -> R.string.project_goal_status_limit
}

/** What the app knows about why a goal is not working; null when the agent's own words ([ProjectGoal.reason]) say it. */
@StringRes
internal fun goalCauseRes(cause: GoalCause?): Int? = when (cause) {
    null, GoalCause.AGENT_REPORT -> null
    GoalCause.CANCELLED -> R.string.project_goal_cause_cancelled
    GoalCause.APPROVAL_DECLINED -> R.string.project_goal_cause_declined
    GoalCause.APPROVAL_EXPIRED -> R.string.project_goal_cause_expired
    GoalCause.TASK_FAILED -> R.string.project_goal_cause_failed
    GoalCause.NOT_STARTED -> R.string.project_goal_cause_not_started
    GoalCause.APP_RESTARTED -> R.string.project_goal_cause_restarted
    GoalCause.NO_TOOL_CALLS -> R.string.project_goal_cause_idle
    GoalCause.ROUND_LIMIT -> R.string.project_goal_cause_limit
    GoalCause.USER_STOPPED -> R.string.project_goal_cause_stopped
}

/** The one line of the card under the round: the agent's reason when it gave one, else what the app knows. */
@Composable
private fun goalDetailText(goal: ProjectGoal): String? {
    goal.reason?.takeIf { it.isNotBlank() }?.let { return it }
    val res = goalCauseRes(goal.cause) ?: return null
    return if (goal.cause == GoalCause.ROUND_LIMIT) stringResource(res, ProjectGoals.MAX_ROUNDS) else stringResource(res)
}

/** The project page's goal card: what the goal is, where it stands, and what the user can do with it. */
@Composable
internal fun GoalCard(
    goal: ProjectGoal?,
    canStart: Boolean,
    onSet: () -> Unit,
    onResume: (String) -> Unit,
    onStop: (String) -> Unit,
    onOpenChat: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LumynoidTheme.colors
    val actions = goalActions(goal)
    Column(
        modifier.fillMaxWidth()
            .background(colors.bg, LumynoidShapes.card)
            .border(1.dp, colors.border, LumynoidShapes.card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LucideIcon(R.drawable.ic_lucide_rotate_cw, contentDescription = null, size = 18.dp, tint = colors.text)
            Text(
                stringResource(R.string.project_goal_title),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.text,
            )
            if (goal != null) {
                Text(
                    stringResource(goalStatusRes(goal.status)),
                    style = MaterialTheme.typography.labelMedium,
                    color = when (goal.status) {
                        GoalStatus.ACTIVE, GoalStatus.DONE -> colors.signalText
                        GoalStatus.BLOCKED, GoalStatus.PAUSED -> colors.error
                        else -> colors.text3
                    },
                )
            }
        }
        if (goal == null) {
            Text(
                stringResource(R.string.project_goal_empty),
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                color = colors.text3,
            )
        } else {
            // A tap opens and closes the whole text: a goal can be 2,000 characters and is read nowhere else on the page.
            var expanded by remember(goal.id) { mutableStateOf(false) }
            val expandLabel = stringResource(if (expanded) R.string.project_goal_collapse else R.string.project_goal_expand)
            Text(
                goal.text,
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = expandLabel, role = Role.Button) { expanded = !expanded },
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                color = colors.text2,
                maxLines = if (expanded) Int.MAX_VALUE else 5,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.project_goal_round, goal.round, ProjectGoals.MAX_ROUNDS),
                style = LumynoidTheme.mono.copy(fontSize = 12.sp),
                color = colors.text3,
            )
            goalDetailText(goal)?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.text2, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
        }
        if (actions.canResume && goal != null) {
            PrimaryButton(stringResource(R.string.project_goal_resume), onClick = { onResume(goal.id) }, Modifier.fillMaxWidth())
        } else if (actions.canStartNew) {
            PrimaryButton(
                stringResource(if (goal == null) R.string.project_goal_set else R.string.project_goal_new),
                onClick = onSet, modifier = Modifier.fillMaxWidth(), enabled = canStart,
            )
            if (!canStart) {
                Text(stringResource(R.string.project_goal_need_provider), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
        if (goal != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (actions.canStop) SmallPill(stringResource(R.string.project_goal_stop), onClick = { onStop(goal.id) })
                if (actions.canResume && actions.canStartNew) {
                    SmallPill(stringResource(R.string.project_goal_new), onClick = onSet, enabled = canStart)
                }
                SmallPill(stringResource(R.string.project_goal_open_chat), onClick = { onOpenChat(goal.conversationId) })
            }
        }
    }
}

/** What Start came to, as the editor words it; null for a start that threw. */
@StringRes
internal fun goalStartFailureRes(result: GoalStart?): Int? = when (result) {
    is GoalStart.Started -> null
    GoalStart.AlreadyActive -> R.string.project_goal_already_active
    GoalStart.Unavailable -> R.string.project_goal_unavailable
    null -> R.string.project_goal_start_failed
}

/** True when [draft] may be started: some text and at most the limit, counted in code points. */
internal fun goalDraftValid(draft: String): Boolean {
    val clean = draft.trim()
    return clean.isNotEmpty() && clean.codePointCount(0, clean.length) <= ProjectGoals.MAX_TEXT_CODE_POINTS
}

/** The full-screen goal editor. Start stays disabled over the limit; the editor stays open with the reason when the goal cannot start. */
@Composable
internal fun GoalEditor(
    onStart: (String, (GoalStart?) -> Unit) -> Unit,
    onStarted: (GoalStart.Started) -> Unit,
    onClose: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var draft by remember { mutableStateOf("") }
    var starting by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Int?>(null) }
    val count = draft.trim().let { it.codePointCount(0, it.length) }
    val overLimit = count > ProjectGoals.MAX_TEXT_CODE_POINTS
    BackHandler(enabled = !starting, onBack = onClose)

    Column(
        Modifier.fillMaxSize().background(colors.bg).statusBarsPadding().navigationBarsPadding().imePadding().padding(horizontal = 20.dp),
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            LumynoidIconButton(
                R.drawable.ic_lucide_x, stringResource(R.string.conversation_cancel), onClose,
                modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp, enabled = !starting,
            )
            Spacer(Modifier.weight(1f))
            PrimaryButton(
                stringResource(R.string.project_goal_start),
                onClick = {
                    if (starting || !goalDraftValid(draft)) return@PrimaryButton
                    starting = true
                    failure = null
                    onStart(draft) { result ->
                        starting = false
                        if (result is GoalStart.Started) onStarted(result) else failure = goalStartFailureRes(result)
                    }
                },
                enabled = !starting && goalDraftValid(draft),
            )
        }
        Text(
            stringResource(R.string.project_goal_title),
            Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.headlineMedium,
            color = colors.text,
        )
        Text(
            stringResource(R.string.project_goal_editor_help),
            Modifier.padding(top = 8.dp, bottom = 16.dp),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            color = colors.text2,
        )
        OnboardingField(
            label = stringResource(R.string.project_goal_editor_label),
            value = draft,
            onValueChange = { draft = it; failure = null },
            errorText = when {
                overLimit -> stringResource(R.string.project_goal_editor_over_limit, ProjectGoals.MAX_TEXT_CODE_POINTS)
                failure != null -> stringResource(checkNotNull(failure))
                else -> null
            },
            enabled = !starting,
            minLines = 3,
            fill = true,
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(R.string.project_goal_editor_count, count, ProjectGoals.MAX_TEXT_CODE_POINTS),
            Modifier.padding(top = 8.dp),
            style = LumynoidTheme.mono.copy(fontSize = 12.sp),
            color = if (overLimit) colors.error else colors.text3,
        )
        Spacer(Modifier.height(16.dp))
    }
}

/** The one-line strip of the goal's own chat: where the goal stands, and Stop goal or Resume. */
@Composable
internal fun GoalStrip(
    goal: ProjectGoal,
    onStop: () -> Unit,
    onResume: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LumynoidTheme.colors
    val actions = goalActions(goal)
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_rotate_cw, contentDescription = null, size = 16.dp, tint = colors.text2)
        Text(
            when (goal.status) {
                GoalStatus.ACTIVE -> stringResource(R.string.goal_strip_working, goal.round.coerceAtLeast(1), ProjectGoals.MAX_ROUNDS)
                GoalStatus.PAUSED -> stringResource(R.string.goal_strip_paused)
                GoalStatus.BLOCKED -> stringResource(R.string.goal_strip_blocked)
                else -> stringResource(goalStatusRes(goal.status))
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (actions.canResume) SmallPill(stringResource(R.string.project_goal_resume), onClick = onResume)
        if (actions.canStop) SmallPill(stringResource(R.string.project_goal_stop), onClick = onStop)
    }
}
