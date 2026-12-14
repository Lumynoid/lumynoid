package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectRulePort
import dev.lusalhi.lumynoid.core.ProjectToolRule
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The project page's list of tools that can ask (AD-32). */
class ProjectRulesTest {
    @Test
    fun theListNamesEveryToolThatCanAskOnceAndNothingElse() {
        assertEquals(
            listOf(
                "shell", "shell_replace_file", "shell_runtime_setup", "shell_package_plan", "shell_package_install",
                "shell_package_remove", "web_search", "web_read", "skill_search", "skill_marketplace", "skill_install_plan",
                "skill_install", "schedule_create", "schedule_update", "schedule_delete", "goal_propose",
            ),
            RULE_TOOLS.map { it.key },
        )
        // One shell key, never the two tool names it covers.
        assertTrue(RULE_TOOLS.none { it.key == "shell_exec" || it.key == "shell_process_start" })
    }

    @Test
    fun everyToolOfTheListHasACardWithATitleAndAnIcon() {
        for (tool in RULE_TOOLS) {
            assertTrue(tool.cardKey, tool.cardKey in TOOL_CARD_KEYS)
            assertNotEquals(tool.cardKey, TOOL_ICON_DEFAULT, toolIcon(tool.cardKey))
            assertNotEquals(tool.cardKey, R.string.tool_unknown, toolTitle(UiText(tool.cardKey)))
        }
    }

    @Test
    fun withoutRulesEveryToolAsksAndAStoredKeyWithoutANameStillShowsAtTheEnd() {
        assertTrue(ruleRows(emptyList()).all { it.effect == null && it.tool != null })
        assertEquals(RULE_TOOLS.map { it.key }, ruleRows(emptyList()).map { it.key })

        val rows = ruleRows(
            listOf(
                ProjectToolRule("p", "web_search", ProjectRuleEffect.ALLOW, 1L),
                ProjectToolRule("p", "skill_run", ProjectRuleEffect.BLOCK, 2L),
                ProjectToolRule("p", "future_tool", ProjectRuleEffect.ALLOW, 3L),
            ),
        )
        assertEquals(ProjectRuleEffect.ALLOW, rows.single { it.key == "web_search" }.effect)
        assertEquals(RULE_TOOLS.size + 2, rows.size)
        // The unnamed ones come last, in key order, with their effect, so they can be removed.
        assertEquals(listOf("future_tool", "skill_run"), rows.takeLast(2).map { it.key })
        assertEquals(listOf(ProjectRuleEffect.ALLOW, ProjectRuleEffect.BLOCK), rows.takeLast(2).map { it.effect })
        assertNull(rows.last().tool)
    }

    @Test
    fun eachChoiceHasItsOwnWords() {
        assertEquals(R.string.rule_ask, ruleChoiceRes(null))
        assertEquals(R.string.rule_allow, ruleChoiceRes(ProjectRuleEffect.ALLOW))
        assertEquals(R.string.rule_block, ruleChoiceRes(ProjectRuleEffect.BLOCK))
    }

    @Test
    fun rulesNotKnownYetShowNoChoiceForAnyTool() {
        val rows = ruleRows(null)
        assertEquals(RULE_TOOLS.map { it.key }, rows.map { it.key })
        assertTrue(rows.all { it.effect == null && it.tool != null })
    }

    /** A rule store whose writes can fail or be refused; a failed or refused write never touches [stored]. */
    private class Store(initial: ProjectRuleEffect? = ProjectRuleEffect.ALLOW) : ProjectRulePort {
        val stored = mutableMapOf<String, ProjectRuleEffect>().also { map -> initial?.let { map["shell"] = it } }
        var failSet = false
        var refuseSet = false
        var failRemove = false

        override suspend fun rule(projectId: String, ruleKey: String): ProjectToolRule? =
            stored[ruleKey]?.let { ProjectToolRule(projectId, ruleKey, it, 1L) }

        override fun observeRules(projectId: String): Flow<List<ProjectToolRule>> = flowOf(emptyList())

        override suspend fun setRule(projectId: String, ruleKey: String, effect: ProjectRuleEffect): Boolean {
            if (failSet) throw IOException("disk")
            if (refuseSet) return false
            stored[ruleKey] = effect
            return true
        }

        override suspend fun removeRule(projectId: String, ruleKey: String) {
            if (failRemove) throw IOException("disk")
            stored.remove(ruleKey)
        }
    }

    @Test
    fun aSavedChoiceIsStoredAndReportsSuccess() = runTest {
        val store = Store()
        assertTrue(storeProjectRule(store, "p", "shell", ProjectRuleEffect.BLOCK))
        assertEquals(ProjectRuleEffect.BLOCK, store.stored["shell"])
        assertTrue(storeProjectRule(store, "p", "shell", null))
        assertNull(store.stored["shell"])
    }

    @Test
    fun aFailedSaveReportsFailureAndLeavesTheStoredRule() = runTest {
        val store = Store().also { it.failSet = true }
        assertFalse(storeProjectRule(store, "p", "shell", ProjectRuleEffect.BLOCK))
        assertEquals(mapOf("shell" to ProjectRuleEffect.ALLOW), store.stored)
    }

    @Test
    fun aRefusedSaveReportsFailureAndLeavesTheStoredRule() = runTest {
        val store = Store().also { it.refuseSet = true }
        assertFalse(storeProjectRule(store, "p", "shell", ProjectRuleEffect.BLOCK))
        assertEquals(mapOf("shell" to ProjectRuleEffect.ALLOW), store.stored)
    }

    @Test
    fun aFailedRemovalReportsFailureAndLeavesTheStoredRule() = runTest {
        val store = Store().also { it.failRemove = true }
        assertFalse(storeProjectRule(store, "p", "shell", null))
        assertEquals(mapOf("shell" to ProjectRuleEffect.ALLOW), store.stored)
    }

    @Test
    fun aGoalProposalCanOnlyAskOrBeBlockedBecauseItsCardAlwaysShows() {
        assertEquals(listOf(null, ProjectRuleEffect.BLOCK), ruleChoices(canAllow = false))
        assertEquals(listOf(null, ProjectRuleEffect.ALLOW, ProjectRuleEffect.BLOCK), ruleChoices(canAllow = true))
        assertEquals(false, RULE_TOOLS.single { it.key == "goal_propose" }.canAllow)
        assertTrue(RULE_TOOLS.filter { it.key != "goal_propose" }.all { it.canAllow })
    }
}
