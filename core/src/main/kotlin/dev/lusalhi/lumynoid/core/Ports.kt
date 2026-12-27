package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Opaque handle to a secret. Only the integration performing the request should retrieve its value. */
@JvmInline
value class SecretRef(val value: String)

interface SecretPort {
    suspend fun put(ref: SecretRef, secret: String)
    suspend fun get(ref: SecretRef): String?

    /** Removes the secret; a secret that is not there is fine. */
    suspend fun delete(ref: SecretRef)
}

/** Which wire format a provider speaks. The persisted names never change. */
enum class ProviderKind(val wireName: String) {
    OPENAI_COMPATIBLE("openai_compatible"),
    ANTHROPIC("anthropic"),
    ;

    companion object {
        /** Unknown names fall back to OpenAI-compatible, the format every pre-v3 provider uses. */
        fun fromWireName(name: String?): ProviderKind = entries.firstOrNull { it.wireName == name } ?: OPENAI_COMPATIBLE
    }
}

/** One saved provider. The key itself lives behind [apiKey] in the secret store (AD-15). */
data class ProviderConfig(
    val id: String,
    val name: String,
    val presetId: String?,
    val baseUrl: String,
    val apiKey: SecretRef,
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val backupRank: Int? = null,
    val backupModelId: String? = null,
)

/**
 * A model a provider offers. Null metadata means the capability or limit is not yet known. The three limits are kept apart so
 * each rule of AD-30 holds without special cases: [contextLimit] is what the provider's model list says, [learnedContextLimit]
 * what a refusal showed, [manualContextLimit] what the user set.
 */
data class ModelProfile(
    val providerId: String,
    val modelId: String,
    val supportsTools: Boolean? = null,
    val contextLimit: Int? = null,
    val learnedContextLimit: Int? = null,
    val manualContextLimit: Int? = null,
    /** Whether the model takes images: null is not known yet and is tried; false is the catalog's word or a refusal (AD-33). */
    val supportsImages: Boolean? = null,
    /** The most output a reply of this model may have, as the provider's model list says; null is not known (AD-30). */
    val maxOutputTokens: Int? = null,
) {
    /** The limit requests to this model are fitted to (AD-30). */
    val contextWindow: ContextLimit get() = ContextLimit.of(contextLimit, learnedContextLimit, manualContextLimit)
}

enum class ContextLimitSource { MANUAL, LEARNED, CATALOG, DEFAULT }

/**
 * The limit of one model and where it comes from. Only the user's limit replaces the default, and only it may be above
 * [ContextAssembler.DEFAULT_CONTEXT_LIMIT]; a learned or catalog limit counts at most that much (AD-30). [catalogTokens] is the
 * provider's own figure, kept so the screen can say a model allows more than is used.
 */
data class ContextLimit(val tokens: Int, val source: ContextLimitSource, val catalogTokens: Int? = null) {
    companion object {
        /** Values that are not positive count as unknown. */
        fun of(catalog: Int?, learned: Int?, manual: Int?): ContextLimit {
            val provider = catalog?.takeIf { it > 0 }
            val taught = learned?.takeIf { it > 0 }
            val cap = ContextAssembler.DEFAULT_CONTEXT_LIMIT
            return when {
                manual != null && manual > 0 -> ContextLimit(manual, ContextLimitSource.MANUAL, provider)
                taught != null -> ContextLimit(minOf(cap, taught), ContextLimitSource.LEARNED, provider)
                provider != null -> ContextLimit(minOf(cap, provider), ContextLimitSource.CATALOG, provider)
                else -> ContextLimit(cap, ContextLimitSource.DEFAULT)
            }
        }

        /** The smallest limit the user may set. */
        const val MIN_MANUAL = 1_024
    }
}

/** The app-wide primary provider and model. */
data class ActiveModel(val providerId: String, val modelId: String)

/** The saved model to use if this provider is reached as a backup. */
data class BackupModel(val providerId: String, val modelId: String)

/** Persistence of providers, their models and the active choice; owned by `:llm`, stored by `:data`. */
interface ProviderConfigStore {
    suspend fun providers(): List<ProviderConfig>
    suspend fun provider(id: String): ProviderConfig?
    suspend fun save(config: ProviderConfig)

    /**
     * Removes the provider and its saved models in one step. When the chat choice is on [id], it becomes [replacement], or is
     * removed when that is null. Nothing else is touched.
     */
    suspend fun deleteProvider(id: String, replacement: ActiveModel?)

    /** Models of [providerId] in the order they were last saved, oldest first. */
    suspend fun models(providerId: String): List<ModelProfile>
    suspend fun model(providerId: String, modelId: String): ModelProfile?

    /** Saves or re-saves a selection without forgetting existing metadata or a learned rejection. */
    suspend fun saveModel(model: ModelProfile)

    /** Refreshes non-null catalog metadata without replacing learned rejections or changing saved selections. */
    suspend fun updateModelMetadata(model: ModelProfile)

    /** Records a provider rejection for one saved model without changing its context limit. */
    suspend fun rejectTools(providerId: String, modelId: String)

    /** Records that a provider refused images for one saved model, on a refusal text with a known source (AD-33). */
    suspend fun rejectImages(providerId: String, modelId: String)

    /**
     * Clears metadata tied to a previous connection, without changing the saved selections: the catalog limit, the learned limit
     * and the tool and image support. The user's limit stays (AD-30).
     */
    suspend fun clearModelMetadata(providerId: String)

    /** Stores a limit a provider's refusal showed. Keeps a smaller one already stored and never touches a user's limit. */
    suspend fun learnContextLimit(providerId: String, modelId: String, limit: Int)

