package dev.lusalhi.lumynoid.scheduler

import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ScheduleCreateResult
import dev.lusalhi.lumynoid.core.ScheduleDayOfWeek
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.ScheduledTaskStore
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleToolsTest {

    private class FakeStore : ScheduledTaskStore {
        val rows = MutableStateFlow<Map<String, ScheduledTask>>(emptyMap())

        override suspend fun insert(task: ScheduledTask) {
            rows.value = rows.value + (task.id to task)
        }

        override suspend fun get(id: String): ScheduledTask? = rows.value[id]

        override suspend fun listEnabled(): List<ScheduledTask> =
            rows.value.values.filter { it.enabled }.sortedBy { it.createdAt }

        override suspend fun listForProject(projectId: String): List<ScheduledTask> =
            rows.value.values.filter { it.projectId == projectId }.sortedBy { it.createdAt }

        override fun observeAll(): Flow<List<ScheduledTask>> =
            rows.map { map -> map.values.sortedBy { it.createdAt } }

        override suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(enabled = enabled, nextFireAtMillis = nextFireAtMillis))
            return true
        }

        override suspend fun updateSchedule(id: String, schedule: TaskSchedule, nextFireAtMillis: Long?): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(schedule = schedule, nextFireAtMillis = nextFireAtMillis))
            return true
        }

        override suspend fun updateDetails(
            id: String,
            prompt: String,
            schedule: TaskSchedule,
            enabled: Boolean,
            nextFireAtMillis: Long?,
            allowShell: Boolean,
        ): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (
                id to existing.copy(
                    prompt = prompt,
                    schedule = schedule,
                    enabled = enabled,
                    nextFireAtMillis = nextFireAtMillis,
                    allowShell = allowShell,
                )
            )
            return true
        }

        override suspend fun updateAllowShell(id: String, allowShell: Boolean): Boolean {
            val existing = rows.value[id] ?: return false
            rows.value = rows.value + (id to existing.copy(allowShell = allowShell))
            return true
        }

        override suspend fun delete(id: String): Boolean {
            if (id !in rows.value) return false
            rows.value = rows.value - id
            return true
        }
    }

    private class FakeConversations(
        private val projectWorkspaces: Map<String, String> = mapOf(
            "proj-a" to "ws-a",
            "proj-b" to "ws-b",
        ),
    ) : ConversationPort {
        val conversations = linkedMapOf<String, Conversation>()
        private var seq = 1

        override suspend fun create(firstMessage: String, projectId: String?, pickedModel: ModelRef?): Conversation {
            if (projectId != null && projectId !in projectWorkspaces) error("Project unavailable")
            val conversation = Conversation("conv-${seq++}", ConversationTitle.from(firstMessage), 100L, 100L, projectId, pickedModel)
            conversations[conversation.id] = conversation
            return conversation
        }

        override suspend fun setPickedModel(id: String, model: ModelRef?): Boolean {
            val existing = conversations[id] ?: return false
            conversations[id] = existing.copy(pickedModel = model)
            return true
        }

        override suspend fun pickedModel(id: String): ModelRef? = conversations[id]?.pickedModel

        override suspend fun workspace(id: String): ConversationWorkspace? {
            val conv = conversations[id] ?: return null
            val projectId = conv.projectId ?: return ConversationWorkspace.Plain
            val workspaceId = projectWorkspaces[projectId] ?: return null
            return ConversationWorkspace.Project(workspaceId, projectId)
        }

        override suspend fun latest(): Conversation? = conversations.values.lastOrNull()
        override fun observeAll(): Flow<List<Conversation>> = MutableStateFlow(conversations.values.toList())
        override suspend fun rename(id: String, title: String): Boolean = true
        override suspend fun delete(id: String): Boolean = conversations.remove(id) != null
    }

    private class FakeAlarms(var allowed: Boolean = true) : AlarmScheduler {
        val armed = mutableListOf<Pair<String, Long>>()
        val cancelled = mutableListOf<String>()

        override fun canScheduleExactAlarms(): Boolean = allowed

        override fun scheduleExact(scheduleId: String, triggerAtMillis: Long) {
            if (!allowed) throw SecurityException("Exact alarm denied")
            armed += scheduleId to triggerAtMillis
        }

        override fun cancel(scheduleId: String) {
            cancelled += scheduleId
        }
    }

    private class MemoryEvents : EventRepository {
        private val flows = linkedMapOf<String, MutableStateFlow<List<TaskEvent>>>()
        private val runKeys = mutableSetOf<String>()

        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean {
            val key = request.runKey
            if (key != null && !runKeys.add(key)) return false
            flows.getOrPut(request.conversationId) { MutableStateFlow(emptyList()) }
            return true
        }

        override suspend fun append(conversationId: String, event: TaskEvent) {
            val flow = flows.getOrPut(conversationId) { MutableStateFlow(emptyList()) }
            flow.value = flow.value + event
        }

        override fun observe(conversationId: String): Flow<List<TaskEvent>> =
            flows.getOrPut(conversationId) { MutableStateFlow(emptyList()) }

        override suspend fun history(conversationId: String): List<TaskEvent> =
            flows[conversationId]?.value.orEmpty()

        override suspend fun unfinishedTasks(): List<UnfinishedTask> = emptyList()
    }

    private class FakeWorkspaceTool : Tool {
        override val name = "shell_read_file"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description = "Read a file"
        override val inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
            })
            put("required", JsonArray(listOf(JsonPrimitive("path"))))
            put("additionalProperties", false)
        }
        val contexts = mutableListOf<ToolContext>()

        override fun assess(args: JsonObject) = RiskAssessment.READ_ONLY
        override fun describe(args: JsonObject) = UiText(name)
        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            contexts += context
            return ToolOutcome("file-content", succeeded = true)
        }
    }

    private class ScriptedLlm(private val turns: ArrayDeque<List<LlmChunk>>) : LlmPort {
        val requests = mutableListOf<LlmRequest>()

        override fun stream(request: LlmRequest): Flow<LlmChunk> {
            requests += request
            val chunks = turns.removeFirst()
            return flow {
                for (chunk in chunks) emit(chunk)
            }
        }
    }

    private fun toolCallTurn(name: String, args: JsonObject, index: Int = 0): List<LlmChunk> = listOf(
        LlmChunk.ToolCallDelta(index, nameFragment = name, argumentsFragment = args.toString()),
        LlmChunk.Done(),
    )

    private fun textTurn(text: String): List<LlmChunk> = listOf(
        LlmChunk.TextDelta(text),
        LlmChunk.Done(),
    )

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: String = "UTC"): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of(zone)).toInstant().toEpochMilli()

    @Test
    fun projectACreateRequiresPersistentApprovalDeclineSavesNothingAndProducesTextAlternative() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val targetMillis = millis(2026, 12, 2, 9, 30, "UTC")
        val fullPrompt = "Review the entire Project A changelog,\nsummarize blockers, and list next steps without omitting anything."
        val createArgs = buildJsonObject {
            put("prompt", fullPrompt)
            put("kind", "once")
            put("allow_shell", true)
            put("trigger_at_millis", targetMillis)
            put("zone_id", "Asia/Jakarta")
        }

        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    toolCallTurn("schedule_create", createArgs),
                    textTurn("No problem — I did not save the schedule. You can set it up anytime on the Schedules screen."),
                ),
            ),
        )
        var mgrRef: ScheduleManager? = null
        var seq = 1
        val provider = lazy { ScheduleToolProvider(checkNotNull(mgrRef)) { ZoneId.of("UTC") } }
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            clock = Clock { now },
            ids = IdGenerator { "ev-${seq++}" },
            tools = ToolRegistry(listOf(ToolProvider { provider.value.tools(it) })),
            resolveWorkspace = conversations::workspace,
        )
        mgrRef = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { req, key -> runner.submit(req, key) },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )

        val projectAChat = conversations.create("Project A chat", projectId = "proj-a")
        val taskId = runner.submit(TaskRequest(Origin.User, projectAChat.id, "Schedule a changelog review"))

        val pending = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        val approval = pending.event.approval
        assertEquals(RiskAssessment.PERSISTENT, approval.risk)
        assertEquals(ScheduleToolProvider.CARD_CREATE, approval.call.description.key)
        assertEquals(JsonPrimitive(fullPrompt), approval.call.description.args["prompt"])
        assertEquals(JsonPrimitive("once"), approval.call.description.args["kind"])
        assertEquals(JsonPrimitive(targetMillis), approval.call.description.args["triggerAtMillis"])
        assertEquals(JsonPrimitive("Asia/Jakarta"), approval.call.description.args["zoneId"])
        assertEquals(JsonPrimitive(true), approval.call.description.args["allowShell"])
        assertTrue(store.rows.value.isEmpty())
        assertTrue(alarms.armed.isEmpty())

        assertTrue(runner.resolve(approval.id, ApprovalDecision.DENY))
        runner.pendingConversations.first { it != null && it.isEmpty() }

        // Decline saves nothing and produces one text-only alternative reply (Story 2.13).
        assertTrue(store.rows.value.isEmpty())
        assertTrue(alarms.armed.isEmpty())
        assertEquals(1, conversations.conversations.size) // Only the original Project A chat exists.
        assertEquals(2, llm.requests.size)
        assertTrue(llm.requests[1].tools.isEmpty())
        assertTrue(llm.requests[1].requireCompleteText)

        val history = events.history(projectAChat.id).filter { it.taskId == taskId }
        assertTrue(history.any { it is TaskEvent.ApprovalResolved && it.decision == ApprovalResolution.DENIED })
        assertTrue(history.none { it is TaskEvent.ToolResult })
        val assistant = history.filterIsInstance<TaskEvent.AssistantMessage>().single()
        assertTrue(assistant.text.contains("did not save"))
        assertTrue(history.last() is TaskEvent.TaskFinished)
    }

    @Test
    fun projectACreateApproveSavesUnderProjectAStaysStableAcrossClockAndZoneShiftAndScheduledRunResolvesWorkspace() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val workspaceTool = FakeWorkspaceTool()
        var currentTime = millis(2026, 12, 1, 8, 0, "UTC")
        var currentZone = ZoneId.of("Asia/Jakarta")
        val createArgs = buildJsonObject {
            put("prompt", "Check Project A status daily")
            put("kind", "daily")
            put("allow_shell", false)
            put("hour", 9)
            put("minute", 15)
        }

        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    toolCallTurn("schedule_create", createArgs),
                    textTurn("Your daily schedule is saved."),
                    // Scheduled run reads a workspace file and answers.
                    toolCallTurn("shell_read_file", buildJsonObject { put("path", "notes.txt") }),
                    textTurn("Checked notes.txt in Project A."),
                ),
            ),
        )
        var mgrRef: ScheduleManager? = null
        var seq = 1
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            clock = Clock { currentTime },
            ids = IdGenerator { "id-${seq++}" },
            tools = ToolRegistry(
                listOf(
                    ToolProvider { listOf(workspaceTool) },
                    ToolProvider { ScheduleToolProvider(checkNotNull(mgrRef)) { currentZone }.tools(it) },
                ),
            ),
            resolveWorkspace = conversations::workspace,
        )
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { req, key -> runner.submit(req, key) },
            clock = Clock { currentTime },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { currentZone },
        )
        mgrRef = manager

        val projectAChat = conversations.create("Project A chat", projectId = "proj-a")
        runner.submit(TaskRequest(Origin.User, projectAChat.id, "Create daily schedule"))

        val pending = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        assertEquals(RiskAssessment.PERSISTENT, pending.event.approval.risk)
        // Because zone_id was omitted, describe() does not bake in systemZone(), staying pure.
        assertNull(pending.event.approval.call.description.args["zoneId"])

        // Advance time and shift system timezone while awaiting approval; approval must not drift.
        currentTime += 60_000L
        currentZone = ZoneId.of("Asia/Tokyo")
        assertTrue(runner.resolve(pending.event.approval.id, ApprovalDecision.APPROVE))
        runner.pendingConversations.first { it != null && it.isEmpty() }

        val saved = store.rows.value.values.single()
        assertEquals("proj-a", saved.projectId)
        assertEquals("Check Project A status daily", saved.prompt)
        assertEquals(TaskSchedule.Daily(9, 15, "Asia/Tokyo"), saved.schedule)
        val resultChat = assertNotNull(conversations.conversations[saved.conversationId])
        assertEquals("proj-a", resultChat.projectId)
        assertEquals(1, alarms.armed.size)

        // Now fire the created schedule: its run resolves Project A's workspace and hides schedule_* tools.
        val fireAt = assertNotNull(saved.nextFireAtMillis)
        val scheduledTaskId = manager.onAlarmFired(saved.id, fireAt)
        assertNotNull(scheduledTaskId)
        runner.pendingConversations.first { it != null && it.isEmpty() }

        val scheduledLlmRequest = llm.requests[2]
        val scheduledToolNames = scheduledLlmRequest.tools.map { it.name }.toSet()
        assertTrue("shell_read_file" in scheduledToolNames)
        assertEquals(setOf("schedule_report"), scheduledToolNames.filter { it.startsWith("schedule_") }.toSet())
        assertEquals(
            ToolContext(scheduledTaskId, saved.conversationId, WorkspaceScope.Project("ws-a", "proj-a")),
            workspaceTool.contexts.single(),
        )
    }

    @Test
    fun scopingIsolatesPlainProjectAAndProjectBForListUpdateAndDeleteWithoutExistenceLeaks() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "task" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        val plainTask = assertIs<ScheduleCreateResult.Created>(
            manager.create("Plain task", TaskSchedule.Daily(8, 0, "UTC"), projectId = null),
        ).task
        val projectATask = assertIs<ScheduleCreateResult.Created>(
            manager.create("Project A task", TaskSchedule.Daily(9, 0, "UTC"), projectId = "proj-a"),
        ).task
        val projectBTask = assertIs<ScheduleCreateResult.Created>(
            manager.create("Project B task", TaskSchedule.Daily(10, 0, "UTC"), projectId = "proj-b"),
        ).task

        val plainCtx = ToolContext("t1", "c-plain", WorkspaceScope.ChatScratch("c-plain"))
        val projACtx = ToolContext("t2", "c-a", WorkspaceScope.Project("ws-a", "proj-a"))
        val provider = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
        val toolsByName = provider.tools(ToolTask(plainCtx, TaskRequest(Origin.User, plainCtx.conversationId, "")))
            .associateBy { it.name }
        val listTool = toolsByName.getValue("schedule_list")
        val updateTool = toolsByName.getValue("schedule_update")
        val deleteTool = toolsByName.getValue("schedule_delete")

        // schedule_list returns strictly the caller's scope.
        val plainList = listTool.execute(JsonObject(emptyMap()), plainCtx)
        assertEquals(true, plainList.succeeded)
        val plainIds = Json.parseToJsonElement(plainList.output).jsonObject["schedules"]!!.jsonArray
            .map { it.jsonObject["schedule_id"]!!.jsonPrimitive.content }
        assertEquals(listOf(plainTask.id), plainIds)

        val projAList = listTool.execute(JsonObject(emptyMap()), projACtx)
        assertEquals(true, projAList.succeeded)
        val projAIds = Json.parseToJsonElement(projAList.output).jsonObject["schedules"]!!.jsonArray
            .map { it.jsonObject["schedule_id"]!!.jsonPrimitive.content }
        assertEquals(listOf(projectATask.id), projAIds)

        // Cross-scope update returns the exact same not-found message as a missing schedule ID.
        fun updateArgs(id: String, enabled: Boolean? = null) = buildJsonObject {
            put("schedule_id", id)
            put("prompt", "Updated prompt")
            put("kind", "weekly")
            put("allow_shell", false)
            put("hour", 14)
            put("minute", 45)
            put("days", JsonArray(listOf(JsonPrimitive("monday"), JsonPrimitive("wednesday"))))
            if (enabled != null) put("enabled", enabled)
        }
        val missingUpdate = updateTool.execute(updateArgs("does-not-exist"), projACtx)
        val crossProjBUpdate = updateTool.execute(updateArgs(projectBTask.id), projACtx)
        val crossPlainUpdate = updateTool.execute(updateArgs(plainTask.id), projACtx)
        val plainCrossProjAUpdate = updateTool.execute(updateArgs(projectATask.id), plainCtx)
        assertEquals(false, missingUpdate.succeeded)
        assertEquals(missingUpdate.output, crossProjBUpdate.output)
        assertEquals(missingUpdate.output, crossPlainUpdate.output)
        assertEquals(missingUpdate.output, plainCrossProjAUpdate.output)
        assertEquals(projectBTask, store.get(projectBTask.id))
        assertEquals(plainTask, store.get(plainTask.id))

        // In-scope update succeeds, preserves projectId, and honors optional enabled flag.
        val validUpdate = updateTool.execute(updateArgs(projectATask.id, enabled = false), projACtx)
        assertEquals(true, validUpdate.succeeded)
        val updatedA = assertNotNull(store.get(projectATask.id))
        assertEquals("Updated prompt", updatedA.prompt)
        assertEquals("proj-a", updatedA.projectId)
        assertEquals(
            TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.MONDAY, ScheduleDayOfWeek.WEDNESDAY), 14, 45, "UTC"),
            updatedA.schedule,
        )
        assertFalse(updatedA.enabled)
        assertNull(updatedA.nextFireAtMillis)

        // Cross-scope delete returns the exact same not-found message as a missing schedule ID.
        fun deleteArgs(id: String) = buildJsonObject { put("schedule_id", id) }
        val missingDelete = deleteTool.execute(deleteArgs("does-not-exist"), projACtx)
        val crossProjBDelete = deleteTool.execute(deleteArgs(projectBTask.id), projACtx)
        val crossPlainDelete = deleteTool.execute(deleteArgs(plainTask.id), projACtx)
        val plainCrossProjADelete = deleteTool.execute(deleteArgs(projectATask.id), plainCtx)
        assertEquals(false, missingDelete.succeeded)
        assertEquals(missingDelete.output, crossProjBDelete.output)
        assertEquals(missingDelete.output, crossPlainDelete.output)
        assertEquals(missingDelete.output, plainCrossProjADelete.output)
        assertNotNull(store.get(projectBTask.id))
        assertNotNull(store.get(plainTask.id))

        // In-scope delete removes only Project A's schedule.
        val validDelete = deleteTool.execute(deleteArgs(projectATask.id), projACtx)
        assertEquals(true, validDelete.succeeded)
        assertNull(store.get(projectATask.id))
        assertNotNull(store.get(projectBTask.id))
        assertNotNull(store.get(plainTask.id))
    }

    @Test
    fun updateRequiresPersistentApprovalAndDeleteRequiresDestructiveApprovalOnlyExecutingAfterApprove() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    // Turn 1: update -> approve -> final reply
                    toolCallTurn(
                        "schedule_update",
                        buildJsonObject {
                            put("schedule_id", "sched-1")
                            put("prompt", "Full updated weekly prompt")
                            put("kind", "weekly")
                            put("allow_shell", false)
                            put("hour", 16)
                            put("minute", 5)
                            put("days", JsonArray(listOf(JsonPrimitive("friday"), JsonPrimitive("monday"))))
                        },
                    ),
                    textTurn("Updated."),
                    // Turn 2: delete -> decline -> text alternative
                    toolCallTurn("schedule_delete", buildJsonObject { put("schedule_id", "sched-1") }),
                    textTurn("Kept your schedule."),
                    // Turn 3: delete -> approve -> final reply
                    toolCallTurn("schedule_delete", buildJsonObject { put("schedule_id", "sched-1") }),
                    textTurn("Deleted."),
                ),
            ),
        )
        var mgrRef: ScheduleManager? = null
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            clock = Clock { now },
            ids = IdGenerator { "ev-${seq++}" },
            tools = ToolRegistry(listOf(ToolProvider { ScheduleToolProvider(checkNotNull(mgrRef)) { ZoneId.of("UTC") }.tools(it) })),
            resolveWorkspace = conversations::workspace,
        )
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { req, key -> runner.submit(req, key) },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        mgrRef = manager

        val created = assertIs<ScheduleCreateResult.Created>(
            manager.create("Initial prompt", TaskSchedule.Daily(8, 0, "UTC"), projectId = "proj-a"),
        ).task
        assertEquals("sched-1", created.id)
        val chat = conversations.create("Manage schedules", projectId = "proj-a")

        // 1. schedule_update requires PERSISTENT approval and preserves projectId.
        runner.submit(TaskRequest(Origin.User, chat.id, "Update it"))
        val updatePending = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        assertEquals(RiskAssessment.PERSISTENT, updatePending.event.approval.risk)
        assertEquals(ScheduleToolProvider.CARD_UPDATE, updatePending.event.approval.call.description.key)
        assertEquals(JsonPrimitive("Full updated weekly prompt"), updatePending.event.approval.call.description.args["prompt"])
        assertEquals(JsonPrimitive("monday,friday"), updatePending.event.approval.call.description.args["days"])
        assertEquals("Initial prompt", store.get(created.id)!!.prompt) // Not mutated before approval.

        assertTrue(runner.resolve(updatePending.event.approval.id, ApprovalDecision.APPROVE))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        assertEquals("Full updated weekly prompt", store.get(created.id)!!.prompt)
        assertEquals("proj-a", store.get(created.id)!!.projectId)

        // 2. schedule_delete requires DESTRUCTIVE approval; declining leaves schedule intact.
        runner.submit(TaskRequest(Origin.User, chat.id, "Delete it"))
        val deletePending1 = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        assertEquals(RiskAssessment.DESTRUCTIVE, deletePending1.event.approval.risk)
        assertEquals(ScheduleToolProvider.CARD_DELETE, deletePending1.event.approval.call.description.key)
        assertEquals(JsonPrimitive(created.id), deletePending1.event.approval.call.description.args["scheduleId"])
        assertNotNull(store.get(created.id))

        assertTrue(runner.resolve(deletePending1.event.approval.id, ApprovalDecision.DENY))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        assertNotNull(store.get(created.id))

        // 3. Approving schedule_delete removes the schedule.
        runner.submit(TaskRequest(Origin.User, chat.id, "Delete it for real"))
        val deletePending2 = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
        assertEquals(RiskAssessment.DESTRUCTIVE, deletePending2.event.approval.risk)
        assertTrue(runner.resolve(deletePending2.event.approval.id, ApprovalDecision.APPROVE))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        assertNull(store.get(created.id))
    }

    @Test
    fun invalidArgsAssessAsDeniedAndBlockBatchWithoutExecutingAndPastOnceFailsInExecute() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        val provider = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
        val context = ToolContext("t1", "c-plain", WorkspaceScope.ChatScratch("c-plain"))
        val tools = provider.tools(ToolTask(context, TaskRequest(Origin.User, context.conversationId, "")))
            .associateBy { it.name }
        val create = tools.getValue("schedule_create")
        val list = tools.getValue("schedule_list")
        val update = tools.getValue("schedule_update")
        val delete = tools.getValue("schedule_delete")

        val invalidCreateArgs = listOf(
            buildJsonObject { put("prompt", "   "); put("kind", "daily"); put("allow_shell", false); put("hour", 9); put("minute", 0) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "hourly"); put("allow_shell", false); put("hour", 9); put("minute", 0) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "daily"); put("allow_shell", false); put("hour", 24); put("minute", 0) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "daily"); put("allow_shell", false); put("hour", 9); put("minute", 60) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "daily"); put("allow_shell", false); put("hour", "9"); put("minute", 0) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "weekly"); put("allow_shell", false); put("hour", 9); put("minute", 0); put("days", JsonArray(emptyList())) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "weekly"); put("allow_shell", false); put("hour", 9); put("minute", 0); put("days", JsonArray(listOf(JsonPrimitive("funday")))) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "once"); put("allow_shell", false); put("trigger_at_millis", 0L) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "once"); put("allow_shell", false); put("trigger_at_millis", "1800000000000") },
            buildJsonObject { put("prompt", "Ok"); put("kind", "once"); put("allow_shell", false); put("trigger_at_millis", 1800000000000.5) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "once"); put("allow_shell", false); put("trigger_at_millis", now + 60_000L); put("hour", 9) },
            buildJsonObject { put("prompt", "Ok"); put("kind", "daily"); put("allow_shell", false); put("hour", 9); put("minute", 0); put("zone_id", "Not/A_Zone") },
            buildJsonObject { put("prompt", "Ok"); put("kind", "daily"); put("allow_shell", false); put("hour", 9); put("minute", 0); put("project_id", "proj-b") },
        )
        for (bad in invalidCreateArgs) {
            assertEquals(RiskAssessment.DENIED, create.assess(bad), "Expected DENIED for $bad")
            create.describe(bad) // Must never throw on invalid args.
        }

        assertEquals(RiskAssessment.DENIED, list.assess(buildJsonObject { put("project_id", "proj-a") }))
        assertEquals(
            RiskAssessment.DENIED,
            update.assess(buildJsonObject { put("prompt", "No id"); put("kind", "daily"); put("allow_shell", false); put("hour", 9); put("minute", 0) }),
        )
        assertEquals(
            RiskAssessment.DENIED,
            update.assess(
                buildJsonObject {
                    put("schedule_id", "sched-1")
                    put("prompt", "Bad enabled")
                    put("kind", "daily")
                    put("allow_shell", false)
                    put("hour", 9)
                    put("minute", 0)
                    put("enabled", "true")
                },
            ),
        )
        assertEquals(
            RiskAssessment.DENIED,
            update.assess(
                buildJsonObject {
                    put("schedule_id", "sched-1")
                    put("prompt", "Extra project")
                    put("kind", "daily")
                    put("allow_shell", false)
                    put("hour", 9)
                    put("minute", 0)
                    put("project_id", "proj-b")
                },
            ),
        )
        assertEquals(RiskAssessment.DENIED, delete.assess(JsonObject(emptyMap())))
        assertEquals(RiskAssessment.DENIED, delete.assess(buildJsonObject { put("schedule_id", "  ") }))
        assertEquals(
            RiskAssessment.DENIED,
            delete.assess(buildJsonObject { put("schedule_id", "sched-1"); put("project_id", "proj-a") }),
        )

        // Past positive Once timestamp still assesses as PERSISTENT (pure, no clock read) and fails cleanly in execute.
        val pastOnceArgs = buildJsonObject {
            put("prompt", "Too late")
            put("kind", "once")
            put("allow_shell", false)
            put("trigger_at_millis", now - 60_000L)
            put("zone_id", "UTC")
        }
        assertEquals(RiskAssessment.PERSISTENT, create.assess(pastOnceArgs))
        val pastOutcome = create.execute(pastOnceArgs, ToolContext("t", "c", WorkspaceScope.ChatScratch("c")))
        assertEquals(false, pastOutcome.succeeded)
        assertTrue(store.rows.value.isEmpty())

        // A bad call comes back to the model as an error result; the valid call of the same reply still runs (AD-26).
        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    listOf(
                        LlmChunk.ToolCallDelta(0, nameFragment = "schedule_list", argumentsFragment = "{}"),
                        LlmChunk.ToolCallDelta(
                            1,
                            nameFragment = "schedule_create",
                            argumentsFragment = buildJsonObject {
                                put("prompt", "Injected")
                                put("kind", "daily")
                                put("allow_shell", false)
                                put("hour", 9)
                                put("minute", 0)
                                put("project_id", "proj-b")
                            }.toString(),
                        ),
                        LlmChunk.Done(),
                    ),
                    textTurn("done"),
                ),
            ),
        )
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            clock = Clock { now },
            tools = ToolRegistry(listOf(provider)),
            resolveWorkspace = conversations::workspace,
        )
        val chat = conversations.create("Plain chat", projectId = null)
        val taskId = runner.submit(TaskRequest(Origin.User, chat.id, "Bad batch"))
        runner.pendingConversations.first { it != null && it.isEmpty() }

        val history = events.history(chat.id).filter { it.taskId == taskId }
        val results = history.filterIsInstance<TaskEvent.ToolResult>()
        assertEquals(listOf(true, false), results.map { it.outcome.succeeded })
        assertTrue(store.rows.value.isEmpty())
        assertIs<TaskEvent.TaskFinished>(history.last())
    }

    @Test
    fun registryExposesScheduleToolsInPlainChatAndHidesThemInScheduledRuns() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val workspaceTool = FakeWorkspaceTool()
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "t" },
        )
        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    textTurn("plain user"),
                    textTurn("project user"),
                    textTurn("plain scheduled"),
                    textTurn("project scheduled"),
                ),
            ),
        )
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            tools = ToolRegistry(listOf(ToolProvider { listOf(workspaceTool) }, ScheduleToolProvider(manager))),
            resolveWorkspace = conversations::workspace,
        )
        val plainChat = conversations.create("Plain", projectId = null)
        val projectAChat = conversations.create("Project A", projectId = "proj-a")

        runner.submit(TaskRequest(Origin.User, plainChat.id, "hi"))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        runner.submit(TaskRequest(Origin.User, projectAChat.id, "hi"))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        runner.submit(TaskRequest(Origin.Scheduled("sched-plain"), plainChat.id, "run"))
        runner.pendingConversations.first { it != null && it.isEmpty() }
        runner.submit(TaskRequest(Origin.Scheduled("sched-a"), projectAChat.id, "run"))
        runner.pendingConversations.first { it != null && it.isEmpty() }

        val expectedScheduleTools = setOf("schedule_create", "schedule_list", "schedule_update", "schedule_delete")
        // Since 6.17 a plain chat works in its own scratch, so it gets the workspace tool like a project chat.
        assertEquals(expectedScheduleTools + "shell_read_file", llm.requests[0].tools.map { it.name }.toSet())
        assertEquals(expectedScheduleTools + "shell_read_file", llm.requests[1].tools.map { it.name }.toSet())
        assertEquals(setOf("schedule_report", "shell_read_file"), llm.requests[2].tools.map { it.name }.toSet())
        assertEquals(setOf("schedule_report", "shell_read_file"), llm.requests[3].tools.map { it.name }.toSet())
    }

    @Test
    fun approvalResumeFailsClosedIfProjectIdChangesWhileWaiting() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val events = MemoryEvents()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var activeWorkspace: ConversationWorkspace? = ConversationWorkspace.Project("ws-a", "proj-a")
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
        )
        val llm = ScriptedLlm(
            ArrayDeque(
                listOf(
                    toolCallTurn(
                        "schedule_create",
                        buildJsonObject {
                            put("prompt", "Should not save")
                            put("kind", "daily")
                            put("allow_shell", false)
                            put("hour", 9)
                            put("minute", 0)
                        },
                    ),
                ),
            ),
        )
        val runner = TaskRunner(
            llm = llm,
            events = events,
            scope = backgroundScope,
            clock = Clock { now },
            tools = ToolRegistry(listOf(ScheduleToolProvider(manager))),
            resolveWorkspace = { activeWorkspace },
        )
        val taskId = runner.submit(TaskRequest(Origin.User, "conv-a", "Create"))
        val pending = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()

        // Mutate verified projectId before user approves.
        activeWorkspace = ConversationWorkspace.Project("ws-a", "proj-b")
        assertTrue(runner.resolve(pending.event.approval.id, ApprovalDecision.APPROVE))
        runner.pendingConversations.first { it != null && it.isEmpty() }

        assertTrue(store.rows.value.isEmpty())
        val failed = events.history("conv-a").filter { it.taskId == taskId }.filterIsInstance<TaskEvent.TaskFailed>().single()
        assertEquals(FailureReason.TOOL_DENIED, failed.reason)
    }

    @Test
    fun updateEnabledScheduleWithEnabledFalseNeverArmsEvenWhenPermissionRevokedAndInvalidInputChangesNothing() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = true)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        val provider = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
        val ctx = ToolContext("t1", "c1", WorkspaceScope.ChatScratch("c1"))
        val updateTool = provider.tools(ToolTask(ctx, TaskRequest(Origin.User, ctx.conversationId, "")))
            .single { it.name == "schedule_update" }

        // 1. When exact alarm permission is allowed, disabling + updating arms zero new alarms.
        val first = assertIs<ScheduleCreateResult.Created>(
            manager.create("First prompt", TaskSchedule.Daily(9, 0, "UTC"), projectId = null),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()

        val disabledWhileAllowed = updateTool.execute(
            buildJsonObject {
                put("schedule_id", first.id)
                put("prompt", "Paused while allowed")
                put("kind", "daily")
                put("allow_shell", false)
                put("hour", 11)
                put("minute", 30)
                put("enabled", false)
            },
            ctx,
        )
        assertEquals(true, disabledWhileAllowed.succeeded)
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(first.id), alarms.cancelled)
        val storedFirst = assertNotNull(store.get(first.id))
        assertEquals("Paused while allowed", storedFirst.prompt)
        assertEquals(TaskSchedule.Daily(11, 30, "UTC"), storedFirst.schedule)
        assertFalse(storedFirst.enabled)
        assertNull(storedFirst.nextFireAtMillis)

        // 2. When exact alarm permission is revoked, updating an enabled schedule with enabled = false still succeeds.
        val second = assertIs<ScheduleCreateResult.Created>(
            manager.create("Second prompt", TaskSchedule.Daily(10, 0, "UTC"), projectId = null),
        ).task
        alarms.allowed = false
        alarms.armed.clear()
        alarms.cancelled.clear()

        val disabledWhileRevoked = updateTool.execute(
            buildJsonObject {
                put("schedule_id", second.id)
                put("prompt", "Paused while revoked")
                put("kind", "weekly")
                put("allow_shell", false)
                put("hour", 14)
                put("minute", 15)
                put("days", JsonArray(listOf(JsonPrimitive("tuesday"))))
                put("enabled", false)
            },
            ctx,
        )
        assertEquals(true, disabledWhileRevoked.succeeded)
        assertTrue(alarms.armed.isEmpty())
        assertEquals(listOf(second.id), alarms.cancelled)
        val storedSecond = assertNotNull(store.get(second.id))
        assertEquals("Paused while revoked", storedSecond.prompt)
        assertEquals(TaskSchedule.Weekly(setOf(ScheduleDayOfWeek.TUESDAY), 14, 15, "UTC"), storedSecond.schedule)
        assertFalse(storedSecond.enabled)
        assertNull(storedSecond.nextFireAtMillis)

        // 3. Invalid update (past Once timestamp) changes nothing: not the row, not the alarm.
        alarms.allowed = true
        val third = assertIs<ScheduleCreateResult.Created>(
            manager.create("Third prompt", TaskSchedule.Daily(12, 0, "UTC"), projectId = null),
        ).task
        alarms.armed.clear()
        alarms.cancelled.clear()
        val refused = updateTool.execute(
            buildJsonObject {
                put("schedule_id", third.id)
                put("prompt", "Invalid past once")
                put("kind", "once")
                put("allow_shell", false)
                put("trigger_at_millis", now - 60_000L)
                put("enabled", false)
            },
            ctx,
        )
        assertEquals(false, refused.succeeded)
        assertEquals(third, store.get(third.id))
        assertTrue(alarms.armed.isEmpty())
        assertTrue(alarms.cancelled.isEmpty())
    }

    @Test
    fun toolsSavePausedAndReportPausedFlagWhenExactAlarmPermissionIsDenied() = runTest {
        val store = FakeStore()
        val conversations = FakeConversations()
        val alarms = FakeAlarms(allowed = false)
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        val createdCallbacks = mutableListOf<Pair<ScheduledTask, Boolean>>()
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = conversations,
            alarms = alarms,
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
            onScheduleCreated = { task, paused -> createdCallbacks += task to paused },
        )
        val provider = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
        val ctx = ToolContext("t1", "c1", WorkspaceScope.ChatScratch("c1"))
        val tools = provider.tools(ToolTask(ctx, TaskRequest(Origin.User, ctx.conversationId, "")))
            .associateBy { it.name }
        val createTool = tools.getValue("schedule_create")
        val listTool = tools.getValue("schedule_list")
        val updateTool = tools.getValue("schedule_update")

        // 1. schedule_create saves paused instead of failing, fires onScheduleCreated, and marks JSON paused.
        val createdOutcome = createTool.execute(
            buildJsonObject {
                put("prompt", "Morning briefing")
                put("kind", "daily")
                put("allow_shell", false)
                put("hour", 9)
                put("minute", 0)
            },
            ctx,
        )
        assertEquals(true, createdOutcome.succeeded)
        val createdJson = Json.parseToJsonElement(createdOutcome.output).jsonObject
        val scheduleId = createdJson["schedule_id"]!!.jsonPrimitive.content
        assertEquals(JsonPrimitive(true), createdJson["enabled"])
        assertEquals(JsonPrimitive(true), createdJson["paused_for_exact_alarm_permission"])
        assertNull(createdJson["next_fire_at_millis"])
        assertTrue(alarms.armed.isEmpty())
        val stored = assertNotNull(store.get(scheduleId))
        assertTrue(stored.enabled)
        assertNull(stored.nextFireAtMillis)
        assertEquals(listOf(stored to true), createdCallbacks)

        // 2. schedule_list reports paused_for_exact_alarm_permission = true while paused.
        val listedPaused = listTool.execute(JsonObject(emptyMap()), ctx)
        assertEquals(true, listedPaused.succeeded)
        val listedItem = Json.parseToJsonElement(listedPaused.output).jsonObject["schedules"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), listedItem["paused_for_exact_alarm_permission"])

        // 3. Disable, then update with enabled = true while still denied -> saves paused (no pre-check failure).
        manager.setEnabled(scheduleId, false)
        assertFalse(store.get(scheduleId)!!.enabled)
        val reenabledOutcome = updateTool.execute(
            buildJsonObject {
                put("schedule_id", scheduleId)
                put("prompt", "Updated briefing")
                put("kind", "daily")
                put("allow_shell", false)
                put("hour", 10)
                put("minute", 30)
                put("enabled", true)
            },
            ctx,
        )
        assertEquals(true, reenabledOutcome.succeeded)
        val reenabledJson = Json.parseToJsonElement(reenabledOutcome.output).jsonObject
        assertEquals(JsonPrimitive(true), reenabledJson["enabled"])
        assertEquals(JsonPrimitive(true), reenabledJson["paused_for_exact_alarm_permission"])
        assertNull(reenabledJson["next_fire_at_millis"])
        assertTrue(alarms.armed.isEmpty())
        assertTrue(store.get(scheduleId)!!.enabled)
        assertNull(store.get(scheduleId)!!.nextFireAtMillis)

        // 4. Grant permission and rearmAll -> schedule arms and schedule_list no longer marks it paused.
        alarms.allowed = true
        manager.rearmAll(updateSystemZone = false)
        assertEquals(1, alarms.armed.size)
        val listedActive = listTool.execute(JsonObject(emptyMap()), ctx)
        val activeItem = Json.parseToJsonElement(listedActive.output).jsonObject["schedules"]!!.jsonArray.single().jsonObject
        assertNull(activeItem["paused_for_exact_alarm_permission"])
        assertNotNull(activeItem["next_fire_at_millis"])

        // 5. Revoking permission on an already-armed schedule makes schedule_list mark it paused and omit stale next_fire_at_millis.
        alarms.allowed = false
        val listedRevoked = listTool.execute(JsonObject(emptyMap()), ctx)
        assertEquals(true, listedRevoked.succeeded)
        val revokedItem = Json.parseToJsonElement(listedRevoked.output).jsonObject["schedules"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), revokedItem["paused_for_exact_alarm_permission"])
        assertNull(revokedItem["next_fire_at_millis"])
    }

    @Test
    fun aScheduleCreatedFromAPlainChatsScratchStaysWithoutAProject() = runTest {
        val store = FakeStore()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = FakeConversations(),
            alarms = FakeAlarms(allowed = true),
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        // Since 6.17 a plain chat's task carries its scratch scope; its project ID stays null.
        val ctx = ToolContext("t1", "c-plain", WorkspaceScope.ChatScratch("c-plain"))
        assertNull(ctx.projectId)
        val create = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
            .tools(ToolTask(ctx, TaskRequest(Origin.User, ctx.conversationId, "")))
            .single { it.name == "schedule_create" }
        val args = buildJsonObject {
            put("prompt", "Daily check")
            put("kind", "daily")
            put("allow_shell", false)
            put("hour", 9)
            put("minute", 0)
        }
        assertEquals(RiskAssessment.PERSISTENT, create.assess(args))
        assertEquals(true, create.execute(args, ctx).succeeded)
        assertNull(store.observeAll().first().single().projectId)
    }

    /** A real manager and its schedule tools for one plain chat. */
    private class ToolSetup(val store: FakeStore, val manager: ScheduleManager, val tools: Map<String, Tool>, val context: ToolContext)

    private fun toolSetup(): ToolSetup {
        val store = FakeStore()
        val now = millis(2026, 12, 1, 8, 0, "UTC")
        var seq = 1
        val manager = ScheduleManager(
            store = store,
            conversations = FakeConversations(),
            alarms = FakeAlarms(allowed = true),
            submitScheduled = { _, _ -> "t" },
            clock = Clock { now },
            ids = IdGenerator { "sched-${seq++}" },
            systemZone = { ZoneId.of("UTC") },
        )
        val context = ToolContext("t1", "c-plain", WorkspaceScope.ChatScratch("c-plain"))
        val tools = ScheduleToolProvider(manager) { ZoneId.of("UTC") }
            .tools(ToolTask(context, TaskRequest(Origin.User, context.conversationId, "")))
        return ToolSetup(store, manager, tools.associateBy { it.name }, context)
    }

    private fun dailyArgs(scheduleId: String? = null, allowShell: JsonElement?) = buildJsonObject {
        scheduleId?.let { put("schedule_id", it) }
        put("prompt", "Back up the notes")
        put("kind", "daily")
        put("hour", 9)
        put("minute", 0)
        allowShell?.let { put("allow_shell", it) }
    }

    @Test
    fun allowShellIsRequiredAsAJsonBooleanAndTheModelIsToldSoWhenItIsNot() = runTest {
        val setup = toolSetup()
        val existing = assertIs<ScheduleCreateResult.Created>(setup.manager.create("Old", TaskSchedule.Daily(8, 0, "UTC"))).task
        val bad = listOf(
            null, JsonNull, JsonPrimitive("true"), JsonPrimitive("false"), JsonPrimitive(1), JsonPrimitive(0),
            JsonArray(listOf(JsonPrimitive(true))), JsonObject(emptyMap()),
        )
        for ((name, id) in listOf("schedule_create" to null, "schedule_update" to existing.id)) {
            val tool = setup.tools.getValue(name)
            val required = tool.inputSchema.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            assertTrue("allow_shell" in required)
            assertEquals(
                JsonPrimitive("boolean"),
                tool.inputSchema.getValue("properties").jsonObject.getValue("allow_shell").jsonObject["type"],
            )
            for (value in bad) {
                val args = dailyArgs(id, value)
                assertEquals(RiskAssessment.DENIED, tool.assess(args), "$name $value")
                assertTrue("allow_shell is required" in assertNotNull(tool.deniedText(args)), "$name $value")
                assertNull(tool.describe(args).args[ScheduleToolProvider.UI_ALLOW_SHELL])
                assertEquals(false, tool.execute(args, setup.context).succeeded)
            }
            for (value in listOf(true, false)) {
                val args = dailyArgs(id, JsonPrimitive(value))
                assertEquals(RiskAssessment.PERSISTENT, tool.assess(args))
                assertNull(tool.deniedText(args))
                assertEquals(JsonPrimitive(value), tool.describe(args).args[ScheduleToolProvider.UI_ALLOW_SHELL])
            }
        }
        assertEquals(listOf(existing), setup.store.rows.value.values.toList())
    }

    @Test
    fun anApprovedCallStoresAllowShellAndTheListShowsIt() = runTest {
        val setup = toolSetup()
        suspend fun run(name: String, args: JsonObject) =
            Json.parseToJsonElement(setup.tools.getValue(name).execute(args, setup.context).also { assertEquals(true, it.succeeded) }.output).jsonObject

        val created = run("schedule_create", dailyArgs(allowShell = JsonPrimitive(true)))
        assertEquals(JsonPrimitive(true), created["allow_shell"])
        val id = created.getValue("schedule_id").jsonPrimitive.content
        assertTrue(assertNotNull(setup.store.get(id)).allowShell)
        val listed = run("schedule_list", JsonObject(emptyMap())).getValue("schedules").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), listed["allow_shell"])

        assertEquals(JsonPrimitive(false), run("schedule_update", dailyArgs(id, JsonPrimitive(false)))["allow_shell"])
        assertFalse(assertNotNull(setup.store.get(id)).allowShell)

        // An approved update whose time has passed changes neither the text nor the permission.
        val before = setup.store.get(id)
        val past = buildJsonObject {
            put("schedule_id", id)
            put("prompt", "Something else")
            put("kind", "once")
            put("trigger_at_millis", 5L)
            put("allow_shell", true)
            put("enabled", false)
        }
        assertEquals(false, setup.tools.getValue("schedule_update").execute(past, setup.context).succeeded)
        assertEquals(before, setup.store.get(id))
    }
}
