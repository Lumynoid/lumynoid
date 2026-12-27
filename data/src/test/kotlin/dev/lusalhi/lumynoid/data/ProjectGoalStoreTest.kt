package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.GoalCause
import dev.lusalhi.lumynoid.core.GoalCreation
import dev.lusalhi.lumynoid.core.GoalMove
import dev.lusalhi.lumynoid.core.GoalStart
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.UuidV7
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Story 13.3: the goals of chats through the real Room graph (AD-35). */
class ProjectGoalStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun open(): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(folder.newFile("lumynoid.db").path) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()

    private fun chats(
        dao: LumynoidDao,
        withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit = { action -> action(emptySet()) },
        deleteWhenIdle: suspend (String, suspend () -> Unit) -> Boolean = { _, delete -> delete(); true },
        endGoals: suspend (Set<String>) -> Unit = {},
    ) = RoomConversationPort(
        dao, UuidV7, Clock { 1L }, EventBlobStore(File(folder.root, "event-blobs")), withLifecycle, deleteWhenIdle, NoChatWorkspaces,
        endGoals = endGoals,
    )

    private fun projects(
        dao: LumynoidDao,
        chats: RoomConversationPort,
        withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit = { action -> action(emptySet()) },
        endGoals: suspend (Set<String>) -> Unit = {},
    ) = RoomProjectPort(dao, UuidV7, chats, withLifecycle, deleteWorkspace = {}, endGoals = endGoals)

    /** A goal in the chat [chat], or in a new chat of [projectId]. */
    private suspend fun RoomProjectPort.newGoal(
        dao: LumynoidDao, projectId: String?, text: String = "Build it", chat: String? = null,
    ): ProjectGoal = assertIs<GoalCreation.Created>(createGoal(chat ?: chats(dao).create(text, projectId).id, text)).goal

    @Test
    fun aGoalIsStoredForItsChatWithTheProjectOfThatChatOrNoneInAPlainOne() = runTest {
        val db = open()
        val chats = chats(db.dao())
        val projects = projects(db.dao(), chats)
        val project = assertNotNull(projects.create("App"))
        val chat = chats.create("hello", project.id)

        val goal = projects.newGoal(db.dao(), project.id, "Make the tests pass\nwith care", chat.id)

        assertEquals(listOf(GoalStatus.ACTIVE, 0, 1, null), listOf(goal.status, goal.round, goal.countFromRound, goal.cause))
        assertEquals(listOf(project.id, chat.id, "Make the tests pass\nwith care"), listOf(goal.projectId, goal.conversationId, goal.text))
        assertEquals(goal, projects.observeGoal(chat.id).first())
        assertEquals(goal, projects.goal(goal.id))
        assertEquals(listOf(goal), projects.activeGoals())
        assertEquals(listOf(goal), projects.goalsOfConversations(setOf(goal.conversationId, "other")))
        assertEquals(emptyList(), projects.goalsOfConversations(emptySet()))

        val plain = projects.newGoal(db.dao(), null, "In a plain chat")
        assertNull(plain.projectId)
        assertEquals(plain, projects.observeGoal(plain.conversationId).first())
        assertEquals(listOf(goal, plain), projects.activeGoals())
    }

    @Test
    fun aSecondActiveGoalIsRefusedInTheChatAndInItsProjectAndSoIsAMissingChatOrADeletingProject() = runTest {
        val db = open()
        val chats = chats(db.dao())
        val projects = projects(db.dao(), chats)
        val project = assertNotNull(projects.create("App"))
        val first = projects.newGoal(db.dao(), project.id)
        val sibling = chats.create("sibling", project.id)
        val plain = projects.newGoal(db.dao(), null)

        assertEquals(GoalCreation.AlreadyActive, projects.createGoal(first.conversationId, "Another"))
        assertEquals(GoalCreation.AlreadyActive, projects.createGoal(sibling.id, "Another"))
        assertEquals(GoalCreation.AlreadyActive, projects.createGoal(plain.conversationId, "Another"))
        assertEquals(GoalCreation.Unavailable, projects.createGoal("missing", "x"))
        db.dao().markProjectDeleting(project.id)
        assertEquals(GoalCreation.Unavailable, projects.createGoal(sibling.id, "x"))
        assertEquals(listOf(first, plain), projects.activeGoals())
    }

    @Test
    fun aNewGoalStopsThePausedOrBlockedGoalsOfItsChatAndOfNoOtherChat() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val project = assertNotNull(projects.create("App"))
        val paused = projects.newGoal(db.dao(), project.id, "one")
        assertTrue(projects.transitionGoal(paused.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.PAUSED, 0, GoalCause.CANCELLED)))
        val elsewhere = projects.newGoal(db.dao(), project.id, "elsewhere")
        assertTrue(projects.transitionGoal(elsewhere.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.BLOCKED, 0, GoalCause.NO_TOOL_CALLS)))

        val fresh = projects.newGoal(db.dao(), project.id, "two", paused.conversationId)

        assertEquals(GoalStatus.STOPPED, projects.goal(paused.id)?.status)
        assertEquals(GoalCause.USER_STOPPED, projects.goal(paused.id)?.cause)
        assertEquals(GoalStatus.BLOCKED, projects.goal(elsewhere.id)?.status)
        assertEquals(fresh, projects.observeGoal(paused.conversationId).first())
    }

    @Test
    fun anOldChatWhoseWorkspaceIsNotSettledYetGetsNoGoal() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        db.dao().insertConversation(ConversationEntity("old", 1L, "Old chat", legacyWorkspacePending = true))
        assertEquals(GoalCreation.Unavailable, projects.createGoal("old", "x"))
        db.dao().adoptLegacyWorkspace("old", hasData = true, untitledProject = "Untitled")
        assertEquals("old", assertIs<GoalCreation.Created>(projects.createGoal("old", "x")).goal.projectId)
    }

    @Test
    fun aMoveThatExpectsATextFailsOnceTheUserChangedIt() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val goal = projects.newGoal(db.dao(), null, "Old text")
        assertTrue(projects.setGoalText(goal.id, "New text"))
        val done = GoalMove(GoalStatus.DONE, 0, GoalCause.AGENT_REPORT, "ok")
        assertFalse(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, done, expectedText = "Old text"))
        assertEquals(GoalStatus.ACTIVE, projects.goal(goal.id)?.status)
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, done, expectedText = "New text"))
    }

    @Test
    fun theOpenGoalOfAProjectIsItsActiveOneElseTheNewestThatCanGoOn() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val project = assertNotNull(projects.create("App"))
        assertNull(projects.observeOpenGoal(project.id).first())
        val older = projects.newGoal(db.dao(), project.id, "older")
        assertTrue(projects.transitionGoal(older.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.PAUSED, 0)))
        val newer = projects.newGoal(db.dao(), project.id, "newer")
        assertTrue(projects.transitionGoal(newer.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.BLOCKED, 0)))
        projects.newGoal(db.dao(), null, "a plain chat")

        assertEquals(newer.id, projects.observeOpenGoal(project.id).first()?.id)
        assertTrue(projects.transitionGoal(older.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        assertEquals(older.id, projects.observeOpenGoal(project.id).first()?.id)
        assertTrue(projects.transitionGoal(older.id, GoalStatus.ACTIVE, 1, GoalMove(GoalStatus.DONE, 1)))
        assertTrue(projects.transitionGoal(newer.id, GoalStatus.BLOCKED, 0, GoalMove(GoalStatus.STOPPED, 0)))
        assertNull(projects.observeOpenGoal(project.id).first())
    }

    @Test
    fun theTextOfAGoalChangesUntilTheGoalIsOver() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val goal = projects.newGoal(db.dao(), null, "old")
        assertTrue(projects.setGoalText(goal.id, "new"))
        assertEquals(goal.copy(text = "new"), projects.goal(goal.id))
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.PAUSED, 0)))
        assertTrue(projects.setGoalText(goal.id, "newer"))
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.STOPPED, 0)))
        assertFalse(projects.setGoalText(goal.id, "too late"))
        assertFalse(projects.setGoalText("missing", "x"))
        assertEquals("newer", projects.goal(goal.id)?.text)
    }

    @Test
    fun aTransitionIsACompareAndSetOnStatusAndRoundAndKeepsWhatItDoesNotChange() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val project = assertNotNull(projects.create("App"))
        val goal = projects.newGoal(db.dao(), project.id)

        assertFalse(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 5, GoalMove(GoalStatus.ACTIVE, 6)))
        assertFalse(projects.transitionGoal(goal.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        assertFalse(projects.transitionGoal("missing", GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        // The same move twice only works once: a round never runs twice.
        assertFalse(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        assertEquals(1, projects.goal(goal.id)?.round)
        assertEquals(1, projects.goal(goal.id)?.countFromRound)

        assertTrue(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 1, GoalMove(GoalStatus.BLOCKED, 1, GoalCause.AGENT_REPORT, "Need a key.")))
        assertEquals(
            listOf(GoalStatus.BLOCKED, GoalCause.AGENT_REPORT, "Need a key."),
            projects.goal(goal.id)?.let { listOf(it.status, it.cause, it.reason) },
        )
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.BLOCKED, 1, GoalMove(GoalStatus.ACTIVE, 2, countFromRound = 2)))
        val resumed = assertNotNull(projects.goal(goal.id))
        assertEquals(listOf(GoalStatus.ACTIVE, 2, 2, null, null), listOf(resumed.status, resumed.round, resumed.countFromRound, resumed.cause, resumed.reason))
    }

    @Test
    fun aGoalCannotBecomeActiveNextToAnActiveOneOrInADeletingProject() = runTest {
        val db = open()
        val projects = projects(db.dao(), chats(db.dao()))
        val project = assertNotNull(projects.create("App"))
        val old = projects.newGoal(db.dao(), project.id, "old")
        assertTrue(projects.transitionGoal(old.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.PAUSED, 0)))
        val fresh = projects.newGoal(db.dao(), project.id, "fresh")

        assertFalse(projects.transitionGoal(old.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        assertEquals(GoalStatus.PAUSED, projects.goal(old.id)?.status)
        assertTrue(projects.transitionGoal(fresh.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.PAUSED, 0)))
        db.dao().markProjectDeleting(project.id)
        assertFalse(projects.transitionGoal(old.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.ACTIVE, 1)))
        // Ending a goal is allowed anywhere.
        assertTrue(projects.transitionGoal(old.id, GoalStatus.PAUSED, 0, GoalMove(GoalStatus.STOPPED, 0, GoalCause.USER_STOPPED)))
    }

    @Test
    fun aGoalOfAnUnknownStatusReadsAsNoGoalAndTheGoalSurvivesAReopen() = runTest {
        val file = folder.newFile("reopen.db")
        fun open() = Room.databaseBuilder<LumynoidDatabase>(file.path) { LumynoidDatabase_Impl() }.setDriver(BundledSQLiteDriver()).build()
        val first = open()
        val projects = projects(first.dao(), chats(first.dao()))
        val project = assertNotNull(projects.create("App"))
        val goal = projects.newGoal(first.dao(), project.id)
        assertTrue(projects.transitionGoal(goal.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.ACTIVE, 3, countFromRound = 2)))
        first.close()

        val second = open()
        val reopened = projects(second.dao(), chats(second.dao()))
        assertEquals(listOf(GoalStatus.ACTIVE, 3, 2), reopened.goal(goal.id)?.let { listOf(it.status, it.round, it.countFromRound) })
        second.dao().updateGoal(goal.id, "active", 3, "from_the_future", 3, null, null, null)
        assertNull(reopened.goal(goal.id))
        assertNull(reopened.observeGoal(goal.conversationId).first())
        second.close()
    }

    @Test
    fun deletingTheChatOrTheProjectTakesTheGoalRowsWithIt() = runTest {
        val db = open()
        val chats = chats(db.dao())
        val projects = projects(db.dao(), chats)
        val project = assertNotNull(projects.create("App"))
        val a = projects.newGoal(db.dao(), project.id, "a")
        assertTrue(projects.transitionGoal(a.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.DONE, 0, GoalCause.AGENT_REPORT, "ok")))
        val b = projects.newGoal(db.dao(), project.id, "b")
        assertTrue(projects.transitionGoal(b.id, GoalStatus.ACTIVE, 0, GoalMove(GoalStatus.STOPPED, 0, GoalCause.USER_STOPPED)))
        val survivor = assertNotNull(projects.create("Survivor"))
        val keep = projects.newGoal(db.dao(), survivor.id, "keep")

        assertTrue(chats.delete(a.conversationId))
        assertNull(projects.goal(a.id))
        assertNotNull(projects.goal(b.id))

        assertTrue(projects.delete(project.id))
        assertNull(projects.goal(b.id))
        assertEquals(keep, projects.goal(keep.id))
    }

    @Test
    fun deletionAsksTheRunnerToEndTheGoalsOfTheChatsFirst() = runTest {
        val db = open()
        val asked = mutableListOf<Set<String>>()
        val chats = chats(db.dao(), endGoals = { asked += it })
        val projects = projects(db.dao(), chats, endGoals = { asked += it })
        val project = assertNotNull(projects.create("App"))
        val one = chats.create("one", project.id)
        val two = chats.create("two", project.id)

        assertTrue(chats.delete(one.id))
        assertTrue(projects.delete(project.id))

        assertEquals(listOf(setOf(one.id), setOf(two.id)), asked)
    }

    @Test
    fun aRunningGoalIsStoppedAndItsRoundAwaitedWhenItsChatOrProjectIsDeletedAndOtherTasksRefuseTheDeletion() = runTest {
        val db = open()
        val scopePort = chats(db.dao())
        val hold = CompletableDeferred<Unit>()
        lateinit var runner: TaskRunner
        val chats = chats(
            db.dao(), { runner.withConversationLifecycle(it) }, { id, delete -> runner.deleteWhenIdle(id, delete) },
            endGoals = { runner.endGoalsForDeletion(it) },
        )
        val projects = projects(db.dao(), chats, { runner.withConversationLifecycle(it) }, endGoals = { runner.endGoalsForDeletion(it) })
        runner = TaskRunner(
            LlmPort { flow { emit(LlmChunk.TextDelta("working")); hold.await(); emit(LlmChunk.Done()) } },
            RoomEventRepository(db.dao(), EventBlobStore(File(folder.root, "event-blobs"))), backgroundScope,
            resolveWorkspace = scopePort::workspace,
            projectGoals = projects,
        )
        runner.pendingConversations.first { it != null }
        val project = assertNotNull(projects.create("App"))

        // A goal chat with a running round is deleted: the goal stops, the round is awaited, the rows go.
        val started = assertIs<GoalStart.Started>(runner.startGoal(chats.create("goal", project.id).id, "Build it")).goal
        runner.active.first { it?.conversationId == started.conversationId }
        assertTrue(chats.delete(started.conversationId))
        assertNull(projects.goal(started.id))
        assertFalse(runner.busy.value)
        assertEquals(emptyList(), db.dao().projectConversationIds(project.id))

        // With a message of the user waiting in the same chat the deletion is refused and the goal stays as it is.
        val second = assertIs<GoalStart.Started>(runner.startGoal(chats.create("goal", project.id).id, "Again")).goal
        runner.active.first { it?.conversationId == second.conversationId }
        runner.submit(TaskRequest(Origin.User, second.conversationId, "hello"))
        assertFalse(chats.delete(second.conversationId))
        assertEquals(GoalStatus.ACTIVE, projects.goal(second.id)?.status)
        assertFalse(projects.delete(project.id))
        assertEquals(GoalStatus.ACTIVE, projects.goal(second.id)?.status)

        // Let everything end: the rounds run until the goal is blocked for answering without a tool, then the project goes.
        hold.complete(Unit)
        runner.busy.first { !it }
        assertTrue(projects.delete(project.id))
        assertNull(projects.goal(second.id))
    }

    @Test
    fun deletingAProjectWithARunningGoalRoundStopsTheGoalAwaitsTheRoundAndDeletesEverything() = runTest {
        val db = open()
        val scopePort = chats(db.dao())
        val hold = CompletableDeferred<Unit>()
        lateinit var runner: TaskRunner
        val chats = chats(
            db.dao(), { runner.withConversationLifecycle(it) }, { id, delete -> runner.deleteWhenIdle(id, delete) },
            endGoals = { runner.endGoalsForDeletion(it) },
        )
        val projects = projects(db.dao(), chats, { runner.withConversationLifecycle(it) }, endGoals = { runner.endGoalsForDeletion(it) })
        runner = TaskRunner(
            LlmPort { flow { emit(LlmChunk.TextDelta("working")); hold.await(); emit(LlmChunk.Done()) } },
            RoomEventRepository(db.dao(), EventBlobStore(File(folder.root, "event-blobs"))), backgroundScope,
            resolveWorkspace = scopePort::workspace,
            projectGoals = projects,
        )
        runner.pendingConversations.first { it != null }
        val project = assertNotNull(projects.create("App"))
        val started = assertIs<GoalStart.Started>(runner.startGoal(chats.create("goal", project.id).id, "Build it")).goal
        runner.active.first { it?.conversationId == started.conversationId }

        assertTrue(projects.delete(project.id))

        assertNull(projects.goal(started.id))
        assertEquals(emptyList(), projects.observeAll().first())
        assertEquals(emptyList(), db.dao().projectConversationIds(project.id))
        assertFalse(runner.busy.value)
    }

    @Test
    fun aDeletionRefusedBecauseOfAScheduleLeavesTheGoalAndNeverAsksTheRunnerToEndIt() = runTest {
        val db = open()
        val asked = mutableListOf<Set<String>>()
        val chats = chats(db.dao(), endGoals = { asked += it })
        val projects = projects(db.dao(), chats, endGoals = { asked += it })
        val project = assertNotNull(projects.create("App"))
        val goal = projects.newGoal(db.dao(), project.id)
        RoomScheduledTaskStore(db.dao()).insert(
            ScheduledTask(
                id = "sched", prompt = "Daily", schedule = TaskSchedule.Daily(9, 0, "UTC"), conversationId = goal.conversationId,
                projectId = project.id, enabled = true, nextFireAtMillis = 1_800_000_000_000L, createdAt = 1L,
            ),
        )

        // The chat holds a schedule, and this project port has no way to delete schedules: both deletions refuse.
        assertFalse(chats.delete(goal.conversationId))
        assertFalse(projects.delete(project.id))

        assertEquals(emptyList(), asked)
        assertEquals(GoalStatus.ACTIVE, projects.goal(goal.id)?.status)
        assertEquals(goal, projects.goal(goal.id))
    }
}
