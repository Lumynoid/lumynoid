package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.PendingApproval
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.UnfinishedTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * A tap on the notification of a card that came back (AD-22): once recovery is done the card is among the approvals, so the tap
 * focuses it; when the card ended while the app was dead, the tap still opens the chat.
 */
class ApprovalRestoreNavigationTest {
    private val now = 10_000_000L

    /** One task of the previous run whose last event is its approval request, expiring at [expiresAt]. */
    private class PreviousRun(expiresAt: Long) : EventRepository {
        private val call = TaskEvent.RequestedToolCall(
            ToolCall("call-1", "shell_exec", """{"command":"ls"}"""), UiText("card.shell"),
        )
        val log = mutableListOf<TaskEvent>(
            TaskEvent.TaskQueued("q", "task-1", 1L),
            TaskEvent.UserMessage("u", "task-1", 2L, Origin.User, "hi"),
            TaskEvent.ToolCallRequested("tr", "task-1", 3L, "", listOf(call)),
            TaskEvent.ApprovalRequested("ev-1", "task-1", 4L, ToolApproval("apr-1", call, RiskAssessment.DESTRUCTIVE, expiresAt)),
        )

        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?) = true
        override suspend fun append(conversationId: String, event: TaskEvent) { log += event }
        override fun observe(conversationId: String): Flow<List<TaskEvent>> = flowOf(log.toList())
        override suspend fun history(conversationId: String): List<TaskEvent> = log.toList()
        override suspend fun unfinishedTasks() = listOf(
            UnfinishedTask("task-1", "conv-1", Origin.User, null, 256, TaskKind.CONVERSATION),
        ).filter { log.last().needsRecovery }
    }

    /** Recovery stays open until [release] is called, so what happens before it ends can be looked at. */
    private fun <T> started(expiresAt: Long, block: suspend (TaskRunner, PreviousRun, CompletableDeferred<Unit>) -> T): T = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            withTimeout(5_000) {
                val run = PreviousRun(expiresAt)
                val release = CompletableDeferred<Unit>()
                val runner = TaskRunner(
                    LlmPort { flowOf(LlmChunk.Done()) }, run, scope, Clock { now },
                    resolveWorkspace = { ConversationWorkspace.Plain },
                    beforeAdmission = { release.await() },
                )
                block(runner, run, release)
            }
        } finally {
            scope.cancel()
        }
    }

    private val tapped = ApprovalTarget(taskId = "task-1", eventId = "ev-1", conversationId = "conv-1")

    @Test
    fun aTapAndTheNotificationsWaitForRecoveryAndThenFindTheCardThatCameBack() = started(expiresAt = now + 60_000) { runner, _, release ->
        coroutineScope {
            val navigation = async { resolveTappedApproval(runner, tapped) }
            val emissions = Channel<Map<String, PendingApproval>>(Channel.UNLIMITED)
            val watching = launch { approvalsAfterRecovery(runner).collect { emissions.send(it) } }
            delay(200)
            // Recovery is open: nothing is resolved, and the notifications have seen no approvals, not even an empty set.
            assertFalse(navigation.isCompleted)
            assertTrue(emissions.tryReceive().isFailure)

            release.complete(Unit)

            assertEquals(ApprovalNavigation.FocusCard("conv-1", "ev-1"), navigation.await())
            assertEquals(listOf("ev-1"), emissions.receive().keys.toList())
            watching.cancel()
        }
    }

    @Test
    fun theTapStillOpensTheChatWhenTheCardEndedWhileTheAppWasDead() = started(expiresAt = now - 1) { runner, run, release ->
        release.complete(Unit)
        assertEquals(ApprovalNavigation.OpenConversation("conv-1"), resolveTappedApproval(runner, tapped))
        assertTrue(runner.pendingApprovals.value.isEmpty())
        assertEquals(FailureReason.APPROVAL_EXPIRED, (run.log.last() as TaskEvent.TaskFailed).reason)
    }
}
