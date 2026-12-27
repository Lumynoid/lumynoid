package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.regex.Pattern

/** The `shell_exec` tool's name, shared by the task runner's permissions and the base prompt. */
internal const val SHELL_EXEC = "shell_exec"

/** The `shell_process_start` tool's name; it shares the shell rule key with [SHELL_EXEC] (AD-32). */
internal const val SHELL_PROCESS_START = "shell_process_start"

/** The tool that reaches a service the user connected (AD-38). Its card always shows unless the connector's own settings allow the call. */
const val CONNECTOR_CALL = "connector_call"

/** The tool that lists what a connected service offers (AD-38). */
const val CONNECTOR_TOOLS = "connector_tools"

data class ToolDefinition(val name: String, val description: String, val inputSchema: JsonObject)

@Serializable
data class ToolCall(val id: String, val name: String, val argsJson: String)

/** The tool-name rule of AD-6. A name outside it is never sent back to a provider (AD-11). */
internal val TOOL_NAME_PATTERN = Regex("[a-z][a-z0-9_]{0,63}")

internal const val UNKNOWN_TOOL_NAME = "unknown_tool"

// The tree reader accepts arbitrary bare literals. Check lexical tokens before it checks structure.
private val jsonToken = Pattern.compile(
    """[ \t\r\n]++|[{}\[\],:]|"(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"|""" +
        """(?:null|true|false|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)(?=[ \t\r\n,}\]]|\z)""",
)

/** Parses a complete tool argument document with strict JSON syntax and an object root. */
fun parseToolArguments(text: String): JsonObject? {
    val matcher = jsonToken.matcher(text)
    var offset = 0
    while (offset < text.length) {
        if (!matcher.region(offset, text.length).lookingAt()) return null
        offset = matcher.end()
    }
    return try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
}

@Serializable
data class UiText(val key: String, val args: Map<String, JsonPrimitive> = emptyMap())

@Serializable
enum class RiskAssessment {
    @SerialName("read_only") READ_ONLY,
    @SerialName("local_write") LOCAL_WRITE,
    @SerialName("destructive") DESTRUCTIVE,
    @SerialName("financial") FINANCIAL,
    @SerialName("egress") EGRESS,
    @SerialName("persistent") PERSISTENT,
    @SerialName("denied") DENIED,
}

/**
 * Where a task's workspace tools work (AD-27): a project's shared workspace, or a plain chat's own scratch workspace. `:userland`
 * maps each kind to its own root; a bare ID string is never a workspace address.
 */
sealed interface WorkspaceScope {
    data class Project(val workspaceId: String, val projectId: String? = null) : WorkspaceScope
    data class ChatScratch(val conversationId: String) : WorkspaceScope
}

/** Which scope a tool needs before the registry offers it. */
enum class WorkspaceNeed {
    /** Offered in every task. */
    NONE,

    /** Offered only with a project scope. */
    PROJECT,

    /** Offered with any scope: a project, or a plain chat's scratch workspace. */
    ANY,
}

data class ToolContext(
    val taskId: String,
    val conversationId: String,
    val scope: WorkspaceScope? = null,
) {
    /** The project's workspace ID; null for a plain chat's scratch, so project-only rules never see it. */
    val workspaceId: String? get() = (scope as? WorkspaceScope.Project)?.workspaceId

    /** The project ID; null for a plain chat's scratch. */
    val projectId: String? get() = (scope as? WorkspaceScope.Project)?.projectId
}

/** Releases task-owned tool resources before the runner hands the execution slot to another turn. */
fun interface ToolSessionRelease {
    suspend fun release(context: ToolContext)
}

/** A file published in the tool call's workspace, never a host path. */
@Serializable
data class ToolArtifact(val path: String, val mediaType: String)

/** How model context may shorten a tool result. The log always keeps the whole output. */
@Serializable
enum class TruncationHint {
    /** A JSON object with a file's `content`. The tool reads in parts itself; only an older version's whole-file read is clipped. */
    @SerialName("file_content") FILE_CONTENT,

    /** Plain text. A large one is kept in a workspace file and the model gets its start and end (AD-31). */
    @SerialName("text") TEXT,
}

@Serializable
data class ToolOutcome(
    val output: String,
    val target: String? = null,
    val exitCode: Int? = null,
    val artifacts: List<ToolArtifact> = emptyList(),
    val sourceUrls: List<String> = emptyList(),
    /** Null leaves the output intact until whole-turn budgeting. */
    @SerialName("contextTruncationHint")
    val truncationHint: TruncationHint? = null,
    /** Null when the tool did not record whether its operation succeeded (including legacy results). */
    val succeeded: Boolean? = null,
    /**
     * Set by the app, never by a tool, when [output] is only the excerpt of a large output: the length of the whole output in
     * UTF-16 units. The whole output is then stored apart from the log's row (AD-19, AD-31).
     */
    val fullOutputChars: Int? = null,
    /** What the call changed beyond its text, for the app's card and log (AD-6). Never sent to the model: only [output] is. */
    val effect: ToolEffect? = null,
)

/** A change a tool made that the app shows and can undo. Only a tool of the app sets one. */
@Serializable
sealed interface ToolEffect

/**
 * A project note replaced, created or deleted by the agent (AD-35): the whole text before and after, so the card can show the
 * difference and Undo can write the earlier text back. [file] is a [MemoryFile] name; [before] is null when the call created the
 * file, [after] is null when it deleted it.
 */
@Serializable
@SerialName("memory_change")
data class MemoryChange(val file: String, val before: String?, val after: String?) : ToolEffect

/**
 * A goal the agent proposed and the user approved (AD-35): the goal is stored and active at round 0. The log of the ended task says
 * which task starts round 1.
 */