    /** Stores the user's limit, or with null removes it and the learned limit too, so the model is back on catalog or default. */
    suspend fun setManualContextLimit(providerId: String, modelId: String, limit: Int?)

    suspend fun active(): ActiveModel?
    suspend fun setActive(active: ActiveModel)

    /** Atomically replaces the ordered backup selection without changing the active model. */
    suspend fun setBackups(backups: List<BackupModel>)
}

/**
 * What the user typed on the provider form. A blank [apiKey] on a saved provider means "keep the stored key".
 * The optional [catalog] is the result that offered the current choices for this connection.
 */
data class ProviderDraft(
    val id: String?,
    val presetId: String?,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val makeActive: Boolean = false,
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val catalog: ModelListResult.Models? = null,
)

/** A saved provider as the UI may see it: never the key. */
data class ProviderSummary(
    val id: String,
    val name: String,
    val presetId: String?,
    val baseUrl: String,
    val models: List<String>,
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    /** The limit of each saved model, by model ID (AD-30). */
    val contextLimits: Map<String, ContextLimit> = emptyMap(),
)

data class ProviderOverview(
    val providers: List<ProviderSummary>,
    val active: ActiveModel?,
    val backups: List<BackupModel> = emptyList(),
)

enum class ProviderSaveResult { SAVED, INCOMPLETE }

/** One advertised model, not necessarily saved as a provider's active or backup choice. */
data class CatalogModel(
    val id: String,
    val supportsTools: Boolean? = null,
    val contextLimit: Int? = null,
    val supportsImages: Boolean? = null,
    val maxOutputTokens: Int? = null,
)

sealed interface ModelListResult {
    interface Models : ModelListResult {
        val entries: List<CatalogModel>
    }

    /** No usable list (error, empty, unsupported, or incomplete input): the UI falls back to typing the model. */
    data class Unavailable(val error: LlmError?) : ModelListResult
}

sealed interface ConnectionTestResult {
    data object Success : ConnectionTestResult
    data class Failure(val error: LlmError) : ConnectionTestResult

    /** URL, model or key is missing, so nothing was sent. */
    data object Incomplete : ConnectionTestResult
}

/** The UI's only way to read and write provider settings (AD-23). */
interface ProviderAdminPort {
    suspend fun overview(): ProviderOverview

    /** Saves the provider and its model, or returns [ProviderSaveResult.INCOMPLETE] when a required field is blank. */
    suspend fun save(draft: ProviderDraft): ProviderSaveResult

    suspend fun listModels(draft: ProviderDraft): ModelListResult

    /** Asks a saved provider for its full model list, with its stored key. Unavailable when the provider is gone. */
    suspend fun listModels(providerId: String): ModelListResult

    /**
     * Adds [modelId] to the saved models of [providerId] with what [catalog], the list that offered it, says about it. The
     * app-wide choice and the backups stay. A model that is already saved is left as it is; returns false when the provider is gone.
     */
    suspend fun addModel(providerId: String, modelId: String, catalog: ModelListResult.Models): Boolean

    /** Refreshes quota for a saved provider when supported; observations are published by the router. */
    suspend fun fetchQuota(providerId: String)

    /** Sends one tiny request with the draft's settings; nothing is saved. */
    suspend fun testConnection(draft: ProviderDraft): ConnectionTestResult

    /** Makes [modelId] of [providerId] the app-wide choice from the next message on. */
    suspend fun select(providerId: String, modelId: String)

    /** Saves the ordered backups. Providers must be unique and each model must already be saved. */
    suspend fun setBackups(backups: List<BackupModel>)

    /**
     * Removes a saved provider with its models, backup entry and key; the chat choice moves on if it was on this provider
     * (see [ProviderOverview.activeAfterDeleting]). A provider that is already gone is a no-op; storage errors throw.
     */
    suspend fun delete(providerId: String)

    /**
     * Sets the user's context limit of a saved model, used from the next request on; null goes back to automatic. Returns false
     * for a model that is not saved or a limit below [ContextLimit.MIN_MANUAL].
     */
    suspend fun setContextLimit(providerId: String, modelId: String, limit: Int?): Boolean
}

/** [title] is empty until a message names it; the UI then shows a placeholder. */
data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val lastActivityAt: Long,
    val projectId: String? = null,
    /** The model the user picked for this chat; null follows the app-wide default. */
    val pickedModel: ModelRef? = null,
)

data class Project(
    val id: String,
    val name: String,
    val workspaceId: String,
    val instructions: String,
    val deleting: Boolean = false,
)

/** What a project's rule says about a tool's calls that would need a card (AD-32). No stored rule means Ask. */
@Serializable
enum class ProjectRuleEffect {
    @SerialName("allow") ALLOW,
    @SerialName("block") BLOCK,
}

/** The rule key of the two free shell tools; every other tool's key is its own name (AD-32). */
const val SHELL_RULE_KEY = "shell"

/** The key a project's rule for [toolName] is stored under: `shell_exec` and `shell_process_start` share [SHELL_RULE_KEY]. */
fun ruleKeyOf(toolName: String): String = if (toolName == SHELL_EXEC || toolName == SHELL_PROCESS_START) SHELL_RULE_KEY else toolName

/** One rule of a project (AD-32): a project and a key have at most one. */
data class ProjectToolRule(
    val projectId: String,
    val ruleKey: String,
    val effect: ProjectRuleEffect,
    val createdAt: Long,
)

