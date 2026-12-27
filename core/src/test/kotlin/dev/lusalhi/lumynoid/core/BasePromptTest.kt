package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BasePromptTest {
    private val project = BasePrompt.Setting(Origin.User, WorkspaceScope.Project("ws", "project"))
    private val plain = BasePrompt.Setting(Origin.User, WorkspaceScope.ChatScratch("chat"))
    private val scheduled = BasePrompt.Setting(Origin.Scheduled("s"), WorkspaceScope.ChatScratch("chat"))
    private val names = listOf("shell_exec", "shell_read_file", "web_search")

    private fun tools(vararg names: String) = names.map { ToolDefinition(it, "d", JsonObject(emptyMap())) }

    @Test
    fun namesTheToolsOfTheRequestAndNoOthers() {
        val text = BasePrompt.render(names, project)
        assertTrue(text.endsWith("Tools in this task: shell_exec, shell_read_file, web_search. There are no others."), text)
    }

    @Test
    fun theListInThePromptIsTheListTheRequestSends() {
        val events = listOf(TaskEvent.UserMessage("u", "t", 1L, Origin.User, "hi"))
        val request = ContextAssembler.capture(events, "t", origin = Origin.User, scope = WorkspaceScope.Project("ws"))
            .copy(tools = tools("shell_exec", "shell_read_file", "web_search"))
        val fitted = assertNotNull(request.fit())
        val listed = fitted.messages.first().content.substringAfter("Tools in this task: ").substringBefore(". There are no others.")
        assertEquals(fitted.tools.map { it.name }, listed.split(", "))
    }

    @Test
    fun aReplyWithoutToolsSaysSoAndMentionsNoCapability() {
        for (setting in listOf(project, plain, scheduled)) {
            val text = BasePrompt.render(emptyList(), setting)
            assertTrue(text.endsWith("No tools are available for this reply."), text)
            assertFalse("Tools in this task" in text)
            assertFalse("workspace" in text, text)
            assertFalse("/workspace" in text)
            assertFalse("approval" in text)
        }
    }

    @Test
    fun theWorkspaceIsMentionedOnlyWithItsTools() {
        assertTrue("This chat belongs to a project. Its workspace is shared by all chats of the project." in BasePrompt.render(names, project))
        assertTrue("This chat has its own workspace, which other chats cannot see." in BasePrompt.render(names, plain))
        val webOnly = BasePrompt.render(listOf("web_search"), project)
        assertFalse("workspace" in webOnly, webOnly)
        assertTrue("Commands see the workspace at /workspace." in BasePrompt.render(names, project))
        val withoutShellExec = BasePrompt.render(listOf("shell_read_file", "web_search"), project)
        assertFalse("/workspace" in withoutShellExec, withoutShellExec)
        assertTrue("workspace is shared" in withoutShellExec)
    }

    @Test
    fun aScheduledRunIsToldNobodyIsWatching() {
        val text = BasePrompt.render(listOf("shell_read_file", "web_search"), scheduled)
        assertTrue("This is a scheduled run and the user is not watching. Do not ask questions." in text)
        assertFalse("This is a scheduled run" in BasePrompt.render(names, project))
        assertFalse("This is a scheduled run" in BasePrompt.render(names, plain))
    }

    @Test
    fun aRunThatCanReportIsToldToCompareWithItsLastResultAndWhenToStaySilent() {
        val text = BasePrompt.render(listOf("schedule_report", "web_search"), scheduled)
        assertTrue("compare what you found with the last result of this task in this chat and call schedule_report once" in text, text)
        assertTrue("when you are not sure, use changed" in text)
        assertFalse("schedule_report" in BasePrompt.render(listOf("web_search"), scheduled))
    }

    @Test
    fun holdsNoDateAndIsTheSameEveryTimeAndShort() {
        val first = BasePrompt.render(names, project)
        assertEquals(first, BasePrompt.render(names, project))
        assertFalse(Regex("\\d{4}").containsMatchIn(first), first)
        // About 450 tokens plus names: a quarter of a token per character is a generous bound.
        assertTrue(first.length / 4 <= 520, "${first.length} characters")
    }

    @Test
    fun theSentTimeComesFromTheStoredMessageAndOldOrInvalidZonesAddNothing() {
        // 2026-12-12 07:05 UTC is 14:05 in Jakarta.
        val at = java.time.Instant.parse("2026-12-12T07:05:00Z").toEpochMilli()
        fun user(zone: String?) = TaskEvent.UserMessage("u", "t", at, Origin.User, "hello", zone)
        assertEquals("\n[Sent Sat 2026-12-12 14:05, Asia/Jakarta]", SentLine.of(user("Asia/Jakarta")))
        assertEquals("\n[Sent Sat 2026-12-12 07:05, UTC]", SentLine.of(user("UTC")))
        assertEquals("", SentLine.of(user(null)))
        assertEquals("", SentLine.of(user("Not/AZone")))
        assertEquals("", SentLine.of(user("")))
    }

    @Test
    fun theSameMessageReadsTheSameAsTheCurrentTaskAndAsHistory() {
        val at = java.time.Instant.parse("2026-12-12T07:05:00Z").toEpochMilli()
        val first = TaskEvent.UserMessage("u1", "t1", at, Origin.User, "hello", "Asia/Jakarta")
        val events = listOf(first, TaskEvent.AssistantMessage("a1", "t1", at, "hi"), TaskEvent.UserMessage("u2", "t2", at + 1, Origin.User, "again"))
        val asCurrent = assertNotNull(ContextAssembler.capture(events.take(1), "t1").fit()).messages.last()
        val asHistory = assertNotNull(ContextAssembler.capture(events, "t2").fit()).messages[1]
        assertEquals(asCurrent, asHistory)
        assertEquals("hello\n[Sent Sat 2026-12-12 14:05, Asia/Jakarta]", asHistory.content)
        assertNull(assertNotNull(ContextAssembler.capture(events, "t2").fit()).messages.last().reasoning)
    }

    @Test
    fun theOrderIsPromptThenInstructionsThenSkillIndexThenHistoryThenTheTaskThenTheNotice() {
        val events = listOf(
            TaskEvent.UserMessage("u1", "t1", 1L, Origin.User, "one"), TaskEvent.AssistantMessage("a1", "t1", 2L, "A1"),
            TaskEvent.UserMessage("u2", "t2", 3L, Origin.User, "two"),
        )
        val document = "---\nname: s\ndescription: A skill.\nmetadata:\n  version: 1\n---\nBody.\n"
        val artifact = SkillArtifact.fromFolder(SkillFolder.of(listOf(SkillFile.of("SKILL.md", document.encodeToByteArray()))))
        val skill = InstalledSkill(artifact.id, artifact.description, artifact.version, artifact.manifest, null, null, null)
        val notice = LlmMessage(Role.USER, "[Message from the app, not from the user] notice")
        val request = ContextAssembler.capture(events, "t2", "project rules", listOf(skill)).copy(instruction = notice)
        val messages = assertNotNull(request.fit()).messages
        assertEquals(listOf(Role.SYSTEM, Role.SYSTEM, Role.SYSTEM, Role.USER, Role.ASSISTANT, Role.USER, Role.USER), messages.map { it.role })
        assertTrue(messages[0].content.startsWith("You are Lumy"))
        assertEquals("project rules", messages[1].content)
        assertTrue(messages[2].content.startsWith("Installed skills."))
        assertEquals(listOf("one", "A1", "two"), messages.subList(3, 6).map { it.content })
        assertEquals(notice, messages.last())
    }

    @Test
    fun connectorsAreMentionedOnlyWhenTheUserConnectedOne() {
        val with = BasePrompt.render(listOf(CONNECTOR_CALL, CONNECTOR_TOOLS), plain)
        assertTrue("look up its tools with connector_tools, then use them with connector_call" in with, with)
        assertFalse("connector" in BasePrompt.render(names, plain))
    }
}
