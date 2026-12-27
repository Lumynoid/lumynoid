package dev.lusalhi.lumynoid.app

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.GoalCause
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectGoals
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.delay
import java.util.Locale

/** The card keys of the two goal tools (AD-35); they are the tool names. */
internal const val GOAL_PROPOSE_CARD = "goal_propose"
internal const val GOAL_UPDATE_CARD = "goal_update"

/** What the user can do with the goal of the open chat (AD-35). */
internal class GoalControls(
    /** Sends the composer's text as a goal, as a message is sent. */
    val onStart: (String, (Boolean) -> Unit) -> Unit = { _, _ -> },
    val onPause: (String) -> Unit = {},
    val onResume: (String) -> Unit = {},
    val onEdit: (String, String, (Boolean) -> Unit) -> Unit = { _, _, _ -> },
    val onEnd: (String) -> Unit = {},
)

/** The goal can still go on, so the chat shows its bar. */
internal val ProjectGoal.isOpen: Boolean get() = status == GoalStatus.ACTIVE || status.isResumable

@StringRes
internal fun goalStatusRes(status: GoalStatus): Int = when (status) {
    GoalStatus.ACTIVE -> R.string.goal_status_active
    GoalStatus.PAUSED -> R.string.goal_status_paused
    GoalStatus.DONE -> R.string.goal_status_done
    GoalStatus.BLOCKED -> R.string.goal_status_blocked
    GoalStatus.STOPPED -> R.string.goal_status_stopped
    GoalStatus.LIMIT_REACHED -> R.string.goal_status_limit
}

/** What the goal is doing, as a title. */
@Composable
internal fun goalStatusTitle(status: GoalStatus): String = when (status) {
    GoalStatus.ACTIVE -> stringResource(R.string.goal_bar_working)
    else -> stringResource(R.string.goal_bar_status, stringResource(goalStatusRes(status)))
}

/** What the app knows about why a goal is not working; null when the agent's own words ([ProjectGoal.reason]) say it. */
@StringRes
internal fun goalCauseRes(cause: GoalCause?): Int? = when (cause) {
    null, GoalCause.AGENT_REPORT -> null
    GoalCause.CANCELLED -> R.string.goal_cause_cancelled
    GoalCause.APPROVAL_DECLINED -> R.string.goal_cause_declined
    GoalCause.APPROVAL_EXPIRED -> R.string.goal_cause_expired
    GoalCause.TASK_FAILED -> R.string.goal_cause_failed
    GoalCause.NOT_STARTED -> R.string.goal_cause_not_started
    GoalCause.APP_RESTARTED -> R.string.goal_cause_restarted
    GoalCause.NO_TOOL_CALLS -> R.string.goal_cause_idle
    GoalCause.ROUND_LIMIT -> R.string.goal_cause_limit
    GoalCause.USER_STOPPED -> R.string.goal_cause_stopped
}

/** Why the goal is not working: the agent's reason when it gave one, else what the app knows. */
@Composable
private fun goalDetailText(goal: ProjectGoal): String? =
    goal.reason?.takeIf { it.isNotBlank() } ?: goalCauseRes(goal.cause)?.let { stringResource(it) }

/** True when [draft] may be a goal: some text and at most the limit, counted in code points. */
internal fun goalDraftValid(draft: String): Boolean {
    val clean = draft.trim()
    return clean.isNotEmpty() && !ProjectGoals.isOverLimit(clean)
}

/** Whole hours and minutes of a time, or null for less than a minute. */
internal fun hoursAndMinutes(millis: Long): Pair<Long, Long>? {
    val minutes = millis / MINUTE_MILLIS
    return if (minutes < 1) null else minutes / 60 to minutes % 60
}

@Composable
private fun workedText(millis: Long): String? {
    val (hours, minutes) = hoursAndMinutes(millis) ?: return null
    return if (hours == 0L) stringResource(R.string.goal_time_minutes, minutes) else stringResource(R.string.goal_time_hours, hours, minutes)
}