/** The rules of projects. Read at every check and never cached, so a change counts in the middle of a task (AD-32). */
interface ProjectRulePort {
    /** The rule of [projectId] for [ruleKey], or null for Ask. Throws when storage cannot be read: a failed read is not Ask. */
    suspend fun rule(projectId: String, ruleKey: String): ProjectToolRule?

    /** The rules of one project, in key order. */
    fun observeRules(projectId: String): Flow<List<ProjectToolRule>>

    /** Stores or changes the rule. Returns false, and stores nothing, when the project is missing or being deleted. */
    suspend fun setRule(projectId: String, ruleKey: String, effect: ProjectRuleEffect): Boolean

    /** Removes the rule, so the key asks again. A missing rule is fine. */
    suspend fun removeRule(projectId: String, ruleKey: String)
}

/** Where a goal stands (AD-35). The stored names never change. */
@Serializable
enum class GoalStatus(val wireName: String) {
    /** The runner starts a round after each round, in the goal's chat. A chat has at most one active goal, and so has a project. */
    @SerialName("active") ACTIVE("active"),

    /** Stopped by a problem, by the user's Pause, or by Stop on a round; only the user's Resume goes on. */
    @SerialName("paused") PAUSED("paused"),

    /** The agent reported the goal reached. */
    @SerialName("done") DONE("done"),

    /** The agent reported it cannot go on, or kept answering without a tool; Resume is possible. */
    @SerialName("blocked") BLOCKED("blocked"),

    /** The user ended the goal, or a newer goal replaced it. */
    @SerialName("stopped") STOPPED("stopped"),

    /** All [ProjectGoals.MAX_ROUNDS] rounds were used. */
    @SerialName("limit_reached") LIMIT_REACHED("limit_reached"),
    ;

    /** A goal in this status can still become active again. */
    val isResumable: Boolean get() = this == PAUSED || this == BLOCKED

    companion object {
        /** Null for a name this build does not know. */
        fun fromWireName(name: String?): GoalStatus? = entries.firstOrNull { it.wireName == name }
    }
}

/** Why a goal is not active any more, as far as the app knows; the agent's own words are [ProjectGoal.reason]. The stored names never change. */
enum class GoalCause(val wireName: String) {
    /** The agent called `goal_update`. */
    AGENT_REPORT("agent_report"),

    /** The user paused the goal, or stopped its round. */
    CANCELLED("cancelled"),
    APPROVAL_DECLINED("approval_declined"),
    APPROVAL_EXPIRED("approval_expired"),

    /** The round ended in failure (a provider error, a limit, a broken store). */
    TASK_FAILED("task_failed"),

    /** The next round could not be admitted. */
    NOT_STARTED("not_started"),

    /** The app was closed or killed while the goal was active. */
    APP_RESTARTED("app_restarted"),

    /** Three rounds in a row made no tool call. */
    NO_TOOL_CALLS("no_tool_calls"),
    ROUND_LIMIT("round_limit"),

    /** The user ended the goal, or set another one in its chat. */
    USER_STOPPED("user_stopped"),
    ;

