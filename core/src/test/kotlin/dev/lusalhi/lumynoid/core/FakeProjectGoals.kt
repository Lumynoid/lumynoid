package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * The goals of projects in memory, with the checks of the real port (one active goal per project, a new goal stops a paused or
 * blocked one, a chat made with the goal) and switches for the failures a phone can have.
 */
internal class FakeProjectGoals(
    private val projects: Set<String> = setOf("p1"),
    /** Called with the chat this port made for a goal, so the runner's workspace lookup can know it. */
    private val onNewChat: (conversationId: String, projectId: String) -> Unit = { _, _ -> },
) : ProjectGoalPort {
    private val state = MutableStateFlow<List<ProjectGoal>>(emptyList())
    val goals: List<ProjectGoal> get() = state.value

    /** The chats that exist, with the project of each; a goal may only be made for one of them. */
    val chats = linkedMapOf<String, String?>()
    val deleting = mutableSetOf<String>()
    var failReads = false

    /** A dead process writes nothing: its coroutines are cancelled, and nothing they still try reaches the store. */
    var frozen = false
    var failMoves = false

    /** Runs right after a successful move, inside the call, as another caller acting at that very moment would. */
    var afterMove: suspend (ProjectGoal, GoalMove) -> Unit = { _, _ -> }
    val moves = mutableListOf<GoalMove>()
    private var counter = 0

    fun chat(id: String, projectId: String?) {
        chats[id] = projectId
    }

    fun get(id: String): ProjectGoal = goals.first { it.id == id }

    fun latest(): ProjectGoal = goals.last()

    /** Puts a goal in a state directly, as a goal that an earlier run left. */
    fun seed(goal: ProjectGoal) {
        state.value = state.value.filterNot { it.id == goal.id } + goal
    }

    override fun observeGoal(projectId: String): Flow<ProjectGoal?> = state.map { all -> all.lastOrNull { it.projectId == projectId } }

    override suspend fun goal(goalId: String): ProjectGoal? {
        if (failReads) throw IOException("read failed")
        return goals.firstOrNull { it.id == goalId }
    }

    override suspend fun activeGoals(): List<ProjectGoal> {
        if (failReads) throw IOException("read failed")
        return goals.filter { it.status == GoalStatus.ACTIVE }
    }

    override suspend fun goalsOfConversations(conversationIds: Set<String>): List<ProjectGoal> =
        goals.filter { it.conversationId in conversationIds }

    override suspend fun createGoal(projectId: String, text: String, conversationId: String?): GoalCreation {
        if (frozen || projectId !in projects || projectId in deleting) return GoalCreation.Unavailable
        if (conversationId != null && chats[conversationId] != projectId) return GoalCreation.Unavailable
        if (goals.any { it.projectId == projectId && it.status == GoalStatus.ACTIVE }) return GoalCreation.AlreadyActive
        state.value = state.value.map {
            if (it.projectId == projectId && it.status.isResumable) it.copy(status = GoalStatus.STOPPED, cause = GoalCause.USER_STOPPED) else it
        }
        val chat = conversationId ?: "goal-chat-${++counter}".also {
            chats[it] = projectId
            onNewChat(it, projectId)
        }
        val goal = ProjectGoal("goal-${++counter}", projectId, text, chat, GoalStatus.ACTIVE, round = 0, countFromRound = 1)
        state.value += goal
        return GoalCreation.Created(goal)
    }

    override suspend fun transitionGoal(goalId: String, expectedStatus: GoalStatus, expectedRound: Int, next: GoalMove): Boolean {
        if (failMoves) throw IOException("write failed")
        if (frozen) return false
        val current = goals.firstOrNull { it.id == goalId } ?: return false
        if (current.status != expectedStatus || current.round != expectedRound) return false
        if (next.status == GoalStatus.ACTIVE && current.status != GoalStatus.ACTIVE &&
            goals.any { it.id != goalId && it.projectId == current.projectId && it.status == GoalStatus.ACTIVE }
        ) {
            return false
        }
        val moved = current.copy(
            status = next.status, round = next.round, cause = next.cause, reason = next.reason,
            countFromRound = next.countFromRound ?: current.countFromRound,
        )
        state.value = state.value.map { if (it.id == goalId) moved else it }
        moves += next
        afterMove(moved, next)
        return true
    }
}