/** How long the goal has worked, moving on while it does. */
@Composable
private fun goalWorkedText(goal: ProjectGoal, events: List<TaskEvent>): String? {
    val clock = remember(goal.id, events) { GoalClock.of(goal.id, events) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(goal.status) {
        while (goal.status == GoalStatus.ACTIVE) {
            now = System.currentTimeMillis()
            delay(CLOCK_REFRESH_MILLIS)
        }
    }
    return workedText(clock.workedMillis(now))
}

/** The bar above the composer while the chat has a goal that can go on: where it stands, and Pause or Resume. A tap opens the goal. */
@Composable
internal fun GoalBar(
    goal: ProjectGoal,
    events: List<TaskEvent>,
    /** A card of the goal waits for the user's answer. */
    waiting: Boolean,
    onOpen: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LumynoidTheme.colors
    val active = goal.status == GoalStatus.ACTIVE
    val worked = if (active && !waiting) goalWorkedText(goal, events) else null
    // Paused by hand needs no reason, and the agent's own is on the card in the chat: the line keeps showing what the goal is.
    val detail = if (active || goal.cause == GoalCause.CANCELLED || goal.cause == GoalCause.AGENT_REPORT) null else goalDetailText(goal)
    Row(
        modifier
            .fillMaxWidth()
            .clip(LumynoidShapes.card)
            .border(1.dp, colors.borderStrong, LumynoidShapes.card)
            .clickable(onClickLabel = stringResource(R.string.goal_open), role = Role.Button, onClick = onOpen)
            .heightIn(min = 56.dp)
            .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_target, contentDescription = null, size = 18.dp, tint = if (active) colors.signal else colors.text2)
        Column(Modifier.weight(1f)) {
            Text(
                when {
                    waiting -> stringResource(R.string.chat_status_waiting)
                    worked != null -> stringResource(R.string.goal_bar_working_time, worked)
                    else -> goalStatusTitle(goal.status)
                },
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (waiting) colors.signalText else colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail ?: resultPreview(goal.text),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text2,
                maxLines = if (detail == null) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (active) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(1.dp, colors.borderStrong, CircleShape)
                    .clickable(role = Role.Button, onClick = onPause),
                contentAlignment = Alignment.Center,
            ) { LucideIcon(R.drawable.ic_lucide_pause, stringResource(R.string.goal_pause), size = 16.dp, tint = colors.text) }
        } else {
            SmallPill(stringResource(R.string.goal_resume), onClick = onResume)
        }
    }
}

/** The goal in full, with Edit and End goal. A changed text is used from the next step on. */
@Composable
internal fun GoalSheet(goal: ProjectGoal, events: List<TaskEvent>, onEdit: (String, (Boolean) -> Unit) -> Unit, onEnd: () -> Unit, onDismiss: () -> Unit) {
    val colors = LumynoidTheme.colors
    var draft by rememberSaveable(goal.id) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val worked = goalWorkedText(goal, events)
    val status = stringResource(goalStatusRes(goal.status))
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.fillMaxWidth().padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LucideIcon(R.drawable.ic_lucide_target, contentDescription = null, size = 20.dp, tint = colors.signal)
                Text(stringResource(R.string.goal_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = colors.text)
                Text(
                    if (worked == null) status else stringResource(R.string.goal_joined, status, worked),
                    style = MaterialTheme.typography.bodySmall, color = colors.text2,
                )
            }
            if (goal.status != GoalStatus.ACTIVE) {
                goalDetailText(goal)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.text2) }
            }
            val edited = draft
            if (edited == null) {
                SelectionContainer { Text(goal.text, style = MaterialTheme.typography.bodyLarge, color = colors.text) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(stringResource(R.string.goal_edit), onClick = { draft = goal.text }, Modifier.weight(1f))
                    DangerButton(stringResource(R.string.goal_end), onClick = { close(onEnd) }, Modifier.weight(1f))
                }
            } else {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OnboardingField(
                    label = stringResource(R.string.goal_edit_label),
                    value = edited,
                    onValueChange = { draft = it },
                    errorText = if (ProjectGoals.isOverLimit(edited.trim())) stringResource(R.string.goal_too_long, ProjectGoals.MAX_TEXT_CODE_POINTS) else null,
                    enabled = !saving,
                    minLines = 3,
                    maxLines = 10,
                    modifier = Modifier.focusRequester(focus),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(stringResource(R.string.conversation_cancel), onClick = { draft = null }, Modifier.weight(1f), enabled = !saving)
                    PrimaryButton(
                        stringResource(R.string.conversation_save),
                        onClick = {
                            saving = true
                            onEdit(edited) { saved ->
                                saving = false
                                if (saved) draft = null
                            }
                        },
                        Modifier.weight(1f), enabled = !saving && goalDraftValid(edited) && edited.trim() != goal.text,
                    )
                }
            }
        }
    }
}