    companion object {
        fun fromWireName(name: String?): GoalCause? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * The goal of a chat (AD-35), in a project or not. [round] is the number of the round that ran last or is queued or running now; a goal starts at 0.
 * The rule of three rounds without a tool call counts only from [countFromRound], the round of the last start or resume, so a
 * resumed goal gets three fresh rounds. [cause] and [reason] say why it is not active.
 */
data class ProjectGoal(
    val id: String,
    /** The project of the goal's chat; null in a plain chat. */
    val projectId: String?,
    val text: String,
    val conversationId: String,
    val status: GoalStatus,
    val round: Int,
    val countFromRound: Int = 1,
    val cause: GoalCause? = null,
    /** What the agent said when it reported the goal done or blocked, at most [ProjectGoals.MAX_REASON_CHARS] characters. */
    val reason: String? = null,
)

/** The next state of a goal in a compare-and-set (AD-35). A null [countFromRound] leaves it as it was. */
data class GoalMove(
    val status: GoalStatus,
    val round: Int,
    val cause: GoalCause? = null,
    val reason: String? = null,
    val countFromRound: Int? = null,
)

/** What creating a goal came to. */
sealed interface GoalCreation {
    data class Created(val goal: ProjectGoal) : GoalCreation

    /** The chat, or another chat of its project, has an active goal already; nothing was stored. */
    data object AlreadyActive : GoalCreation

    /** The chat is missing, or its project is being deleted; nothing was stored. */
    data object Unavailable : GoalCreation
}

/**
 * The goals of chats, read and written through here only (AD-5, AD-35). A chat has at most one [GoalStatus.ACTIVE] goal, and so
 * has a project: its chats share one workspace and one PROGRESS.md.
 */
interface ProjectGoalPort {
    /** The newest goal of the chat [conversationId], or null while it has none. */
    fun observeGoal(conversationId: String): Flow<ProjectGoal?>

    /** The goal [projectId] is busy with: its active one, else its newest paused or blocked one, or null. */
    fun observeOpenGoal(projectId: String): Flow<ProjectGoal?>

    suspend fun goal(goalId: String): ProjectGoal?

    /** Every goal that is [GoalStatus.ACTIVE], in any chat. */
    suspend fun activeGoals(): List<ProjectGoal>

    /** The goals whose chat is one of [conversationIds]. */
    suspend fun goalsOfConversations(conversationIds: Set<String>): List<ProjectGoal>

    /**
     * Stores a new active goal of the chat [conversationId] at round 0 in one step with these checks: the chat exists, its project
     * is not being deleted, and neither has an active goal. A paused or blocked goal of the same chat becomes [GoalStatus.STOPPED].
     */
    suspend fun createGoal(conversationId: String, text: String): GoalCreation

    /** Changes the text of a goal that is active, paused or blocked, and returns whether it did. */
    suspend fun setGoalText(goalId: String, text: String): Boolean

    /**
     * Compare-and-set: changes the goal only while it has [expectedStatus] and [expectedRound], and returns whether it did. A move
     * to [GoalStatus.ACTIVE] from another status is refused while the chat or its project has another active goal. With
     * [expectedText] the goal must also still say that: a decision about one text must not end a goal the user just changed.
     */
    suspend fun transitionGoal(
        goalId: String, expectedStatus: GoalStatus, expectedRound: Int, next: GoalMove, expectedText: String? = null,
    ): Boolean
}

/** The limits of goals (AD-35). */
object ProjectGoals {
    /** Rounds one goal may use; round 256 is the last. */
    const val MAX_ROUNDS = 256

    /** Rounds in a row without a tool call that block a goal. */
    const val MAX_IDLE_ROUNDS = 3

    /** The most Unicode code points of a goal's text. */
    const val MAX_TEXT_CODE_POINTS = 2_000

    /** True when [text] has more than [MAX_TEXT_CODE_POINTS] code points. The caller trims it first and says what to do about it. */
    fun isOverLimit(text: String): Boolean = text.codePointCount(0, text.length) > MAX_TEXT_CODE_POINTS

    /** The most characters of the reason in `goal_update`. */
    const val MAX_REASON_CHARS = 1_000
}

interface ProjectPort : ProjectRulePort, ProjectGoalPort {
    /** Returns null for a blank name. */
    suspend fun create(name: String): Project?
    fun observeAll(): Flow<List<Project>>

    /** Returns false and keeps the old name when [name] is blank or the project is being deleted. */
    suspend fun rename(id: String, name: String): Boolean
    suspend fun saveInstructions(id: String, instructions: String): Boolean

    /**
     * Removes the project and its owned data, or resumes an interrupted deletion.
     * Returns false while a member has unfinished work or cleanup is already running.
     */
    suspend fun delete(id: String): Boolean

    /** Stored instructions of the active project owning [workspaceId]; null when unavailable. */
    suspend fun instructionsForWorkspace(workspaceId: String): String?

    companion object {
        /** The shared storage limit, counted in Unicode code points. */
        const val MAX_INSTRUCTION_CODE_POINTS = 2_000
    }
}

sealed interface ConversationWorkspace {
    data object Plain : ConversationWorkspace
    data class Project(val workspaceId: String, val projectId: String? = null) : ConversationWorkspace
}

/** The scope a task of conversation [conversationId] works in: a plain chat gets its own scratch workspace (AD-27). */
fun ConversationWorkspace.scope(conversationId: String): WorkspaceScope = when (this) {
    ConversationWorkspace.Plain -> WorkspaceScope.ChatScratch(conversationId)
    is ConversationWorkspace.Project -> WorkspaceScope.Project(workspaceId, projectId)
}

/**
 * The plain chats' scratch workspaces (AD-27), implemented by `:userland`. A scratch is created on first need by the tools, never
 * here; the shared package environment (AD-28) is never touched.
 */
interface ChatWorkspacePort {
    /** Removes [conversationId]'s scratch tree. A missing tree is fine; throws when the tree could not be removed. */
    suspend fun delete(conversationId: String)

    /**
     * Lists the scratch trees first, then calls [liveConversationIds] and removes only the listed trees whose ID it does not
     * hold, so a chat created meanwhile is never swept. Best effort: a tree that cannot be removed is left for the next sweep.
     */
    suspend fun sweep(liveConversationIds: suspend () -> Set<String>)
}

/** The UI's only way to read and write conversations (AD-23). Messages are written by `TaskRunner` alone. */
interface ConversationPort {
    /** Creates a conversation titled from [firstMessage], optionally belonging to a project and with a picked model. */
    suspend fun create(firstMessage: String, projectId: String? = null, pickedModel: ModelRef? = null): Conversation

    /** Sets or clears the model picked for chat [id]. Returns false when the chat does not exist. */
    suspend fun setPickedModel(id: String, model: ModelRef?): Boolean

    /**
     * The model picked for chat [id], or null when it follows the default or the chat is gone. Throws when storage cannot be read: a
     * failed read is not the default.
     */
    suspend fun pickedModel(id: String): ModelRef?

    /** Null means the conversation is missing or its project scope is unavailable, not a plain chat. */
    suspend fun workspace(id: String): ConversationWorkspace?

    /** The conversation with the most recent activity. */
    suspend fun latest(): Conversation?

    /** All conversations, most recent activity first. */
    fun observeAll(): Flow<List<Conversation>>

    /** Returns false and keeps the old title when [title] is blank. */
    suspend fun rename(id: String, title: String): Boolean

    /** Removes the conversation and its owned data. Returns false while it has an unfinished task. */
    suspend fun delete(id: String): Boolean
}

data class TaskRequest(
    val origin: Origin,
    val conversationId: String,
    val input: String,
    val runKey: String? = null,
    /** Files the user picked, waiting in the staging folder; the runner places them in the task's workspace on acceptance (AD-33). */
    val attachments: List<StagedAttachment> = emptyList(),
)

/** The limits of attachments, enforced by the app while it copies and again when the files are placed (AD-33). */
object AttachmentLimits {
    const val MAX_FILE_BYTES = 25L * 1024 * 1024
    const val MAX_FILES = 10

    /** The folder of the workspace that holds attached files. */
    const val FOLDER = "attachments"
}

/**
 * A picked file the app copied into its staging folder. [name] is what the picker called it and is never trusted; [location] is
 * the staged file, opaque to `:core`. The size and the media type are the app's own findings.
 */
data class StagedAttachment(
    val name: String,
    val mediaType: String,
    val size: Long,
    val location: String,
    /** The small copy the app made of a picture for the model, or null for a file that is no picture or could not be decoded (AD-33). */
    val image: StagedImage? = null,
)

/** The copy of a picture that models get (AD-33): orientation applied, at most 1,568 px on the long side, JPEG without metadata. */
data class StagedImage(val location: String, val size: Long, val width: Int, val height: Int)

/** Where an image copy is kept, and the limits of what a request carries (AD-33). */
object ImageLimits {
    /** The long side of a copy, in pixels; a smaller picture is never enlarged. */
    const val MAX_SIDE = 1_568

    /** A picture with more pixels than this is attached as a file only. */
    const val MAX_PIXELS = 100_000_000L

    /** Images one request carries, the newest ones. */
    const val MAX_IMAGES = 20

    /** Bytes of images one request carries. */
    const val MAX_BYTES = 15L * 1024 * 1024

    /** Characters per token the context estimate counts. */
    const val CHARS_PER_TOKEN = 4

    /** The tokens a picture of [width] by [height] costs, as `ceil(w/28) × ceil(h/28)` (AD-33). */
    fun tokens(width: Int, height: Int): Int = ((width + 27) / 28) * ((height + 27) / 28)
}

/** An attachment that entered a workspace, with the staged file it came from so it can be given back. */
data class PlacedAttachment(val attachment: Attachment, val staged: StagedAttachment)

/**
 * Keeps the copies of pictures that models get, in the folder of the conversation (AD-19, AD-33). Implemented by `:data`; `:llm` never
 * reads it, `ContextAssembler` is given the bytes.
 */
interface AttachmentBlobPort {
    /** Stores the staged copy and returns its stored form. Throws when it cannot be read or written. */
    suspend fun put(conversationId: String, image: StagedImage): AttachmentImage

    /** The bytes, or null when the copy is missing or damaged. */
    suspend fun read(conversationId: String, image: AttachmentImage): ByteArray?

    /** Removes a copy whose message never committed. A copy that is already gone is fine. */
    suspend fun discard(conversationId: String, image: AttachmentImage)
}

/** Why files could not enter a workspace. */
enum class AttachmentFailure { NOT_A_FOLDER, TOO_BIG, TOO_MANY, UNREADABLE, FAILED }

/** What [AttachmentPort.place] did: all of the files moved, or nothing moved and the reason. */
sealed interface AttachmentPlacement {
    class Placed(val files: List<PlacedAttachment>) : AttachmentPlacement

    /** Nothing was left in the workspace and the staged files are where they were. */
    class Refused(val failure: AttachmentFailure) : AttachmentPlacement
}

/** What [TaskRunner.submit] throws for a refused placement. The message never carries a host path. */
class AttachmentException(val failure: AttachmentFailure, message: String) : Exception(message)

/**
 * Moves staged files into `attachments/` of a task's workspace and back (AD-33), implemented by `:userland` without the Linux
 * runtime. A file never replaces another and a link is never followed.
 */
interface AttachmentPort {
    /**
     * Places all of [files] in [scope] or none: a refusal leaves everything moved back where it was. The placed list is in the
     * order of [files]. A workspace that breaks unexpectedly still throws.
     */
    suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): AttachmentPlacement

    /** Moves placed files back to their staged locations; a file that cannot go back is deleted. Never throws for one file's failure. */
    suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>)
}

