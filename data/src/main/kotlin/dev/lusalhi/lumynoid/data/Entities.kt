package dev.lusalhi.lumynoid.data

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey

@Entity(tableName = "project", indices = [Index("workspace_id", unique = true)])
internal data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String,
    val instructions: String,
    @ColumnInfo(defaultValue = "0") val deleting: Boolean = false,
)

/** One rule of a project for a tool key (AD-32). Deleted with the project; never written for a project being deleted. */
@Entity(tableName = "project_tool_rule", primaryKeys = ["project_id", "rule_key"])
internal data class ProjectToolRuleEntity(
    @ColumnInfo(name = "project_id") val projectId: String,
    @ColumnInfo(name = "rule_key") val ruleKey: String,
    /** `allow` or `block`, the names [dev.lusalhi.lumynoid.core.ProjectRuleEffect] has in the event log. */
    val effect: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

/** One goal of a chat (AD-35). Rows are kept after the goal ends; they go with the chat or its project. */
@Entity(
    tableName = "project_goal",
    indices = [Index("project_id"), Index("conversation_id")],
)
internal data class ProjectGoalEntity(
    @PrimaryKey val id: String,
    /** The project of the goal's chat, or null for a plain chat. */
    @ColumnInfo(name = "project_id") val projectId: String?,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    val text: String,
    /** The [dev.lusalhi.lumynoid.core.GoalStatus] wire name. */
    val status: String,
    val round: Int,
    @ColumnInfo(name = "count_from_round") val countFromRound: Int,
    /** The [dev.lusalhi.lumynoid.core.GoalCause] wire name, or null. */
    val cause: String?,
    val reason: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

/** What [LumynoidDao.createGoalAtomically] did. */
internal sealed interface GoalCreateResult {
    data class Created(val goal: ProjectGoalEntity) : GoalCreateResult
    data object ActiveExists : GoalCreateResult
    data object Unavailable : GoalCreateResult
}

@Entity(
    tableName = "conversation",
    foreignKeys = [ForeignKey(entity = ProjectEntity::class, parentColumns = ["id"], childColumns = ["project_id"])],
    indices = [Index("project_id")],
)
internal data class ConversationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    // Empty until the first message names the conversation; v3 rows are backfilled by MIGRATION_3_4.
    @ColumnInfo(defaultValue = "") val title: String = "",
    @ColumnInfo(name = "project_id") val projectId: String? = null,
    @ColumnInfo(name = "legacy_workspace_pending", defaultValue = "0") val legacyWorkspacePending: Boolean = false,
    /** The provider and model picked for this chat; both null follows the app-wide default. */
    @ColumnInfo(name = "model_provider_id") val modelProviderId: String? = null,
    @ColumnInfo(name = "model_id") val modelId: String? = null,
)

/** A conversation with its computed last activity (last event, else creation). */
internal data class ConversationRow(
    val id: String,
    val title: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "last_activity_at") val lastActivityAt: Long,
    @ColumnInfo(name = "project_id") val projectId: String?,
    @ColumnInfo(name = "model_provider_id") val modelProviderId: String?,
    @ColumnInfo(name = "model_id") val modelId: String?,
)

internal data class PickedModelRow(
    @ColumnInfo(name = "model_provider_id") val providerId: String?,
    @ColumnInfo(name = "model_id") val modelId: String?,
)

internal data class ConversationWorkspaceRow(
    @ColumnInfo(name = "project_id") val projectId: String?,
    @ColumnInfo(name = "workspace_id") val workspaceId: String?,
    @ColumnInfo(name = "legacy_workspace_pending") val legacyWorkspacePending: Boolean,
)

@Entity(
    tableName = "task",
    indices = [Index("run_key", unique = true)],
)
internal data class TaskEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String?,
    val origin: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "run_key") val runKey: String? = null,
    /** The task's AI call limit when it was created; null for a row from before it was stored (AD-22). */
    @ColumnInfo(name = "max_llm_calls") val maxLlmCalls: Int? = null,
    /** [dev.lusalhi.lumynoid.core.TaskKind.wireName]; null for a row from before it was stored (AD-22). */
    val kind: String? = null,
    /** The provider and model picked for the chat when the task was created; both null for a task that follows the app-wide default. */
    @ColumnInfo(name = "model_provider_id") val modelProviderId: String? = null,
    @ColumnInfo(name = "model_id") val modelId: String? = null,
)

