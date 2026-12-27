package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * The goals of chats in memory, with the checks of the real port (one active goal per chat and per project, a new goal stops the
 * paused or blocked one of its chat) and switches for the failures a phone can have.
 */
internal class FakeProjectGoals : ProjectGoalPort {
    private val state = MutableStateFlow<List<ProjectGoal>>(emptyList())
    val goals: List<ProjectGoal> get() = state.value

    /** The chats that exist, with the project of each; a goal may only be made for one of them. */
    val chats = linkedMapOf<String, String?>()
    val deleting = mutableSetOf<String>()
    var failReads = false

    /** A dead process writes nothing: its coroutines are cancelled, and nothing they still try reaches the store. */
    var frozen = false
    var failMoves = false

    /** Runs right before a move is checked, as another caller acting just after the goal was read would. */
    var beforeMove: suspend (GoalMove) -> Unit = {}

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

    override fun observeGoal(conversationId: String): Flow<ProjectGoal?> =
        state.map { all -> all.lastOrNull { it.conversationId == conversationId } }

    override fun observeOpenGoal(projectId: String): Flow<ProjectGoal?> = state.map { all ->
        val own = all.filter { it.projectId == projectId }
        own.lastOrNull { it.status == GoalStatus.ACTIVE } ?: own.lastOrNull { it.status.isResumable }
    }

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

    /** Another goal is active in the same chat or, in a project, in any chat of it. */
    private fun hasOtherActive(conversationId: String, projectId: String?, exceptId: String? = null) = goals.any {
        it.id != exceptId && it.status == GoalStatus.ACTIVE &&
            (it.conversationId == conversationId || (projectId != null && it.projectId == projectId))
    }

    override suspend fun createGoal(conversationId: String, text: String): GoalCreation {
        val projectId = chats[conversationId]
        if (frozen || conversationId !in chats || projectId in deleting) return GoalCreation.Unavailable
        if (hasOtherActive(conversationId, projectId)) return GoalCreation.AlreadyActive
        state.value = state.value.map {
            if (it.conversationId == conversationId && it.status.isResumable) it.copy(status = GoalStatus.STOPPED, cause = GoalCause.USER_STOPPED) else it
        }
        val goal = ProjectGoal("goal-${++counter}", projectId, text, conversationId, GoalStatus.ACTIVE, round = 0, countFromRound = 1)
        state.value += goal
        return GoalCreation.Created(goal)
    }

    override suspend fun setGoalText(goalId: String, text: String): Boolean {
        val current = goals.firstOrNull { it.id == goalId } ?: return false
        if (frozen || (current.status != GoalStatus.ACTIVE && !current.status.isResumable)) return false
        state.value = state.value.map { if (it.id == goalId) it.copy(text = text) else it }
        return true
    }

    override suspend fun transitionGoal(
        goalId: String, expectedStatus: GoalStatus, expectedRound: Int, next: GoalMove, expectedText: String?,
    ): Boolean {
        if (failMoves) throw IOException("write failed")
        if (frozen) return false
        beforeMove(next)
        val current = goals.firstOrNull { it.id == goalId } ?: return false
        if (current.status != expectedStatus || current.round != expectedRound) return false
        if (expectedText != null && current.text != expectedText) return false
        if (next.status == GoalStatus.ACTIVE && current.status != GoalStatus.ACTIVE &&
            hasOtherActive(current.conversationId, current.projectId, goalId)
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