/**
 * Keeps large tool outputs in files of the task's workspace, so the model can read what its excerpt leaves out (AD-31). Implemented
 * by `:userland` without the Linux runtime. The files are copies: the log has the whole output, and the agent may change or delete
 * them. A link is never followed.
 */
interface SpillPort {
    /**
     * Writes all of [text] to the file of [callId] and returns its path as commands and the file tools name it, under `/workspace`.
     * Null when it could not be written; nothing is left behind then.
     */
    suspend fun write(scope: WorkspaceScope, conversationId: String, callId: String, text: String): String?

    /**
     * Deletes the files of [conversationId] in [scope] and no other chat's. Nothing to delete is fine, also when a link or a file
     * sits where the folder would be. Throws when the files exist and cannot be deleted, so the caller can try again.
     */
    suspend fun delete(scope: WorkspaceScope, conversationId: String)
}

/** The two files of a project's notes in its workspace (AD-35). Each is at most [ProjectMemoryLimits.NOTE_BYTES] when the app writes it. */
enum class MemoryFile(val fileName: String) {
    /** Lasting facts about the project. */
    MEMORY("MEMORY.md"),

    /** The state of the work. */
    PROGRESS("PROGRESS.md"),
    ;

    companion object {
        /** The file named [name] exactly, or null: no other name is a note. */
        fun fromName(name: String): MemoryFile? = entries.firstOrNull { it.fileName == name }
    }
}

object ProjectMemoryLimits {
    /** The most UTF-8 bytes the app writes to a note, and the most of one that goes into a request. */
    const val NOTE_BYTES = 16 * 1024

    /** The most a note file may hold for the app to read it whole or write over it. */
    const val FILE_BYTES = 256 * 1024
}

