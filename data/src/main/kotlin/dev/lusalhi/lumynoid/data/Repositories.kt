package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CanvasAnswer
import dev.lusalhi.lumynoid.core.Clock
import dev.lusalhi.lumynoid.core.Conversation
import dev.lusalhi.lumynoid.core.ConversationPort
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EmptyBackgroundProcessPort
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.FormAnswer
import dev.lusalhi.lumynoid.core.GoalCause
import dev.lusalhi.lumynoid.core.GoalCreation
import dev.lusalhi.lumynoid.core.GoalMove
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.Project
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectPort
import dev.lusalhi.lumynoid.core.ProjectRuleEffect
import dev.lusalhi.lumynoid.core.ProjectToolRule
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ScheduledTask
import dev.lusalhi.lumynoid.core.ScheduledTaskStore
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.SpillPort
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.StoredCanvas
import dev.lusalhi.lumynoid.core.StoredForm
import dev.lusalhi.lumynoid.core.SystemClock
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskSchedule
import dev.lusalhi.lumynoid.core.TaskScheduleJson
import dev.lusalhi.lumynoid.core.UnfinishedTask
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.core.scope
import dev.lusalhi.lumynoid.core.withExcerpt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal class RoomEventRepository(
    private val dao: LumynoidDao,
    private val blobs: EventBlobStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : EventRepository {

    override suspend fun createTask(
        taskId: String,
        request: TaskRequest,
        at: Long,
        workspaceId: String?,
        maxLlmCalls: Int?,
        kind: TaskKind?,
        model: ModelRef?,
    ): Boolean {
        return when (
            dao.createTaskAtomically(
                id = taskId,
                conversationId = request.conversationId,
                workspaceId = workspaceId,
                origin = TaskEventJson.json.encodeToString(Origin.serializer(), request.origin),
                createdAt = at,
                runKey = request.runKey,
                maxLlmCalls = maxLlmCalls,
                kind = kind?.wireName,
                modelProviderId = model?.providerId,
                modelId = model?.modelId,
            )
        ) {
            LumynoidDao.TASK_INSERTED -> true
            LumynoidDao.TASK_DUPLICATE_RUN_KEY -> false
            LumynoidDao.TASK_MISSING_CONVERSATION ->
                error("Cannot create task for missing conversation: ${request.conversationId}")
            else -> error("Unexpected task insert outcome")
        }
    }

    override suspend fun append(conversationId: String, event: TaskEvent) {
        val encoded = TaskEventJson.encode(event)
        // The excerpt of a large tool output (AD-31), when the event with it fits a row; a huge target or source list may not.
        val excerpt = (event as? TaskEvent.ToolResult)?.withExcerpt()
            ?.takeIf { it !== event && TaskEventJson.encode(it).encodeToByteArray().size <= StoredEventBlob.MAX_INLINE_BYTES }
        // A UTF-16 code unit occupies at most three UTF-8 bytes.
        val bytes = if (excerpt != null || encoded.length > StoredEventBlob.MAX_INLINE_BYTES / 3) encoded.encodeToByteArray() else null
        var blob: EventBlobRef? = null
        val payload = try {
            if (bytes != null && (excerpt != null || bytes.size > StoredEventBlob.MAX_INLINE_BYTES)) {
                withContext(io) {
                    val ref = blobs.write(conversationId, bytes)
                    blob = ref
                    if (excerpt != null) ExcerptRow.encode(excerpt, ref) else StoredEventBlob.encode(ref, event, encoded)
                }
            } else {
                encoded
            }
        } catch (e: Exception) {
            // The insert never ran, so nothing committed can reference the unpublished blob.
            discardUnpublished(conversationId, blob)
            throw e
        }
        val rowId = try {
            if (event is TaskEvent.UserMessage) {
                dao.insertUserMessage(event.id, event.taskId, conversationId, event.at, payload, event.text, event.attachments)
            } else {
                dao.insertEventIfConversationExists(event.id, event.taskId, conversationId, event.at, payload)
            }
        } catch (e: CancellationException) {
            // The insert may already have committed; a referenced blob must survive cancellation.
            throw e
        } catch (e: Exception) {
            discardUnpublished(conversationId, blob)
            throw e
        }
        if (rowId == -1L) discardUnpublished(conversationId, blob)
        if (event is TaskEvent.ToolCallRequested || event is TaskEvent.ToolResult ||
            event is TaskEvent.ApprovalRequested || event is TaskEvent.ApprovalResolved ||
            event is TaskEvent.ToolCallRejected || event is TaskEvent.ToolExecutionDenied ||
            event is TaskEvent.LlmRetry || event is TaskEvent.LlmUsage || event is TaskEvent.BudgetReached ||
            event is TaskEvent.ContextLimitAdjusted || event is TaskEvent.ContextCompacted ||
            event is TaskEvent.ScheduleReported || event is TaskEvent.CanvasShown || event is TaskEvent.FormShown
        ) {
            check(rowId != -1L) { "Cannot append required event to missing conversation: $conversationId" }
        }
    }

    /** Best-effort removal of a blob whose row never committed; the original outcome stays authoritative. */
    private suspend fun discardUnpublished(conversationId: String, ref: EventBlobRef?) {
        if (ref == null) return
        runCatching { withContext(NonCancellable + io) { blobs.discard(conversationId, ref) } }
    }

    override fun observe(conversationId: String): Flow<List<TaskEvent>> =
        dao.observeEvents(conversationId).map { rows -> rows.map { it.toEvent() } }

    override suspend fun history(conversationId: String): List<TaskEvent> =
        dao.events(conversationId).map { it.toEvent() }

    /**
     * One event with its whole output. A large result whose blob is missing or damaged comes back as the log has it: with the excerpt
     * and [dev.lusalhi.lumynoid.core.ToolOutcome.fullOutputChars] set.
     */
    suspend fun event(conversationId: String, eventId: String): TaskEvent? {
        val row = dao.event(conversationId, eventId) ?: return null
        val event = row.toEvent()
        if (event !is TaskEvent.ToolResult || event.outcome.fullOutputChars == null) return event
        return row.wholeEvent() ?: event
    }

    /** The canvas [canvasId] with the conversation it was stored in, or null when no such canvas exists (AD-36). */
    suspend fun canvas(canvasId: String): StoredCanvas? {
        val row = dao.eventById(canvasId) ?: return null
        val event = row.toEvent() as? TaskEvent.CanvasShown ?: return null
        // The key alone is no proof: it is taken before the message is stored.
        val answered = dao.firstEventsWithRunKey(CanvasAnswer.runKey(canvasId)).any { it.toEvent() is TaskEvent.UserMessage }
        return StoredCanvas(row.conversationId, event, answered)
    }

    /** The form [formId] with the conversation it was stored in, or null when no such form exists (AD-37). */
    suspend fun form(formId: String): StoredForm? {
        val row = dao.eventById(formId) ?: return null
        val event = row.toEvent() as? TaskEvent.FormShown ?: return null
        // The key alone is no proof: it is taken before the message is stored.
        val answered = dao.firstEventsWithRunKey(FormAnswer.runKey(formId)).any { it.toEvent() is TaskEvent.UserMessage }
        return StoredForm(row.conversationId, event, answered)
    }

    /** Frees [runKey] for another try. Only for a key whose task never got its message (AD-36). */
    suspend fun releaseRunKey(runKey: String) = dao.releaseRunKey(runKey)

    private suspend fun TaskEventEntity.wholeEvent(): TaskEvent? = try {
        withContext(io) { ExcerptRow.blobOf(payload)?.let { readBlob(it, TOOL_RESULT) } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override suspend fun unfinishedTasks(): List<UnfinishedTask> =
        dao.taskLastEvents().filter { row ->
            val payload = row.lastPayload ?: return@filter true
            // Recovery only needs the row metadata, even when the last event's blob has gone missing.
            runCatching {
                if (StoredEventBlob.isEnvelope(payload)) {
                    StoredEventBlob.decode(payload).needsRecovery
                } else {
                    TaskEventJson.decode(payload).needsRecovery
                }
            }.getOrDefault(false)
        }.map { row ->
            val origin = runCatching {
                TaskEventJson.json.decodeFromString(Origin.serializer(), row.origin)
            }.getOrDefault(Origin.User)
            UnfinishedTask(
                row.taskId, row.conversationId, origin, row.workspaceId, row.maxLlmCalls, TaskKind.fromWireName(row.kind),
                modelRefOrNull(row.modelProviderId, row.modelId),
            )
        }

    private suspend fun TaskEventEntity.toEvent(): TaskEvent = try {
        if (StoredEventBlob.isEnvelope(payload)) {
            withContext(io) {
                val blob = StoredEventBlob.decode(payload)
                readBlob(blob.ref, blob.eventType)
            }
        } else {
            TaskEventJson.decode(payload)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TaskEvent.Unknown(id, taskId, at)
    }

    /** The event a blob of this row holds. Throws when the blob is missing, damaged or another event's. */
    private fun TaskEventEntity.readBlob(ref: EventBlobRef, eventType: String): TaskEvent {
        val encoded = blobs.read(conversationId, ref)
        check(StoredEventBlob.eventType(encoded) == eventType)
        return TaskEventJson.decode(encoded).also {
            check(it.id == id && it.taskId == taskId && it.at == at)
        }
    }

    private companion object {
        const val TOOL_RESULT = "tool_result"
    }
}

/**
 * The background process port of a delete, read before its admission gate is entered and off the caller's thread. [processes] is
 * read when used and never captured: the app builds the data ports before the Linux runtime exists, and the first read may
 * build it (AD-29).
 */
private suspend fun processPort(processes: () -> BackgroundProcessPort, io: CoroutineDispatcher): BackgroundProcessPort =
    withContext(io) { processes() }

internal class RoomProjectPort(
    private val dao: LumynoidDao,
    private val ids: IdGenerator,
    private val conversations: RoomConversationPort,
    private val withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit,
    private val deleteWorkspace: suspend (String) -> Unit,
    private val deleteProjectSchedules: (suspend (String) -> Unit)? = null,
    /** See [processPort]. */
    private val processes: () -> BackgroundProcessPort = { EmptyBackgroundProcessPort },
    private val clock: Clock = SystemClock,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Ends the goals of these chats and waits for their rounds, outside the admission gate (AD-35). Called before a deletion. */
    private val endGoals: suspend (Set<String>) -> Unit = {},
) : ProjectPort {
    private val cleaning = ConcurrentHashMap.newKeySet<String>()

    override suspend fun create(name: String): Project? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        val id = ids.next()
        val project = ProjectEntity(id, clean, id, "")
        dao.insertProject(project)
        return project.toProject()
    }

    override fun observeAll(): Flow<List<Project>> = dao.observeProjects().map { rows -> rows.map { it.toProject() } }

    override suspend fun rename(id: String, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        return dao.setProjectName(id, clean) > 0
    }

    override suspend fun saveInstructions(id: String, instructions: String): Boolean {
        if (instructions.codePointCount(0, instructions.length) > ProjectPort.MAX_INSTRUCTION_CODE_POINTS) return false
        return dao.setProjectInstructions(id, instructions) > 0
    }

    override suspend fun instructionsForWorkspace(workspaceId: String): String? = dao.projectInstructions(workspaceId)

    override suspend fun rule(projectId: String, ruleKey: String): ProjectToolRule? =
        dao.toolRule(projectId, ruleKey)?.toRule()

    override fun observeRules(projectId: String): Flow<List<ProjectToolRule>> =
        dao.observeToolRules(projectId).map { rows -> rows.mapNotNull { it.toRule() } }

    override suspend fun setRule(projectId: String, ruleKey: String, effect: ProjectRuleEffect): Boolean =
        dao.setToolRule(ProjectToolRuleEntity(projectId, ruleKey, effect.storedName(), clock.nowMillis()))

    override suspend fun removeRule(projectId: String, ruleKey: String) = dao.deleteToolRule(projectId, ruleKey)

    override fun observeGoal(conversationId: String): Flow<ProjectGoal?> = dao.observeLatestGoal(conversationId).map { it?.toGoal() }

    override fun observeOpenGoal(projectId: String): Flow<ProjectGoal?> = dao.observeOpenGoal(projectId).map { it?.toGoal() }

    override suspend fun goal(goalId: String): ProjectGoal? = dao.goal(goalId)?.toGoal()

    override suspend fun activeGoals(): List<ProjectGoal> = dao.activeGoals().mapNotNull { it.toGoal() }

    override suspend fun goalsOfConversations(conversationIds: Set<String>): List<ProjectGoal> =
        if (conversationIds.isEmpty()) emptyList() else dao.goalsOfConversations(conversationIds.toList()).mapNotNull { it.toGoal() }

    override suspend fun createGoal(conversationId: String, text: String): GoalCreation {
        val entity = ProjectGoalEntity(
            ids.next(), projectId = null, conversationId, text, GoalStatus.ACTIVE.wireName, round = 0, countFromRound = 1,
            cause = null, reason = null, createdAt = clock.nowMillis(),
        )
        // Inside the admission gate, like the deletions: a goal of a chat or project that is being deleted is refused, never left behind.
        var result: GoalCreateResult = GoalCreateResult.Unavailable
        withLifecycle { result = dao.createGoalAtomically(entity) }
        return when (val created = result) {
            is GoalCreateResult.Created -> GoalCreation.Created(created.goal.toGoal()!!)
            GoalCreateResult.ActiveExists -> GoalCreation.AlreadyActive
            GoalCreateResult.Unavailable -> GoalCreation.Unavailable
        }
    }

    override suspend fun setGoalText(goalId: String, text: String): Boolean = dao.setGoalText(goalId, text) == 1

    override suspend fun transitionGoal(
        goalId: String, expectedStatus: GoalStatus, expectedRound: Int, next: GoalMove, expectedText: String?,
    ): Boolean = dao.transitionGoalAtomically(
        goalId, expectedStatus.wireName, expectedRound,
        next.status.wireName, next.round, next.cause?.wireName, next.reason, next.countFromRound, expectedText,
    )

    private fun ProjectGoalEntity.toGoal(): ProjectGoal? {
        val parsed = GoalStatus.fromWireName(status) ?: return null
        return ProjectGoal(
            id, projectId, text, conversationId, parsed, round, countFromRound,
            GoalCause.fromWireName(cause), reason,
        )
    }

    override suspend fun delete(id: String): Boolean {
        if (!cleaning.add(id)) return false
        try {
            // A refusal that does not depend on the gate comes first, so a refused deletion leaves its goals alone (the gate checks again).
            if (deleteProjectSchedules == null && dao.hasScheduledTaskForProject(id)) return false
            // A running goal round is stopped and awaited here, outside the gate; a chat with any other pending task is refused below.
            endGoals(dao.projectConversationIds(id).toSet())
            var target: ProjectEntity? = null
            var busy = false
            var members = emptyList<String>()
            val port = processPort(processes, io)
            withLifecycle { pending ->
                val project = dao.project(id) ?: return@withLifecycle
                if (deleteProjectSchedules == null && dao.hasScheduledTaskForProject(id)) {
                    busy = true
                    return@withLifecycle
                }
                if (!project.deleting) {
                    if (pending.isNotEmpty() && dao.projectConversationIds(id).any { it in pending }) {
                        busy = true
                        return@withLifecycle
                    }
                    dao.markProjectDeleting(id)
                }
                // Inside the gate this only records the refusal; waiting for the processes happens outside it. Also on resume.
                members = dao.projectConversationIds(id)
                members.forEach { port.blockStarts(it) }
                target = project
            }
            if (busy) return false
            val project = target ?: return true
            try {
                deleteProjectSchedules?.invoke(id)
                // Every process of every member ends before any chat data or the workspace is deleted (AD-29).
                for (chatId in members) conversations.stopConversationWork(chatId, StopReason.PROJECT_DELETED)
                for (chatId in dao.projectConversationIds(id)) conversations.deleteOwnedData(chatId)
                deleteWorkspace(project.workspaceId)
                dao.deleteProjectAndRules(id)
            } finally {
                members.forEach { port.unblockStarts(it) }
            }
            return true
        } finally {
            cleaning.remove(id)
        }
    }

    private fun ProjectEntity.toProject() = Project(id, name, workspaceId, instructions, deleting)

    /** A row with an effect this build does not know reads as no rule at all, which asks. */
    private fun ProjectToolRuleEntity.toRule(): ProjectToolRule? {
        val parsed = ProjectRuleEffect.entries.firstOrNull { it.storedName() == effect } ?: return null
        return ProjectToolRule(projectId, ruleKey, parsed, createdAt)
    }

    private fun ProjectRuleEffect.storedName() = when (this) {
        ProjectRuleEffect.ALLOW -> "allow"
        ProjectRuleEffect.BLOCK -> "block"
    }
}

/** The provider and model of two nullable columns: a model only when both are set. */
private fun modelRefOrNull(providerId: String?, modelId: String?): ModelRef? =
    if (providerId != null && modelId != null) ModelRef(providerId, modelId) else null

internal class RoomConversationPort(
    private val dao: LumynoidDao,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val blobs: EventBlobStore,
    private val withLifecycle: suspend (suspend (Set<String>) -> Unit) -> Unit,
    private val deleteWhenIdle: suspend (String, suspend () -> Unit) -> Boolean,
    /** A plain chat's scratch workspace goes with the chat (AD-27); owned by `:userland`. */
    private val chatWorkspaces: ChatWorkspacePort,
    /** A project chat's files of large outputs go with the chat, the rest of the project's workspace stays (AD-31). */
    private val spills: SpillPort? = null,
    /** The chat's pending skill install plan goes with it (AD-21). */
    private val deleteSkillPlan: suspend (String) -> Unit = {},
    /** See [processPort]. */
    private val processes: () -> BackgroundProcessPort = { EmptyBackgroundProcessPort },
    /** Ends the chat's shell grant (AD-29). Must not build the runner: a fresh runner has no grants to end. */
    private val revokeConversationGrant: (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Ends the goal of the chat and waits for its round, outside the admission gate (AD-35). Called before a deletion. */
    private val endGoals: suspend (Set<String>) -> Unit = {},
) : ConversationPort {

    private val legacyAdoption = Mutex()

    suspend fun adoptLegacyWorkspaces(untitledProject: String, hasData: suspend (String) -> Boolean?) {
        legacyAdoption.withLock {
            for (id in dao.pendingLegacyConversations()) {
                val result = hasData(id) ?: continue // Unreadable: leave pending and retry on next foreground entry.
                withLifecycle { dao.adoptLegacyWorkspace(id, result, untitledProject) }
            }
        }
    }

    override suspend fun create(firstMessage: String, projectId: String?, pickedModel: ModelRef?): Conversation {
        val now = clock.nowMillis()
        val conversation = Conversation(ids.next(), ConversationTitle.from(firstMessage), now, now, projectId, pickedModel)
        val row = ConversationEntity(
            conversation.id, conversation.createdAt, conversation.title, projectId,
            modelProviderId = pickedModel?.providerId, modelId = pickedModel?.modelId,
        )
        if (projectId == null) {
            dao.insertConversation(row)
        } else {
            withLifecycle {
                check(dao.isProjectActive(projectId)) { "Project unavailable" }
                dao.insertConversation(row)
            }
        }
        return conversation
    }

    override suspend fun workspace(id: String): ConversationWorkspace? {
        val row = dao.conversationWorkspace(id) ?: return null
        if (!row.hasResolvedScope()) return null
        if (row.projectId == null) return ConversationWorkspace.Plain
        return row.workspaceId?.let { ConversationWorkspace.Project(it, row.projectId) }
    }

    override suspend fun latest(): Conversation? = dao.latestConversation()?.toConversation()

    override fun observeAll(): Flow<List<Conversation>> =
        dao.observeConversations().map { rows -> rows.map { it.toConversation() } }

    override suspend fun rename(id: String, title: String): Boolean {
        val clean = title.trim()
        if (clean.isEmpty()) return false
        return dao.setTitle(id, clean) > 0
    }

    override suspend fun setPickedModel(id: String, model: ModelRef?): Boolean =
        dao.setPickedModel(id, model?.providerId, model?.modelId) > 0

    override suspend fun pickedModel(id: String): ModelRef? =
        dao.pickedModel(id)?.let { row -> modelRefOrNull(row.providerId, row.modelId) }

    /**
     * Removes only chat-owned data. Shared project workspaces and unadopted legacy files are not
     * owned by this deletion. Three phases (AD-27, AD-29): inside the gate the deletable checks run and, if they pass, new
     * process starts are refused; outside it the chat's processes are stopped and awaited; then the idle gate keeps new
     * submissions out through the data deletion. A busy gate or a failure lifts the refusal again.
     */
    override suspend fun delete(id: String): Boolean {
        // A refusal that does not depend on the gate comes first, so a refused deletion leaves its goal alone (the gate checks again).
        dao.conversationWorkspace(id)?.let { if (!isDeletable(id, it)) return false }
        endGoals(setOf(id))
        val port = processPort(processes, io)
        var deletable = true
        var blocked = false
        var idle = true
        withLifecycle { pending ->
            if (id in pending) {
                idle = false
                return@withLifecycle
            }
            val row = dao.conversationWorkspace(id) ?: return@withLifecycle
            if (!isDeletable(id, row)) {
                deletable = false
                return@withLifecycle
            }
            port.blockStarts(id)
            blocked = true
        }
        if (!idle || !deletable) return false
        if (!blocked) return true
        try {
            stopConversationWork(id, StopReason.CHAT_DELETED)
            val idleAgain = deleteWhenIdle(id) {
                val row = dao.conversationWorkspace(id) ?: return@deleteWhenIdle
                if (!isDeletable(id, row)) {
                    deletable = false
                    return@deleteWhenIdle
                }
                deleteOwnedData(id)
            }
            return idleAgain && deletable
        } finally {
            port.unblockStarts(id)
        }
    }

    /**
     * Revokes the conversation's shell grant, then ends its background processes and waits for them. Never call it inside the
     * admission gate (AD-29).
     */
    suspend fun stopConversationWork(id: String, reason: StopReason) {
        revokeConversationGrant(id)
        processes().stopFor(id, reason)
    }

    /**
     * A project chat's output files, then blobs, then the chat's skill install plan and scratch tree, then the row. Keep the row
     * discoverable for retry until all of them are gone: a failed step throws and leaves the row. The output files come first
     * because a program can make them undeletable; the chat is then still whole. A project chat has no scratch tree, so that step is
     * a no-op for it; the shared package environment is never touched (AD-28).
     */
    suspend fun deleteOwnedData(id: String) {
        // A plain chat's files go with its scratch tree, and those of a project being deleted (no scope here) with its workspace.
        val scope = workspace(id)?.scope(id)
        if (scope is WorkspaceScope.Project) spills?.delete(scope, id)
        withContext(io) { blobs.deleteConversation(id) }
        deleteSkillPlan(id)
        chatWorkspaces.delete(id)
        dao.deleteConversation(id)
        // The row is gone, so its ended processes and logs have nothing left to belong to (AD-29).
        processes().forget(id)
        // A task admitted between the phases of the delete may have been granted since; the chat is gone, so is its grant.
        revokeConversationGrant(id)
    }

    /** Every conversation that exists, for the start sweep of scratch trees: each row counts as live. */
    suspend fun liveConversationIds(): Set<String> = dao.conversationIds().toSet()

    /** A chat is deletable once its workspace scope is resolved and no scheduled task belongs to it. */
    private suspend fun isDeletable(id: String, row: ConversationWorkspaceRow): Boolean =
        row.hasResolvedScope() && !dao.hasScheduledTaskForConversation(id)

    private fun ConversationWorkspaceRow.hasResolvedScope(): Boolean =
        !legacyWorkspacePending && (projectId == null || workspaceId != null)

    private fun ConversationRow.toConversation() = Conversation(
        id, title, createdAt, lastActivityAt, projectId,
        pickedModel = modelRefOrNull(modelProviderId, modelId),
    )
}

internal class RoomProviderConfigStore(private val dao: LumynoidDao) : ProviderConfigStore {

    override suspend fun providers(): List<ProviderConfig> = dao.providers().map { it.toConfig() }

    override suspend fun provider(id: String): ProviderConfig? = dao.provider(id)?.toConfig()

    override suspend fun save(config: ProviderConfig) {
        dao.saveProvider(
            ProviderConfigEntity(
                config.id, config.name, config.presetId, config.baseUrl, config.apiKey.value, config.kind.wireName,
            ),
        )
    }

    override suspend fun deleteProvider(id: String, replacement: ActiveModel?) =
        dao.deleteProvider(id, replacement?.let { ActiveModelEntity(providerId = it.providerId, modelId = it.modelId) })

    override suspend fun models(providerId: String): List<ModelProfile> =
        dao.models(providerId).map { it.toProfile() }

    override suspend fun model(providerId: String, modelId: String): ModelProfile? =
        dao.savedModel(providerId, modelId)?.toProfile()

    override suspend fun saveModel(model: ModelProfile) {
        dao.saveModel(
            ModelProfileEntity(
                model.providerId, model.modelId, model.toolSupport(), model.contextLimit,
                model.learnedContextLimit, model.manualContextLimit, model.imageSupport(), model.maxOutputTokens,
            ),
        )
    }

    override suspend fun updateModelMetadata(model: ModelProfile) =
        dao.updateModelMetadata(
            model.providerId, model.modelId, model.toolSupport(), model.contextLimit, model.imageSupport(), model.maxOutputTokens,
        )

    override suspend fun rejectTools(providerId: String, modelId: String) = dao.rejectTools(providerId, modelId)

    override suspend fun rejectImages(providerId: String, modelId: String) = dao.rejectImages(providerId, modelId)

    override suspend fun clearModelMetadata(providerId: String) = dao.clearModelMetadata(providerId)

    override suspend fun learnContextLimit(providerId: String, modelId: String, limit: Int) =
        dao.learnContextLimit(providerId, modelId, limit)

    override suspend fun setManualContextLimit(providerId: String, modelId: String, limit: Int?) =
        dao.setManualContextLimit(providerId, modelId, limit)

    override suspend fun active(): ActiveModel? = dao.active()?.let { ActiveModel(it.providerId, it.modelId) }

    override suspend fun setBackups(backups: List<BackupModel>) = dao.setBackups(backups)

    override suspend fun setActive(active: ActiveModel) {
        dao.upsertActive(ActiveModelEntity(providerId = active.providerId, modelId = active.modelId))
    }

    private fun ModelProfile.toolSupport() = supportsTools?.let { if (it) 1 else 0 }

    private fun ModelProfile.imageSupport() = supportsImages?.let { if (it) 1 else 0 }

    private fun ModelProfileEntity.toProfile() = ModelProfile(
        providerId, modelId, supportsTools?.let { it > 0 }, contextLimit, learnedContextLimit, manualContextLimit,
        supportsImages?.let { it > 0 }, maxOutputTokens,
    )

    private fun ProviderConfigEntity.toConfig() = ProviderConfig(
        id, name, presetId, baseUrl, SecretRef(secretRef), ProviderKind.fromWireName(kind), backupRank, backupModelId,
    )
}

internal class RoomScheduledTaskStore(private val dao: LumynoidDao) : ScheduledTaskStore {

    override suspend fun insert(task: ScheduledTask) {
        dao.insertScheduledTask(
            ScheduledTaskEntity(
                id = task.id,
                prompt = task.prompt,
                scheduleJson = TaskScheduleJson.encode(task.schedule),
                conversationId = task.conversationId,
                projectId = task.projectId,
                enabled = task.enabled,
                nextFireAtMillis = task.nextFireAtMillis,
                createdAt = task.createdAt,
                allowShell = task.allowShell,
            ),
        )
    }

    override suspend fun get(id: String): ScheduledTask? = dao.scheduledTask(id)?.toDomain()

    override suspend fun listEnabled(): List<ScheduledTask> =
        dao.enabledScheduledTasks().map { it.toDomain() }

    override suspend fun listForProject(projectId: String): List<ScheduledTask> =
        dao.scheduledTasksForProject(projectId).map { it.toDomain() }

    override fun observeAll(): Flow<List<ScheduledTask>> =
        dao.observeScheduledTasks().map { rows -> rows.map { it.toDomain() } }

    override suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean =
        dao.updateScheduledTaskEnabled(id, enabled, nextFireAtMillis) > 0

    override suspend fun updateSchedule(id: String, schedule: TaskSchedule, nextFireAtMillis: Long?): Boolean =
        dao.updateScheduledTaskSchedule(id, TaskScheduleJson.encode(schedule), nextFireAtMillis) > 0

    override suspend fun updateDetails(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
        enabled: Boolean,
        nextFireAtMillis: Long?,
        allowShell: Boolean,
    ): Boolean = dao.updateScheduledTaskDetails(
        id = id,
        prompt = prompt,
        scheduleJson = TaskScheduleJson.encode(schedule),
        enabled = enabled,
        nextFireAtMillis = nextFireAtMillis,
        allowShell = allowShell,
    ) > 0

    override suspend fun updateAllowShell(id: String, allowShell: Boolean): Boolean =
        dao.updateScheduledTaskAllowShell(id, allowShell) > 0

    override suspend fun delete(id: String): Boolean = dao.deleteScheduledTask(id) > 0

    private fun ScheduledTaskEntity.toDomain() = ScheduledTask(
        id = id,
        prompt = prompt,
        schedule = TaskScheduleJson.decode(scheduleJson),
        conversationId = conversationId,
        projectId = projectId,
        enabled = enabled,
        nextFireAtMillis = nextFireAtMillis,
        createdAt = createdAt,
        allowShell = allowShell,
    )
}
