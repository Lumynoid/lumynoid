package dev.lusalhi.lumynoid.data

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import dev.lusalhi.lumynoid.core.Attachment
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ConversationTitle
import kotlinx.coroutines.flow.Flow

/** Most recent activity first; shared by `latest()` and the observed list. */
private const val CONVERSATION_ROWS =
    "SELECT c.id AS id, c.title AS title, c.created_at AS created_at, c.project_id AS project_id, " +
        "c.model_provider_id AS model_provider_id, c.model_id AS model_id, " +
        "COALESCE((SELECT MAX(e.at) FROM task_event e WHERE e.conversation_id = c.id), c.created_at) AS last_activity_at " +
        "FROM conversation c LEFT JOIN project p ON p.id = c.project_id " +
        "WHERE c.project_id IS NULL OR p.deleting = 0 ORDER BY last_activity_at DESC, c.id DESC"

@Dao
internal interface LumynoidDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertProject(project: ProjectEntity)

    @Query("SELECT * FROM project ORDER BY name COLLATE NOCASE, id")
    fun observeProjects(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM project WHERE id = :id")
    suspend fun project(id: String): ProjectEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM project WHERE id = :id AND deleting = 0)")
    suspend fun isProjectActive(id: String): Boolean

    /** The workspace of a project that exists and is not being deleted (AD-27, AD-35); null otherwise. */
    @Query("SELECT workspace_id FROM project WHERE id = :id AND deleting = 0")
    suspend fun activeWorkspaceId(id: String): String?

    @Query("SELECT id FROM conversation WHERE project_id = :projectId")
    suspend fun projectConversationIds(projectId: String): List<String>

    @Query("UPDATE project SET deleting = 1 WHERE id = :id")
    suspend fun markProjectDeleting(id: String)

    @Query("DELETE FROM project WHERE id = :id AND deleting = 1")
    suspend fun deleteProject(id: String)

    @Query("SELECT * FROM project_tool_rule WHERE project_id = :projectId AND rule_key = :ruleKey")
    suspend fun toolRule(projectId: String, ruleKey: String): ProjectToolRuleEntity?

    @Query("SELECT * FROM project_tool_rule WHERE project_id = :projectId ORDER BY rule_key")
    fun observeToolRules(projectId: String): Flow<List<ProjectToolRuleEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putToolRule(rule: ProjectToolRuleEntity)

    /** Stores the rule only while the project exists and is not being deleted, in one transaction with that check. */
    @Transaction
    suspend fun setToolRule(rule: ProjectToolRuleEntity): Boolean {
        if (!isProjectActive(rule.projectId)) return false
        putToolRule(rule)
        return true
    }

    @Query("DELETE FROM project_tool_rule WHERE project_id = :projectId AND rule_key = :ruleKey")
    suspend fun deleteToolRule(projectId: String, ruleKey: String)

    @Query("DELETE FROM project_tool_rule WHERE project_id = :projectId")
    suspend fun deleteToolRules(projectId: String)

    /** The rules and the goals go with the project, or nothing does; a resumed deletion runs this again. */
    @Transaction
    suspend fun deleteProjectAndRules(id: String) {
        deleteToolRules(id)
        deleteGoalsOfProject(id)
        deleteProject(id)
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGoal(goal: ProjectGoalEntity)

    @Query("SELECT * FROM project_goal WHERE id = :id")
    suspend fun goal(id: String): ProjectGoalEntity?

    /** The newest goal of the chat, whatever its status. */
    @Query("SELECT * FROM project_goal WHERE conversation_id = :conversationId ORDER BY rowid DESC LIMIT 1")
    fun observeLatestGoal(conversationId: String): Flow<ProjectGoalEntity?>

    /** The project's active goal, else its newest paused or blocked one. */
    @Query(
        "SELECT * FROM project_goal WHERE project_id = :projectId AND status IN ('active', 'paused', 'blocked') " +
            "ORDER BY status = 'active' DESC, rowid DESC LIMIT 1",
    )
    fun observeOpenGoal(projectId: String): Flow<ProjectGoalEntity?>

    @Query("SELECT * FROM project_goal WHERE status = 'active' ORDER BY rowid")
    suspend fun activeGoals(): List<ProjectGoalEntity>

    @Query("SELECT * FROM project_goal WHERE conversation_id IN (:conversationIds) ORDER BY rowid")
    suspend fun goalsOfConversations(conversationIds: List<String>): List<ProjectGoalEntity>

    /** The chat or its project has another active goal. A null [projectId] matches no project. */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM project_goal WHERE (conversation_id = :conversationId OR project_id = :projectId) " +
            "AND status = 'active' AND id != :exceptId)",
    )
    suspend fun hasOtherActiveGoal(conversationId: String, projectId: String?, exceptId: String): Boolean

    @Query("UPDATE project_goal SET status = 'stopped', cause = 'user_stopped', reason = NULL WHERE conversation_id = :conversationId AND status IN ('paused', 'blocked')")
    suspend fun stopResumableGoals(conversationId: String)

    @Query("UPDATE project_goal SET text = :text WHERE id = :id AND status IN ('active', 'paused', 'blocked')")
    suspend fun setGoalText(id: String, text: String): Int

    @Query(
        "UPDATE project_goal SET status = :status, round = :round, cause = :cause, reason = :reason, " +
            "count_from_round = COALESCE(:countFromRound, count_from_round) " +
            "WHERE id = :id AND status = :expectedStatus AND round = :expectedRound",
    )
    suspend fun updateGoal(
        id: String, expectedStatus: String, expectedRound: Int,
        status: String, round: Int, cause: String?, reason: String?, countFromRound: Int?,
    ): Int

    @Query("DELETE FROM project_goal WHERE conversation_id = :conversationId")
    suspend fun deleteGoalsOfConversation(conversationId: String)

    @Query("DELETE FROM project_goal WHERE project_id = :projectId")
    suspend fun deleteGoalsOfProject(projectId: String)

    /**
     * Stores [goal] with the project its chat belongs to, and returns it as stored, while the chat exists, its project is not being
     * deleted, and neither has an active goal; a paused or blocked goal of the chat becomes stopped. One transaction (AD-35).
     */
    @Transaction
    suspend fun createGoalAtomically(goal: ProjectGoalEntity): GoalCreateResult {
        val chat = conversationWorkspace(goal.conversationId) ?: return GoalCreateResult.Unavailable
        // An old chat may still become a project's: its goal would miss that project.
        if (chat.legacyWorkspacePending) return GoalCreateResult.Unavailable
        val stored = goal.copy(projectId = chat.projectId)
        if (!isGoalProjectActive(stored)) return GoalCreateResult.Unavailable
        if (hasOtherActiveGoal(stored.conversationId, stored.projectId, stored.id)) return GoalCreateResult.ActiveExists
        stopResumableGoals(stored.conversationId)
        insertGoal(stored)
        return GoalCreateResult.Created(stored)
    }

    /** True in a plain chat, and in a project that exists and is not being deleted. */
    suspend fun isGoalProjectActive(goal: ProjectGoalEntity): Boolean = goal.projectId == null || isProjectActive(goal.projectId)

    /**
     * Compare-and-set on status, round and, when given, text. A goal becomes active again only while its project is not being
     * deleted and no other goal of its chat or project is active (AD-35).
     */
    @Transaction
    suspend fun transitionGoalAtomically(
        id: String, expectedStatus: String, expectedRound: Int,
        status: String, round: Int, cause: String?, reason: String?, countFromRound: Int?, expectedText: String?,
    ): Boolean {
        val current = goal(id) ?: return false
        if (current.status != expectedStatus || current.round != expectedRound) return false
        if (expectedText != null && current.text != expectedText) return false
        if (status == "active" && expectedStatus != "active") {
            if (!isGoalProjectActive(current) || hasOtherActiveGoal(current.conversationId, current.projectId, id)) return false
        }
        return updateGoal(id, expectedStatus, expectedRound, status, round, cause, reason, countFromRound) == 1
    }

    @Query("UPDATE project SET name = :name WHERE id = :id AND deleting = 0")
    suspend fun setProjectName(id: String, name: String): Int

    @Query("UPDATE project SET instructions = :instructions WHERE id = :id AND deleting = 0")
    suspend fun setProjectInstructions(id: String, instructions: String): Int

    /** At most one row: `workspace_id` is unique. Deleting projects no longer supply scope. */
    @Query("SELECT instructions FROM project WHERE workspace_id = :workspaceId AND deleting = 0")
    suspend fun projectInstructions(workspaceId: String): String?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertConversation(conversation: ConversationEntity)

    @Query("$CONVERSATION_ROWS LIMIT 1")
    suspend fun latestConversation(): ConversationRow?

    @Query(CONVERSATION_ROWS)
    fun observeConversations(): Flow<List<ConversationRow>>

    @Query(
        "SELECT c.project_id, p.workspace_id, c.legacy_workspace_pending FROM conversation c " +
            "LEFT JOIN project p ON p.id = c.project_id AND p.deleting = 0 WHERE c.id = :id",
    )
    suspend fun conversationWorkspace(id: String): ConversationWorkspaceRow?

    @Query("UPDATE conversation SET title = :title WHERE id = :id")
    suspend fun setTitle(id: String, title: String): Int

    @Query("UPDATE conversation SET model_provider_id = :providerId, model_id = :modelId WHERE id = :id")
    suspend fun setPickedModel(id: String, providerId: String?, modelId: String?): Int

    @Query("SELECT model_provider_id, model_id FROM conversation WHERE id = :id")
    suspend fun pickedModel(id: String): PickedModelRow?

    @Query("SELECT EXISTS(SELECT 1 FROM conversation WHERE id = :id AND title = '')")
    suspend fun isUntitled(id: String): Boolean

    @Query("SELECT id FROM conversation")
    suspend fun conversationIds(): List<String>

    @Query("SELECT id FROM conversation WHERE legacy_workspace_pending = 1 ORDER BY id")
    suspend fun pendingLegacyConversations(): List<String>

    @Query("SELECT title FROM conversation WHERE id = :id AND legacy_workspace_pending = 1")
    suspend fun pendingLegacyTitle(id: String): String?

    @Query("UPDATE conversation SET legacy_workspace_pending = 0, project_id = :projectId WHERE id = :id AND legacy_workspace_pending = 1")
    suspend fun settleLegacyWorkspace(id: String, projectId: String?): Int

    /** Publishes membership and clears the gate together, using the latest title. */
    @Transaction
    suspend fun adoptLegacyWorkspace(id: String, hasData: Boolean, untitledProject: String) {
        val title = pendingLegacyTitle(id) ?: return
        val projectId = if (hasData) {
            insertProject(ProjectEntity(id, title.ifBlank { untitledProject }, id, ""))
            id
        } else null
        check(settleLegacyWorkspace(id, projectId) == 1)
    }

    @Query("DELETE FROM task_event WHERE conversation_id = :id")
    suspend fun deleteEvents(id: String)

    @Query("DELETE FROM task WHERE conversation_id = :id")
    suspend fun deleteTasks(id: String)

    @Query("DELETE FROM conversation WHERE id = :id")
    suspend fun deleteConversationRow(id: String)

    /** Events, tasks, goals and the conversation go together or not at all. */
    @Transaction
    suspend fun deleteConversation(id: String) {
        deleteGoalsOfConversation(id)
        deleteEvents(id)
        deleteTasks(id)
        deleteConversationRow(id)
    }

    @Query("SELECT COUNT(*) FROM task")
    suspend fun taskCount(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM conversation WHERE id = :conversationId)")
    suspend fun conversationExists(conversationId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM task WHERE run_key = :runKey)")
    suspend fun taskExistsWithRunKey(runKey: String): Boolean

    /** Writes only while the conversation row exists and `run_key` is unused; -1 when rejected. */
    @Query(
        "INSERT OR IGNORE INTO task (id, conversation_id, workspace_id, origin, created_at, run_key, max_llm_calls, kind, " +
            "model_provider_id, model_id) " +
            "SELECT :id, :conversationId, :workspaceId, :origin, :createdAt, :runKey, :maxLlmCalls, :kind, " +
            ":modelProviderId, :modelId " +
            "WHERE EXISTS (SELECT 1 FROM conversation WHERE id = :conversationId)",
    )
    suspend fun insertTaskIfConversationExists(
        id: String,
        conversationId: String,
        workspaceId: String?,
        origin: String,
        createdAt: Long,
        runKey: String?,
        maxLlmCalls: Int? = null,
        kind: String? = null,
        modelProviderId: String? = null,
        modelId: String? = null,
    ): Long

    /** Atomically distinguishes missing conversation from duplicate non-null `run_key`. */
    @Transaction
    suspend fun createTaskAtomically(
        id: String,
        conversationId: String,
        workspaceId: String?,
        origin: String,
        createdAt: Long,
        runKey: String?,
        maxLlmCalls: Int? = null,
        kind: String? = null,
        modelProviderId: String? = null,
        modelId: String? = null,
    ): Int {
        val rowId = insertTaskIfConversationExists(
            id, conversationId, workspaceId, origin, createdAt, runKey, maxLlmCalls, kind, modelProviderId, modelId,
        )
        if (rowId != -1L) return TASK_INSERTED
        if (!conversationExists(conversationId)) return TASK_MISSING_CONVERSATION
        if (runKey != null && taskExistsWithRunKey(runKey)) return TASK_DUPLICATE_RUN_KEY
        error("Could not insert task $id for conversation $conversationId")
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertScheduledTask(task: ScheduledTaskEntity)

    @Query("SELECT * FROM scheduled_task WHERE id = :id")
    suspend fun scheduledTask(id: String): ScheduledTaskEntity?

    @Query(
        "SELECT * FROM scheduled_task WHERE enabled = 1 " +
            "ORDER BY COALESCE(next_fire_at_millis, 9223372036854775807) ASC, created_at ASC, id ASC",
    )
    suspend fun enabledScheduledTasks(): List<ScheduledTaskEntity>

    @Query(
        "SELECT * FROM scheduled_task " +
            "WHERE project_id = :projectId " +
            "OR conversation_id IN (SELECT id FROM conversation WHERE project_id = :projectId) " +
            "ORDER BY created_at ASC, id ASC",
    )
    suspend fun scheduledTasksForProject(projectId: String): List<ScheduledTaskEntity>

    @Query(
        "SELECT s.* FROM scheduled_task s " +
            "LEFT JOIN project p ON p.id = s.project_id " +
            "LEFT JOIN conversation c ON c.id = s.conversation_id " +
            "LEFT JOIN project cp ON cp.id = c.project_id " +
            "WHERE (s.project_id IS NULL OR p.deleting = 0) " +
            "AND (c.project_id IS NULL OR cp.deleting = 0) " +
            "ORDER BY s.enabled DESC, COALESCE(s.next_fire_at_millis, 9223372036854775807) ASC, s.created_at DESC, s.id DESC",
    )
    fun observeScheduledTasks(): Flow<List<ScheduledTaskEntity>>

    @Query("UPDATE scheduled_task SET enabled = :enabled, next_fire_at_millis = :nextFireAtMillis WHERE id = :id")
    suspend fun updateScheduledTaskEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Int

    @Query("UPDATE scheduled_task SET schedule_json = :scheduleJson, next_fire_at_millis = :nextFireAtMillis WHERE id = :id")
    suspend fun updateScheduledTaskSchedule(id: String, scheduleJson: String, nextFireAtMillis: Long?): Int

    @Query(
        "UPDATE scheduled_task SET prompt = :prompt, schedule_json = :scheduleJson, " +
            "enabled = :enabled, next_fire_at_millis = :nextFireAtMillis, allow_shell = :allowShell WHERE id = :id",
    )
    suspend fun updateScheduledTaskDetails(
        id: String,
        prompt: String,
        scheduleJson: String,
        enabled: Boolean,
        nextFireAtMillis: Long?,
        allowShell: Boolean,
    ): Int

    @Query("UPDATE scheduled_task SET allow_shell = :allowShell WHERE id = :id")
    suspend fun updateScheduledTaskAllowShell(id: String, allowShell: Boolean): Int

    @Query("DELETE FROM scheduled_task WHERE id = :id")
    suspend fun deleteScheduledTask(id: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM scheduled_task WHERE conversation_id = :conversationId)")
    suspend fun hasScheduledTaskForConversation(conversationId: String): Boolean

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM scheduled_task WHERE project_id = :projectId " +
            "OR conversation_id IN (SELECT id FROM conversation WHERE project_id = :projectId)" +
            ")",
    )
    suspend fun hasScheduledTaskForProject(projectId: String): Boolean

    /** Writes only while the conversation row exists, atomically against [deleteConversation]. */
    @Query(
        "INSERT INTO task_event (id, task_id, conversation_id, at, payload) " +
            "SELECT :id, :taskId, :conversationId, :at, :payload " +
            "WHERE EXISTS (SELECT 1 FROM conversation WHERE id = :conversationId)",
    )
    suspend fun insertEventIfConversationExists(id: String, taskId: String, conversationId: String, at: Long, payload: String): Long

    @Transaction
    suspend fun insertUserMessage(
        id: String, taskId: String, conversationId: String, at: Long, payload: String, text: String, attachments: List<Attachment> = emptyList(),
    ): Long {
        val rowId = insertEventIfConversationExists(id, taskId, conversationId, at, payload)
        if (rowId != -1L && isUntitled(conversationId)) {
            val title = ConversationTitle.of(text, attachments)
            if (title.isNotEmpty()) setTitle(conversationId, title)
        }
        return rowId
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEvent(event: TaskEventEntity)

    @Query("SELECT * FROM task_event WHERE conversation_id = :conversationId ORDER BY seq")
    suspend fun events(conversationId: String): List<TaskEventEntity>

    @Query("SELECT * FROM task_event WHERE id = :eventId AND conversation_id = :conversationId")
    suspend fun event(conversationId: String, eventId: String): TaskEventEntity?

    /** An event by its ID alone, so its conversation comes from the row and not from a caller (AD-36). */
    @Query("SELECT * FROM task_event WHERE id = :eventId")
    suspend fun eventById(eventId: String): TaskEventEntity?

    /** The first events of the task that holds [runKey]: its message, when it was stored, is the second. */
    @Query(
        "SELECT e.* FROM task_event e JOIN task t ON t.id = e.task_id AND t.conversation_id = e.conversation_id " +
            "WHERE t.run_key = :runKey ORDER BY e.seq LIMIT 2",
    )
    suspend fun firstEventsWithRunKey(runKey: String): List<TaskEventEntity>

    @Query("UPDATE task SET run_key = NULL WHERE run_key = :runKey")
    suspend fun releaseRunKey(runKey: String)

    @Query("SELECT * FROM task_event WHERE conversation_id = :conversationId ORDER BY seq")
    fun observeEvents(conversationId: String): Flow<List<TaskEventEntity>>

    /** Every task with its origin and the payload of its last event (null when it has none). */
    @Query(
        "SELECT t.id AS task_id, t.conversation_id AS conversation_id, t.workspace_id AS workspace_id, t.origin AS origin, " +
            "t.max_llm_calls AS max_llm_calls, t.kind AS kind, " +
            "t.model_provider_id AS model_provider_id, t.model_id AS model_id, " +
            "(SELECT e.payload FROM task_event e WHERE e.conversation_id = t.conversation_id AND e.task_id = t.id " +
            "ORDER BY e.seq DESC LIMIT 1) AS last_payload FROM task t",
    )
    suspend fun taskLastEvents(): List<TaskLastEventRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProvider(config: ProviderConfigEntity)

    @Transaction
    suspend fun saveProvider(config: ProviderConfigEntity) {
        val previous = provider(config.id)
        upsertProvider(
            if (previous == null) config else config.copy(backupRank = previous.backupRank, backupModelId = previous.backupModelId),
        )
    }

    @Query("UPDATE provider_config SET backup_rank = NULL, backup_model_id = NULL WHERE backup_rank IS NOT NULL OR backup_model_id IS NOT NULL")
    suspend fun clearBackups()

    @Query("UPDATE provider_config SET backup_rank = :rank, backup_model_id = :modelId WHERE id = :providerId")
    suspend fun setBackup(providerId: String, modelId: String, rank: Int): Int

    @Transaction
    suspend fun setBackups(backups: List<BackupModel>) {
        clearBackups()
        backups.forEachIndexed { rank, backup ->
            check(setBackup(backup.providerId, backup.modelId, rank) == 1)
        }
    }

    @Query("DELETE FROM model_profile WHERE provider_id = :providerId")
    suspend fun deleteModels(providerId: String)

    @Query("DELETE FROM provider_config WHERE id = :id")
    suspend fun deleteProviderRow(id: String)

    @Query("DELETE FROM active_model WHERE id = 1")
    suspend fun deleteActive()

    /** Rows and chat choice change together: the choice never points at a provider that is gone. */
    @Transaction
    suspend fun deleteProvider(id: String, replacement: ActiveModelEntity?) {
        deleteModels(id)
        deleteProviderRow(id)
        if (active()?.providerId == id) {
            if (replacement != null) upsertActive(replacement) else deleteActive()
        }
    }

    @Query("SELECT * FROM provider_config ORDER BY rowid")
    suspend fun providers(): List<ProviderConfigEntity>

    @Query("SELECT * FROM provider_config WHERE id = :id")
    suspend fun provider(id: String): ProviderConfigEntity?

    /** REPLACE re-inserts the row, so `rowid` order is the order models were last saved. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertModel(model: ModelProfileEntity)

    @Query("SELECT * FROM model_profile WHERE provider_id = :providerId AND model_id = :modelId")
    suspend fun savedModel(providerId: String, modelId: String): ModelProfileEntity?

    @Transaction
    suspend fun saveModel(model: ModelProfileEntity) {
        val previous = savedModel(model.providerId, model.modelId)
        upsertModel(
            model.copy(
                supportsTools = if (previous?.supportsTools == TOOLS_REJECTED) TOOLS_REJECTED
                    else model.supportsTools ?: previous?.supportsTools,
                contextLimit = model.contextLimit ?: previous?.contextLimit,
                learnedContextLimit = model.learnedContextLimit ?: previous?.learnedContextLimit,
                manualContextLimit = model.manualContextLimit ?: previous?.manualContextLimit,
                supportsImages = if (previous?.supportsImages == IMAGES_REJECTED) IMAGES_REJECTED
                    else model.supportsImages ?: previous?.supportsImages,
                maxOutputTokens = model.maxOutputTokens ?: previous?.maxOutputTokens,
            ),
        )
    }

    @Query(
        """UPDATE model_profile
           SET supports_tools = CASE WHEN supports_tools = $TOOLS_REJECTED THEN supports_tools
                                     ELSE COALESCE(:toolSupport, supports_tools) END,
               context_limit = COALESCE(:contextLimit, context_limit),
               supports_images = CASE WHEN supports_images = $IMAGES_REJECTED THEN supports_images
                                      ELSE COALESCE(:imageSupport, supports_images) END,
               max_output_tokens = COALESCE(:maxOutputTokens, max_output_tokens)
           WHERE provider_id = :providerId AND model_id = :modelId""",
    )
    suspend fun updateModelMetadata(
        providerId: String,
        modelId: String,
        toolSupport: Int?,
        contextLimit: Int?,
        imageSupport: Int?,
        maxOutputTokens: Int?,
    )

    @Query("UPDATE model_profile SET supports_tools = $TOOLS_REJECTED WHERE provider_id = :providerId AND model_id = :modelId")
    suspend fun rejectTools(providerId: String, modelId: String)

    @Query("UPDATE model_profile SET supports_images = $IMAGES_REJECTED WHERE provider_id = :providerId AND model_id = :modelId")
    suspend fun rejectImages(providerId: String, modelId: String)

    /** A new connection drops what was learned about the old one; the user's limit stays. */
    @Query(
        """UPDATE model_profile SET supports_tools = NULL, supports_images = NULL, context_limit = NULL, learned_context_limit = NULL,
               max_output_tokens = NULL
           WHERE provider_id = :providerId""",
    )
    suspend fun clearModelMetadata(providerId: String)

    /** Keeps a smaller learned limit already stored, and never touches a model with a user's limit. */
    @Query(
        """UPDATE model_profile
           SET learned_context_limit = CASE WHEN learned_context_limit IS NULL OR learned_context_limit > :limit
                                            THEN :limit ELSE learned_context_limit END
           WHERE provider_id = :providerId AND model_id = :modelId AND manual_context_limit IS NULL""",
    )
    suspend fun learnContextLimit(providerId: String, modelId: String, limit: Int)

    /** Removing the user's limit removes the learned one too, so the model is back on catalog or default. */
    @Query(
        """UPDATE model_profile
           SET manual_context_limit = :limit,
               learned_context_limit = CASE WHEN :limit IS NULL THEN NULL ELSE learned_context_limit END
           WHERE provider_id = :providerId AND model_id = :modelId""",
    )
    suspend fun setManualContextLimit(providerId: String, modelId: String, limit: Int?)

    @Query("SELECT * FROM model_profile WHERE provider_id = :providerId ORDER BY rowid")
    suspend fun models(providerId: String): List<ModelProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertActive(active: ActiveModelEntity)

    @Query("SELECT * FROM active_model WHERE id = 1")
    suspend fun active(): ActiveModelEntity?

    companion object {
        const val TASK_INSERTED = 0
        const val TASK_MISSING_CONVERSATION = 1
        const val TASK_DUPLICATE_RUN_KEY = 2
    }
}