/** Why a note cannot be written, or read as notes. */
enum class MemoryRefusal {
    /** The new content is over [ProjectMemoryLimits.NOTE_BYTES] bytes. */
    CONTENT_TOO_BIG,

    /** The file is a link, a folder, has more than one hard link, or is not an ordinary file. */
    NOT_REGULAR,
    NOT_UTF8,

    /** The file is over [ProjectMemoryLimits.FILE_BYTES] bytes. */
    FILE_TOO_LARGE,
    UNREADABLE,
    PROJECT_UNAVAILABLE,
    FAILED,
}

/** What one note file is, read at one moment (AD-35). */
sealed interface MemoryFileState {
    data object Absent : MemoryFileState

    /** An ordinary UTF-8 file of at most [ProjectMemoryLimits.FILE_BYTES] bytes: its whole text, its size and the SHA-256 of its bytes. */
    data class Present(val text: String, val sizeBytes: Long, val sha256: String) : MemoryFileState

    /** An ordinary UTF-8 file over [ProjectMemoryLimits.FILE_BYTES] bytes: only its start, which counts as notes; it is never written. */
    data class TooLarge(val sizeBytes: Long, val head: String) : MemoryFileState

    /** A file that is no notes and is never written. [sha256] is set for an ordinary file within the limit that is not UTF-8. */
    data class Unusable(val reason: MemoryRefusal, val sha256: String? = null) : MemoryFileState
}

/** Both note files of one project. */
data class ProjectMemory(val memory: MemoryFileState, val progress: MemoryFileState) {
    operator fun get(file: MemoryFile): MemoryFileState = if (file == MemoryFile.MEMORY) memory else progress
}

/** What a write to a note came to. */
sealed interface MemoryWrite {
    /** The file now holds the content (or is gone): [before] is what it held, null when it was absent; [sha256] is that of the new bytes, null when deleted. */
    data class Written(val before: String?, val sha256: String?) : MemoryWrite

    /** The file is not the version the writer saw. Nothing was written; [current] is what the file is now, read in the same step. */
    data class Changed(val current: MemoryFileState) : MemoryWrite

    /** Nothing was written, and the file is untouched. */
    data class Refused(val reason: MemoryRefusal) : MemoryWrite
}

/**
 * The only way the app reads and writes `MEMORY.md` and `PROGRESS.md` of a project's workspace (AD-35), implemented by `:userland`
 * without the Linux runtime. The files are the only source of truth. A write is refused when the file is not the version the writer
 * saw, so the agent, the Memory tab, Undo and the shell never overwrite each other unseen.
 */
interface ProjectMemoryPort {
    /** Both files of [projectId], or null when the project is missing or being deleted. Creates nothing. Throws only for a broken store. */
    suspend fun read(projectId: String): ProjectMemory?

    /**
     * Replaces [file] with [content], or deletes it when [content] is null. [expectedSha256] is the SHA-256 of the bytes the writer
     * saw; null means the file must not exist. The project check, the version check and the write are one step, never through a
     * link, and never recreate the workspace of a project that is being deleted.
     */
    suspend fun write(projectId: String, file: MemoryFile, content: String?, expectedSha256: String?): MemoryWrite
}

/** Day of week for [TaskSchedule.Weekly], persisted as snake_case `@SerialName` (AD-16, AD-19). */
@Serializable
enum class ScheduleDayOfWeek(val wireName: String) {
    @SerialName("monday") MONDAY("monday"),
    @SerialName("tuesday") TUESDAY("tuesday"),
    @SerialName("wednesday") WEDNESDAY("wednesday"),
    @SerialName("thursday") THURSDAY("thursday"),
    @SerialName("friday") FRIDAY("friday"),
    @SerialName("saturday") SATURDAY("saturday"),
    @SerialName("sunday") SUNDAY("sunday"),
    ;

    companion object {
        fun fromWireName(name: String): ScheduleDayOfWeek? = entries.firstOrNull { it.wireName == name }
    }
}

/** When a [ScheduledTask] runs (AD-16). Persisted as versioned JSON with snake_case `@SerialName`. */
@Serializable
sealed interface TaskSchedule {
    @Serializable
    @SerialName("once")
    data class Once(
        val triggerAtMillis: Long,
        val zoneId: String,
    ) : TaskSchedule

    @Serializable
    @SerialName("daily")
    data class Daily(
        val hour: Int,
        val minute: Int,
        val zoneId: String,
    ) : TaskSchedule

    @Serializable
    @SerialName("weekly")
    data class Weekly(
        val days: Set<ScheduleDayOfWeek>,
        val hour: Int,
        val minute: Int,
        val zoneId: String,
    ) : TaskSchedule
}

object TaskScheduleJson {
    val json: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
    }

    fun encode(schedule: TaskSchedule): String = json.encodeToString(TaskSchedule.serializer(), schedule)

    fun decode(text: String): TaskSchedule = json.decodeFromString(TaskSchedule.serializer(), text)
}

/** One persisted scheduled task with its dedicated result conversation (AD-16). */
data class ScheduledTask(
    val id: String,
    val prompt: String,
    val schedule: TaskSchedule,
    val conversationId: String,
    val projectId: String? = null,
    val enabled: Boolean = true,
    val nextFireAtMillis: Long? = null,
    val createdAt: Long,
    /** The user let this schedule run any `shell_exec` command without a card (AD-34). Independent of [enabled]. */
    val allowShell: Boolean = false,
)

/**
 * True when an enabled schedule is not currently armed because exact-alarm permission is denied
 * or no next fire timestamp is armed yet (`nextFireAtMillis == null`).
 */
