package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.Project
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Conversations with an approval the user can still decide, by the same rule as the chat's `canDecide`. */
internal fun waitingConversationIds(approvals: Collection<PendingApproval>, elapsedNow: Long): Set<String> =
    approvals.filter { elapsedNow < it.elapsedDeadline }.mapTo(HashSet()) { it.conversationId }

/** The conversations list: waiting chats first, then the other plain chats split by day. Project chats live in their project. */
internal class ConversationGroups(
    val needsYou: List<Conversation>,
    val today: List<Conversation>,
    val earlier: List<Conversation>,
)

internal fun groupConversations(
    conversations: List<Conversation>,
    waitingIds: Set<String>,
    nowMillis: Long,
    zone: ZoneId,
): ConversationGroups {
    val newestFirst = conversations.sortedByDescending { it.lastActivityAt }
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val plain = newestFirst.filter { it.projectId == null && it.id !in waitingIds }
    val (todays, older) = plain.partition { Instant.ofEpochMilli(it.lastActivityAt).atZone(zone).toLocalDate() == today }
    return ConversationGroups(
        needsYou = newestFirst.filter { it.id in waitingIds },
        today = todays,
        earlier = older,
    )
}

/** When a row was last active: the clock time today, then yesterday, a weekday within the week, otherwise the date. */
internal sealed interface TimeLabel {
    data class Clock(val time: LocalTime) : TimeLabel
    data object Yesterday : TimeLabel
    data class Weekday(val day: java.time.DayOfWeek) : TimeLabel
    data class Date(val date: LocalDate) : TimeLabel
}

internal fun timeLabel(activityMillis: Long, nowMillis: Long, zone: ZoneId): TimeLabel {
    val at = Instant.ofEpochMilli(activityMillis).atZone(zone)
    val days = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().toEpochDay() - at.toLocalDate().toEpochDay()
    return when {
        days <= 0L -> TimeLabel.Clock(at.toLocalTime())
        days == 1L -> TimeLabel.Yesterday
        days < 7L -> TimeLabel.Weekday(at.dayOfWeek)
        else -> TimeLabel.Date(at.toLocalDate())
    }
}

/** One project row: its chat count comes from the conversations' `projectId`, its time from the newest of them. */
internal class ProjectSummary(val project: Project, val chatCount: Int, val lastActivityAt: Long?)

internal fun summarizeProjects(projects: List<Project>, conversations: List<Conversation>): List<ProjectSummary> {
    val byProject = conversations.filter { it.projectId != null }.groupBy { it.projectId }
    return projects.map { project ->
        val chats = byProject[project.id].orEmpty()
        ProjectSummary(project, chats.size, chats.maxOfOrNull { it.lastActivityAt })
    }.sortedByDescending { it.lastActivityAt ?: Long.MIN_VALUE }
}

internal fun canDeleteConversation(
    conversationId: String,
    pendingIds: Set<String>?,
    scheduledConversationIds: Set<String>,
): Boolean = pendingIds != null && conversationId !in pendingIds && conversationId !in scheduledConversationIds

/** Projects with unfinished member work; null until the runner is ready. */
internal fun pendingProjectIds(conversations: List<Conversation>, pendingIds: Set<String>?): Set<String>? =
    pendingIds?.let { pending -> conversations.mapNotNull { c -> c.projectId?.takeIf { c.id in pending } }.toSet() }

internal fun canDeleteProject(projectId: String, pendingProjectIds: Set<String>?, deletingIds: Set<String>): Boolean =
    pendingProjectIds != null && projectId !in pendingProjectIds && projectId !in deletingIds