/** The goal in the chat: the user's own bubble with a small label, and the files that came with it. */
@Composable
internal fun GoalBubble(row: ChatRow.Goal) {
    val colors = LumynoidTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(shape = RoundedCornerShape(18.dp), color = colors.fill, contentColor = colors.text, modifier = Modifier.widthIn(max = 280.dp)) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    LucideIcon(R.drawable.ic_lucide_target, contentDescription = null, size = 13.dp, tint = colors.signalText)
                    Text(stringResource(R.string.goal_title), style = MaterialTheme.typography.labelMedium, color = colors.signalText)
                }
                Text(row.text, style = MaterialTheme.typography.bodyLarge)
                if (row.event.attachments.isNotEmpty()) AttachmentChips(row.event.attachments.map { it.name })
            }
        }
    }
}

/** The card that closes a goal in the chat: what became of it, why, and what it took. */
@Composable
internal fun GoalEndCard(row: ChatRow.GoalEnd) {
    val colors = LumynoidTheme.colors
    val done = row.status == GoalStatus.DONE
    val worked = workedText(row.workedMillis) ?: stringResource(R.string.goal_time_short)
    val tokens = row.tokens?.let { stringResource(R.string.goal_tokens, Formatters.formatCount(it, Locale.getDefault())) }
    Column(
        Modifier.fillMaxWidth().border(1.dp, colors.borderStrong, LumynoidShapes.card).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (done) {
                Box(Modifier.size(20.dp).background(colors.signal, CircleShape), contentAlignment = Alignment.Center) {
                    LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 12.dp, tint = colors.onSignal)
                }
            } else {
                LucideIcon(R.drawable.ic_lucide_target, contentDescription = null, size = 20.dp, tint = colors.text2)
            }
            Text(
                goalStatusTitle(row.status),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.text,
            )
        }
        Text(
            row.reason?.takeIf { it.isNotBlank() } ?: stringResource(R.string.goal_cause_limit),
            style = MaterialTheme.typography.bodyMedium, color = colors.text2,
        )
        Text(
            if (tokens == null) worked else stringResource(R.string.goal_joined, worked, tokens),
            style = MaterialTheme.typography.labelSmall, color = colors.text3,
        )
    }
}

/** The composer's mark that the text will be sent as a goal; a tap goes back to a plain message and keeps the text. */
@Composable
internal fun GoalChip(enabled: Boolean, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(
        modifier
            .clip(CircleShape)
            .background(colors.signalSoft)
            .clickable(enabled = enabled, onClickLabel = stringResource(R.string.goal_leave), role = Role.Button, onClick = onRemove)
            .heightIn(min = 32.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_target, contentDescription = null, size = 14.dp, tint = colors.signalText)
        Text(stringResource(R.string.goal_title), style = MaterialTheme.typography.labelMedium, color = colors.signalText)
        LucideIcon(R.drawable.ic_lucide_x, contentDescription = null, size = 13.dp, tint = colors.signalText)
    }
}

private const val MINUTE_MILLIS = 60_000L
private const val CLOCK_REFRESH_MILLIS = 15_000L