fun ScheduledTask.isPaused(canScheduleExactAlarms: Boolean): Boolean =
    enabled && (!canScheduleExactAlarms || nextFireAtMillis == null)

/** One missed schedule occurrence to execute as a catch-up run (AD-16). */
data class CatchUpRun(
    val scheduleId: String,
    val fireAtMillis: Long,
)

/** Outcome of reconciling and re-arming all enabled schedules (AD-16). */
data class RearmResult(
    val exactAlarmAllowed: Boolean,
    val armedCount: Int,
    val cancelledCount: Int,
    val catchUps: List<CatchUpRun>,
)

/** Persistence of scheduled tasks; owned by `:scheduler`, stored by `:data` (AD-5, AD-19). */
interface ScheduledTaskStore {
    suspend fun insert(task: ScheduledTask)
    suspend fun get(id: String): ScheduledTask?
    suspend fun listEnabled(): List<ScheduledTask>
    suspend fun listForProject(projectId: String): List<ScheduledTask>
    fun observeAll(): Flow<List<ScheduledTask>>
    suspend fun updateEnabled(id: String, enabled: Boolean, nextFireAtMillis: Long?): Boolean
    suspend fun updateSchedule(id: String, schedule: TaskSchedule, nextFireAtMillis: Long?): Boolean
    suspend fun updateDetails(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
        enabled: Boolean,
        nextFireAtMillis: Long?,
        allowShell: Boolean,
    ): Boolean

    suspend fun updateAllowShell(id: String, allowShell: Boolean): Boolean

    suspend fun delete(id: String): Boolean
}

sealed interface ScheduleCreateResult {
    data class Created(
        val task: ScheduledTask,
        val pausedForPermission: Boolean = false,
    ) : ScheduleCreateResult
    data object InvalidInput : ScheduleCreateResult
    data object ProjectUnavailable : ScheduleCreateResult
}

sealed interface ScheduleUpdateResult {
    data class Updated(
        val task: ScheduledTask,
        val pausedForPermission: Boolean = false,
    ) : ScheduleUpdateResult
    data object NotFound : ScheduleUpdateResult
    data object InvalidInput : ScheduleUpdateResult
}

/** The UI's and chat tools' only way to read and manage scheduled tasks (AD-16, AD-23). */
interface SchedulerPort {
    fun canScheduleExactAlarms(): Boolean
    fun observeAll(): Flow<List<ScheduledTask>>
    suspend fun create(
        prompt: String,
        schedule: TaskSchedule,
        projectId: String? = null,
        allowShell: Boolean = false,
    ): ScheduleCreateResult

    /**
     * Replaces the text, the timing, the shell permission and the enabled state in one write (AD-34). A null [allowShell] or
     * [enabled] keeps what is stored at that moment. Anything but [ScheduleUpdateResult.Updated] changed nothing.
     */
    suspend fun update(
        id: String,
        prompt: String,
        schedule: TaskSchedule,
        allowShell: Boolean?,
        enabled: Boolean? = null,
    ): ScheduleUpdateResult

    /** Changes only the shell permission, after the user confirmed it on the Schedules screen (AD-34). The alarm stays as it is. */
    suspend fun setAllowShell(
        id: String,
        allowShell: Boolean,
    ): ScheduleUpdateResult

    suspend fun setEnabled(
        id: String,
        enabled: Boolean,
    ): ScheduleUpdateResult

    suspend fun delete(id: String): Boolean

    suspend fun cancelAndDeleteForProject(projectId: String)

    suspend fun rearmAll(
        updateSystemZone: Boolean = false,
        targetGate: suspend (ScheduledTask) -> Boolean = { true },
    ): RearmResult
}

/** The AI calls one task may make before it gives its best answer (AD-26); a limit the user saved is never changed. */
const val DEFAULT_MAX_LLM_CALLS = 256

/** The task a chat offers once a task reached its limit (AD-26): fixed app text, one task per ended task. */
object ContinueTask {
    const val TEXT = "Continue the task from where it stopped. Do not repeat work that is already done."

    fun runKey(taskId: String) = "continue:$taskId"
}

/** App-wide limits applied when a task is submitted. */
interface TaskSettings {
    suspend fun maxLlmCalls(): Int

    /** Saves a positive limit and returns whether the write succeeded. */
    suspend fun saveMaxLlmCalls(limit: Int): Boolean
}

@Serializable
enum class ApprovalDecision {
    @SerialName("approve") APPROVE,
    @SerialName("deny") DENY,

    /** Approves this call and every later `shell_exec` and `shell_process_start` of the same chat (AD-29). Only valid on a card that offers it. */
    @SerialName("approve_for_conversation") APPROVE_FOR_CONVERSATION,

    /** Approves this call and stores the project's rule ALLOW for its tool (AD-32). Only valid on a card that offers it. */
    @SerialName("approve_for_project") APPROVE_FOR_PROJECT,

    /** Refuses this call, tells the model, lets the task go on, and stores the project's rule BLOCK for its tool (AD-32). Only valid on a card that offers it. */
    @SerialName("block_for_project") BLOCK_FOR_PROJECT,
}

interface ApprovalPort {
    /** Returns true when this decision was recorded for a still-pending, unexpired request. */
    suspend fun resolve(approvalId: String, decision: ApprovalDecision): Boolean

    /** Ends the chat's shell grant at once (AD-29). Plain and non-suspending, so it is safe from any caller. */
    fun revokeConversationGrant(conversationId: String)
}

