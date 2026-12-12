package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectToolRule
import dev.lusalhi.lumynoid.core.UuidV7
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AD-32: the tool rules of a project, through the production Room graph. */
class ProjectRuleStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun open(file: File): LumynoidDatabase =
        Room.databaseBuilder<LumynoidDatabase>(file.path) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()

    private fun projectPort(db: LumynoidDatabase, now: () -> Long = { 7L }, deleteWorkspace: suspend (String) -> Unit = {}): RoomProjectPort {
        val chats = RoomConversationPort(
            db.dao(), UuidV7, Clock { 1L }, EventBlobStore(File(folder.root, "event-blobs")),
            { action -> action(emptySet()) }, { _, delete -> delete(); true }, NoChatWorkspaces,
        )
        return RoomProjectPort(
            db.dao(), UuidV7, chats, { action -> action(emptySet()) }, deleteWorkspace, clock = Clock { now() },
        )
    }

    @Test
    fun noStoredRuleMeansNoRuleAndOneRuleExistsPerProjectAndKey() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db)
        val a = assertNotNull(projects.create("A"))
        val b = assertNotNull(projects.create("B"))
        assertNull(projects.rule(a.id, "shell"))

        assertTrue(projects.setRule(a.id, "shell", ProjectRuleEffect.ALLOW))
        assertEquals(ProjectToolRule(a.id, "shell", ProjectRuleEffect.ALLOW, 7L), projects.rule(a.id, "shell"))
        // Another project and another key are not touched.
        assertNull(projects.rule(b.id, "shell"))
        assertNull(projects.rule(a.id, "web_search"))

        // A change replaces the rule, it does not add a second one.
        assertTrue(projects.setRule(a.id, "shell", ProjectRuleEffect.BLOCK))
        assertEquals(listOf(ProjectRuleEffect.BLOCK), projects.observeRules(a.id).first().map { it.effect })

        projects.setRule(a.id, "web_search", ProjectRuleEffect.ALLOW)
        assertEquals(listOf("shell", "web_search"), projects.observeRules(a.id).first().map { it.ruleKey })
        projects.removeRule(a.id, "shell")
        assertNull(projects.rule(a.id, "shell"))
        assertEquals(listOf("web_search"), projects.observeRules(a.id).first().map { it.ruleKey })
        // Removing what is not there is fine.
        projects.removeRule(a.id, "shell")
        db.close()
    }

    @Test
    fun rulesSurviveARestart() = runTest {
        val file = folder.newFile("lumynoid.db")
        val first = open(file)
        val project = assertNotNull(projectPort(first).create("A"))
        assertTrue(projectPort(first).setRule(project.id, "shell", ProjectRuleEffect.ALLOW))
        first.close()

        val second = open(file)
        assertEquals(ProjectRuleEffect.ALLOW, projectPort(second).rule(project.id, "shell")?.effect)
        second.close()
    }

    @Test
    fun aRuleIsNeverWrittenForAMissingProjectOrOneBeingDeleted() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db)
        assertFalse(projects.setRule("nowhere", "shell", ProjectRuleEffect.ALLOW))
        assertNull(projects.rule("nowhere", "shell"))

        val project = assertNotNull(projects.create("A"))
        assertTrue(projects.setRule(project.id, "shell", ProjectRuleEffect.ALLOW))
        db.dao().markProjectDeleting(project.id)
        assertFalse(projects.setRule(project.id, "web_search", ProjectRuleEffect.BLOCK))
        assertNull(projects.rule(project.id, "web_search"))
        db.close()
    }

    @Test
    fun deletingAProjectDeletesItsRulesAndOnlyIts() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db)
        val doomed = assertNotNull(projects.create("Doomed"))
        val survivor = assertNotNull(projects.create("Survivor"))
        projects.setRule(doomed.id, "shell", ProjectRuleEffect.ALLOW)
        projects.setRule(doomed.id, "web_read", ProjectRuleEffect.BLOCK)
        projects.setRule(survivor.id, "shell", ProjectRuleEffect.BLOCK)

        assertTrue(projects.delete(doomed.id))
        assertEquals(emptyList(), projects.observeRules(doomed.id).first())
        assertEquals(listOf("shell"), projects.observeRules(survivor.id).first().map { it.ruleKey })
        db.close()
    }

    @Test
    fun aResumedDeletionAlsoRemovesTheRules() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        var failing = true
        val projects = projectPort(db, deleteWorkspace = { if (failing) throw IOException("volume gone") })
        val project = assertNotNull(projects.create("Doomed"))
        projects.setRule(project.id, "shell", ProjectRuleEffect.ALLOW)

        assertFailsWith<IOException> { projects.delete(project.id) }
        // The project is marked and kept, and so are its rules until the cleanup ends.
        assertEquals(1, projects.observeRules(project.id).first().size)
        // A rule cannot be added while the deletion is pending.
        assertFalse(projects.setRule(project.id, "web_search", ProjectRuleEffect.ALLOW))

        failing = false
        assertTrue(projects.delete(project.id))
        assertEquals(emptyList(), projects.observeRules(project.id).first())
        assertNull(db.dao().project(project.id))
        db.close()
    }

    @Test
    fun deletingAChatOfTheProjectLeavesItsRules() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db)
        val chats = RoomConversationPort(
            db.dao(), UuidV7, Clock { 1L }, EventBlobStore(File(folder.root, "event-blobs")),
            { action -> action(emptySet()) }, { _, delete -> delete(); true }, NoChatWorkspaces,
        )
        val project = assertNotNull(projects.create("A"))
        val chat = chats.create("where the rule was made", project.id)
        assertTrue(projects.setRule(project.id, "shell", ProjectRuleEffect.ALLOW))

        assertTrue(chats.delete(chat.id))
        assertNull(db.dao().conversationWorkspace(chat.id))
        assertEquals(ProjectRuleEffect.ALLOW, projects.rule(project.id, "shell")?.effect)
        db.close()
    }

    @Test
    fun aRowWithAnUnknownEffectReadsAsNoRule() = runTest {
        val db = open(folder.newFile("lumynoid.db"))
        val projects = projectPort(db)
        val project = assertNotNull(projects.create("A"))
        db.dao().putToolRule(ProjectToolRuleEntity(project.id, "shell", "maybe", 1L))
        assertNull(projects.rule(project.id, "shell"))
        assertEquals(emptyList(), projects.observeRules(project.id).first())
        db.close()
    }
}