@Entity(
    tableName = "scheduled_task",
    foreignKeys = [
        ForeignKey(entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["conversation_id"]),
        ForeignKey(entity = ProjectEntity::class, parentColumns = ["id"], childColumns = ["project_id"]),
    ],
    indices = [
        Index("conversation_id", unique = true),
        Index("project_id"),
    ],
)
internal data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val prompt: String,
    @ColumnInfo(name = "schedule_json") val scheduleJson: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "project_id") val projectId: String? = null,
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
    @ColumnInfo(name = "next_fire_at_millis") val nextFireAtMillis: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** The schedule may run any shell command without a card; only the user turns it on (AD-34). */
    @ColumnInfo(name = "allow_shell", defaultValue = "0") val allowShell: Boolean = false,
)

/** One row per [dev.lusalhi.lumynoid.core.TaskEvent]; `payload` is the versioned JSON (AD-19). */
@Entity(
    tableName = "task_event",
    indices = [Index("conversation_id", "seq"), Index("id", unique = true)],
)
internal data class TaskEventEntity(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val id: String,
    @ColumnInfo(name = "task_id") val taskId: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    val at: Long,
    val payload: String,
)

/** A task with its serialized origin and the payload of its last event; [lastPayload] is null when it has no event. */
internal data class TaskLastEventRow(
    @ColumnInfo(name = "task_id") val taskId: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String?,
    val origin: String,
    @ColumnInfo(name = "max_llm_calls") val maxLlmCalls: Int?,
    val kind: String?,
    @ColumnInfo(name = "model_provider_id") val modelProviderId: String?,
    @ColumnInfo(name = "model_id") val modelId: String?,
    @ColumnInfo(name = "last_payload") val lastPayload: String?,
)

@Entity(tableName = "provider_config")
internal data class ProviderConfigEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "preset_id") val presetId: String?,
    @ColumnInfo(name = "base_url") val baseUrl: String,
    @ColumnInfo(name = "secret_ref") val secretRef: String,
    // Providers saved before v3 all speak the OpenAI-compatible format.
    @ColumnInfo(defaultValue = "openai_compatible") val kind: String = "openai_compatible",
    @ColumnInfo(name = "backup_rank") val backupRank: Int? = null,
    @ColumnInfo(name = "backup_model_id") val backupModelId: String? = null,
)

// The existing nullable INTEGER uses -1 for a learned rejection, separate from a catalog's 0.
internal const val TOOLS_REJECTED = -1

// The same column holds a learned refusal of images as -1, apart from a catalog's 0 (AD-33).
internal const val IMAGES_REJECTED = -1

@Entity(tableName = "model_profile", primaryKeys = ["provider_id", "model_id"])
internal data class ModelProfileEntity(
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "supports_tools") val supportsTools: Int?,
    /** What the provider's model list says; a catalog refresh replaces it. */
    @ColumnInfo(name = "context_limit") val contextLimit: Int? = null,
    /** What a provider's refusal showed (AD-30); a catalog refresh never replaces it. */
    @ColumnInfo(name = "learned_context_limit") val learnedContextLimit: Int? = null,
    /** What the user set; only the user changes it. */
    @ColumnInfo(name = "manual_context_limit") val manualContextLimit: Int? = null,
    /** 1 the catalog says the model takes images, 0 it says it does not, [IMAGES_REJECTED] a refusal showed it; null is not known. */
    @ColumnInfo(name = "supports_images") val supportsImages: Int? = null,
    /** What the provider's model list says a reply may have (AD-30); a catalog refresh replaces it, a new connection clears it. */
    @ColumnInfo(name = "max_output_tokens") val maxOutputTokens: Int? = null,
)

/** At most one row (`id = 1`): the provider and model every message uses. */
@Entity(tableName = "active_model")
internal data class ActiveModelEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "model_id") val modelId: String,
)