/** Why a background process was stopped. [KILLED_BY_SYSTEM] is a signal death nobody asked for (AD-29). */
enum class StopReason { AGENT, USER, CHAT_DELETED, PROJECT_DELETED, KILLED_BY_SYSTEM }

sealed interface ProcessStatus {
    data object Running : ProcessStatus

    /** The process ended on its own with this exit code. */
    data class Exited(val code: Int) : ProcessStatus

    data class Stopped(val reason: StopReason) : ProcessStatus
}

/** One entry of the background process registry. Only [ProcessStatus.Running] counts toward the limit and holds the foreground service. */
data class BackgroundProcess(
    val processId: String,
    val conversationId: String,
    val scope: WorkspaceScope,
    val command: String,
    /** The working folder as the guest sees it, for example `/workspace`. */
    val cwd: String,
    /** The port the process was declared to listen on; a declaration, not a check. */
    val port: Int?,
    val startedAtMillis: Long,
    val status: ProcessStatus,
)

/**
 * The registry of background processes the agent started (AD-29), kept in memory by `:userland`. The UI reads and stops
 * processes only through this port. Stopping sends SIGTERM to the process group and SIGKILL after a grace period, and a
 * process that already ended is left alone.
 */
interface BackgroundProcessPort {
    val processes: StateFlow<List<BackgroundProcess>>

    suspend fun stop(processId: String, reason: StopReason)
    suspend fun stopAll(reason: StopReason)
    suspend fun stopFor(conversationId: String, reason: StopReason)

    /**
     * Refuses every new start for [conversationId] until [unblockStarts] (a conversation is being deleted). Plain and
     * non-suspending, so it is safe inside the admission gate (AD-27). It stops nothing that already runs.
     */
    fun blockStarts(conversationId: String)

    /** Lifts [blockStarts]. The delete paths call it when they end, whether the delete succeeded, was refused as busy, or failed. */
    fun unblockStarts(conversationId: String)

    /** Drops the ended entries of [conversationId] from [processes] and deletes their log files. Running ones are left alone. */
    suspend fun forget(conversationId: String)

    /**
     * The last 8 KiB of the process's output as text, host paths redacted the way the tool does. Never starts or ends inside
     * a UTF-8 character. Null when the process is not [conversationId]'s, or its log is gone.
     */
    suspend fun logTail(conversationId: String, processId: String): String?
}

/** The port when the Linux runtime is not available (non-arm64): no process ever runs. */
object EmptyBackgroundProcessPort : BackgroundProcessPort {
    override val processes: StateFlow<List<BackgroundProcess>> = MutableStateFlow(emptyList<BackgroundProcess>()).asStateFlow()

    override suspend fun stop(processId: String, reason: StopReason) = Unit
    override suspend fun stopAll(reason: StopReason) = Unit
    override suspend fun stopFor(conversationId: String, reason: StopReason) = Unit
    override fun blockStarts(conversationId: String) = Unit
    override fun unblockStarts(conversationId: String) = Unit
    override suspend fun forget(conversationId: String) = Unit
    override suspend fun logTail(conversationId: String, processId: String): String? = null
}

/** What a task row says the task is, so a restart can rebuild it (AD-22). The persisted names never change. */
enum class TaskKind(val wireName: String) {
    /** A task of a conversation: a user message, a model turn per request. */
    CONVERSATION("conversation"),

    /** The Skills screen's install of a staged plan: no user message, no model turn. */
    SKILL_INSTALL("skill_install"),
    ;

    companion object {
        /** Null for a name this build does not know, and for a row written before the kind was stored. */
        fun fromWireName(name: String?): TaskKind? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * A task that has no terminal event yet: a crash or kill cut it off, or it never started. [workspaceId], [maxLlmCalls] and
 * [kind] are what the task row stored; each is null for a row that did not (a task from before they were stored, or a plain
 * chat's task, which has no workspace ID).
 */
data class UnfinishedTask(
    val taskId: String,
    val conversationId: String,
    val origin: Origin = Origin.User,
    val workspaceId: String? = null,
    val maxLlmCalls: Int? = null,
    val kind: TaskKind? = null,
    /** The model picked for the chat when the task was admitted; null for a task that follows the app-wide default. */
    val model: ModelRef? = null,
)

/** Event log storage. Only [TaskRunner] may call the write functions (AD-4, AD-5). */
interface EventRepository {
    /**
     * Persists a task row. Returns false when [request.runKey] was already recorded (AD-16);
     * throws when the conversation is missing. [maxLlmCalls], [kind] and [model] are stored with the row so that a task waiting
     * for approval can be rebuilt after a restart (AD-22); null stores nothing.
     */
    suspend fun createTask(
        taskId: String,
        request: TaskRequest,
        at: Long,
        workspaceId: String?,
        maxLlmCalls: Int? = null,
        kind: TaskKind? = null,
        model: ModelRef? = null,
    ): Boolean
    /** Tool, approval and retry audit events must be stored before returning; throw if the conversation is gone. */
    suspend fun append(conversationId: String, event: TaskEvent)
    fun observe(conversationId: String): Flow<List<TaskEvent>>

    /** Read-only snapshot of the conversation's events in log order, for building context. */
    suspend fun history(conversationId: String): List<TaskEvent>

    /**
     * Tasks with no events or whose last event is nonterminal ([TaskEvent.needsRecovery]), with what their row stored. Finished,
     * failed, cancelled and [TaskEvent.Unknown]-ending tasks are not listed. At start [TaskRunner] restores the ones whose last
     * event is an unanswered approval request and ends the others (AD-22).
     */
    suspend fun unfinishedTasks(): List<UnfinishedTask>
}