@Serializable
@SerialName("goal_created")
data class GoalCreated(val goalId: String) : ToolEffect

/**
 * What the agent told with `goal_update` (AD-35): [status] is [GoalStatus.DONE] or [GoalStatus.BLOCKED]. The goal changes only
 * once the round has ended, from this record.
 */
@Serializable
@SerialName("goal_report")
data class GoalReport(val status: GoalStatus, val reason: String) : ToolEffect

/** What the agent told with `schedule_report` (AD-34). The runner stores it as [TaskEvent.ScheduleReported] once the result is stored. */
@Serializable
@SerialName("schedule_report")
data class ScheduleReport(val outcome: ScheduleOutcome, val summary: String) : ToolEffect

/** The page of a `canvas_show` call (AD-36). The runner stores it as [TaskEvent.CanvasShown] and leaves it out of the stored result. */
@Serializable
@SerialName("canvas_show")
data class CanvasShow(val title: String, val html: String, val expects: List<CanvasField>) : ToolEffect

/** The form of a `form_show` call (AD-37). The runner stores it as [TaskEvent.FormShown] and leaves it out of the stored result. */
@Serializable
@SerialName("form_show")
data class FormShow(val title: String, val components: JsonArray, val dataModel: JsonObject) : ToolEffect

interface Tool {
    val name: String
    val description: String
    val inputSchema: JsonObject
    val workspaceNeed: WorkspaceNeed get() = WorkspaceNeed.NONE

    /** Assess current risk without performing the action. Return [RiskAssessment.DENIED] for invalid arguments. */
    fun assess(args: JsonObject): RiskAssessment
    /** Describe the action and its target for approval using the same state as [assess]. */
    fun describe(args: JsonObject): UiText
    suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome

    /**
     * The text the model gets when [assess] says [RiskAssessment.DENIED] for [args], or null for the runner's general one. No I/O:
     * it is read where the call is checked, with the same state as [assess].
     */
    fun deniedText(args: JsonObject): String? = null

    /**
     * True when the user's own setting for what [args] does lets it run without a card (AD-38). Only a connector has such a setting.
     * A project's block still wins. No I/O, with the same state as [assess].
     */
    fun allowedBySetting(args: JsonObject): Boolean = false
}

interface SearchAttemptTool : Tool {
    /** Recheck approval before dispatch, including after a suspending credential read. */
    suspend fun executeApproved(args: JsonObject, requireApproval: () -> Unit): ToolOutcome
}

/**
 * An app-owned search route. Only an explicit technical failure (`succeeded == false`) advances it.
 * The runner checks a bounded sequence of ordered slots. Return null for an unconfigured slot;
 * a selected backup must assess as [RiskAssessment.EGRESS] and keep its exact destination fixed.
 */
interface FallbackTool : SearchAttemptTool {
    fun fallbackAttempt(slot: Int): SearchAttemptTool?
}

/** The approved destination became unavailable after assessment but before sending the request. */
class FallbackDestinationChangedException : Exception()

class SearchApprovalExpiredException : Exception()

data class ToolTask(val context: ToolContext, val request: TaskRequest)

fun interface ToolProvider {
    fun tools(task: ToolTask): List<Tool>
}

class ToolRegistry(private val providers: List<ToolProvider> = emptyList()) {
    internal data class Entry(val definition: ToolDefinition, val tool: Tool)

    /** The tools of one task, sorted by name so the request's tool list and the prompt's list are one list (AD-6). */
    internal fun snapshot(context: ToolContext, request: TaskRequest): Map<String, Entry> {
        if (providers.isEmpty()) return emptyMap()
        return buildMap<String, Entry> {
            val task = ToolTask(context, request)
            val interactive = request.origin !is Origin.Scheduled
            var hiddenNames: MutableSet<String>? = null
            for (provider in providers) {
                for (tool in provider.tools(task)) {
                    val name = tool.name
                    require(TOOL_NAME_PATTERN.matches(name)) { "Invalid tool name: $name" }
                    require(ownerPrefixes.any { name.startsWith(it) }) { "Missing tool owner prefix: $name" }
                    check(name !in this && hiddenNames?.contains(name) != true) { "Duplicate tool name: $name" }
                    val scopeMissing = when (tool.workspaceNeed) {
                        WorkspaceNeed.NONE -> false
                        WorkspaceNeed.PROJECT -> context.scope !is WorkspaceScope.Project
                        WorkspaceNeed.ANY -> context.scope == null
                    }
                    // Scheduled tasks never get the schedule tools or background processes; of the shell they get only `shell_exec` (AD-34).
                    if (scopeMissing || (!interactive && (name.startsWith(SCHEDULE_PREFIX) || name.startsWith(SHELL_PROCESS_PREFIX)))) {
                        val hidden = hiddenNames ?: HashSet<String>().also { hiddenNames = it }
                        hidden.add(name)
                        continue
                    }
                    val schema = JsonObject(tool.inputSchema.mapValues { it.value.detached() })
                    put(name, Entry(ToolDefinition(name, tool.description, schema), tool))
                }
            }
        }.sortedByName()
    }

    private companion object {
        val ownerPrefixes = listOf("shell_", "web_", "skill_", "connector_", SCHEDULE_PREFIX)
        const val SCHEDULE_PREFIX = "schedule_"
        const val SHELL_PROCESS_PREFIX = "shell_process_"
    }
}

internal fun <V> Map<String, V>.sortedByName(): Map<String, V> =
    entries.sortedBy { it.key }.associateTo(LinkedHashMap(size)) { it.key to it.value }

private fun JsonElement.detached(): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { it.value.detached() })
    is JsonArray -> JsonArray(map { it.detached() })
    is JsonPrimitive -> this
}
