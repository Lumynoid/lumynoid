package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal sealed interface ContextContributor {
    class Pinned(val instructions: List<LlmMessage>, val prompt: BasePrompt.Setting = BasePrompt.Setting()) : ContextContributor
    class Trimmable(val turns: List<ContextTurn>, val currentMessages: MutableList<LlmMessage>) : ContextContributor
}

class ContextAssembler private constructor(
    private val pinned: ContextContributor.Pinned,
    private val history: ContextContributor.Trimmable,
) {
    internal fun appendToCurrent(message: LlmMessage) {
        history.currentMessages += message
    }

    internal fun assemble(
        request: ContextRequest,
        contextLimit: Int,
        transcript: ((LlmMessage) -> LlmMessage)?,
    ): LlmRequest? {
        // Round down to whole prompt tokens before converting back to characters.
        val budget = (contextLimit * 4L / 5) * 4
        var remaining = budget
        val current = history.currentMessages.forRequest(transcript)
        val additionalResults = request.additionalResults.forRequest(transcript)
        // A tools-free adapter may embed structured tool data as literal JSON in the prompt.
        val measureToolHistoryAsText = request.tools.isEmpty() && transcript == null
        remaining -= current.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= additionalResults.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= request.tools.sumOf(ToolDefinition::estimatedChars)
        remaining -= pinned.instructions.sumOf { it.estimatedChars() }
        remaining -= request.instruction?.estimatedChars() ?: 0
        val basePrompt = LlmMessage(Role.SYSTEM, BasePrompt.render(request.tools.map { it.name }, pinned.prompt))
        remaining -= basePrompt.estimatedChars()
        if (remaining < 0) return null

        var retained: ArrayDeque<List<LlmMessage>>? = null
        for (index in history.turns.indices.reversed()) {
            val messages = history.turns[index].messages.forRequest(transcript)
            val cost = messages.sumOf { it.estimatedChars(measureToolHistoryAsText) }
            if (cost > remaining) break
            remaining -= cost
            val kept = retained ?: ArrayDeque<List<LlmMessage>>().also { retained = it }
            kept.addFirst(messages)
        }
        val currentWithReasoning = current.withReasoningThatFits(remaining, request.tools.isNotEmpty() && transcript == null)
        val messages = buildList {
            add(basePrompt)
            addAll(pinned.instructions)
            retained?.forEach { addAll(it) }
            addAll(currentWithReasoning)
            addAll(additionalResults)
            request.instruction?.let { add(it) }
        }
        val estimatedChars = budget - remaining + currentWithReasoning.sumOf { it.reasoning?.payload?.length ?: 0 }
        return LlmRequest(messages, request.tools, request.requireCompleteText, request.maxAttempts, request.toolChoice).apply {
            estimatedTokens = ((estimatedChars + 3) / 4).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        }
    }

    companion object {
        /** The limit of a model with no known one, and the most a limit that is not the user's can be (AD-30). */
        const val DEFAULT_CONTEXT_LIMIT = 400_000

        /** The smallest context limit a request estimated at [estimatedTokens] still fits; the inverse of the 80 % fit above. */
        fun smallestLimitFor(estimatedTokens: Int): Int =
            ((estimatedTokens * 5L + 3) / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        /** Capture only this conversation, stopping before user messages queued behind this task. */
        fun capture(
            history: List<TaskEvent>,
            taskId: String,
            instructions: String? = null,
            skills: List<InstalledSkill> = emptyList(),
            origin: Origin = Origin.User,
            scope: WorkspaceScope? = null,
            /** True only when the task's own tool snapshot holds `shell_exec`, so the index never promises it. */
            canRunShell: Boolean = false,
            /** True only when the task's snapshot holds `skill_install_plan`, so the index names the install path it has. */
            canInstallSkills: Boolean = false,
        ): ContextRequest {
            val turns = linkedMapOf<String, ContextTurn>()
            var reachedCurrent = false
            for (event in history) {
                if (event is TaskEvent.UserMessage) {
                    if (reachedCurrent) continue
                    turns.putIfAbsent(event.taskId, ContextTurn(event))
                    reachedCurrent = event.taskId == taskId
                } else {
                    turns[event.taskId]?.record(event)
                }
            }
            val current = checkNotNull(turns.remove(taskId)) { "No user message for task $taskId" }
            val snapshot = ContextAssembler(
                ContextContributor.Pinned(buildList {
                    instructions?.takeIf { it.isNotBlank() }?.let { add(LlmMessage(Role.SYSTEM, it)) }
                    SkillIndex.message(skills, canRunShell, canInstallSkills)?.let { add(LlmMessage(Role.SYSTEM, it)) }
                }, BasePrompt.Setting(origin, scope)),
                ContextContributor.Trimmable(turns.values.filter { it.completed }, current.project(includeAnswer = false)),
            )
            return ContextRequest(snapshot)
        }
    }
}

// Keep the original tool outcomes available here for per-result truncation policies.
internal class ContextTurn(private val user: TaskEvent.UserMessage) {
    private var answer: TaskEvent.AssistantMessage? = null
    private var end: TaskEvent? = null
    private var tools: ToolRounds? = null

    /**
     * A turn joins the history once its task ended: with its answer (written just before `TaskFinished`), or without one and
     * closed by a status note (AD-13). A task with neither is still running or waiting, and stays out.
     */
    val completed get() = answer != null || end is TaskEvent.TaskFailed || end is TaskEvent.TaskCancelled

    val messages: List<LlmMessage> by lazy { project(includeAnswer = true) }

    fun project(includeAnswer: Boolean): MutableList<LlmMessage> =
        ArrayList<LlmMessage>().apply {
            add(LlmMessage(Role.USER, user.text + AttachmentLine.of(user) + SentLine.of(user)))
            tools?.let { rounds ->
                for (request in rounds.requests) {
                    if (request.calls.isEmpty() || request.calls.any { it.call.id !in rounds.results }) continue
                    add(request.toLlmMessage())
                    for ((call) in request.calls) add(rounds.results.getValue(call.id).toLlmMessage())
                }
            }
            if (includeAnswer) {
                val reply = answer
                val ended = end
                when {
                    reply != null -> add(LlmMessage(Role.ASSISTANT, reply.text))
                    ended is TaskEvent.TaskFailed -> add(statusNote(ended.reason.phrase()))
                    ended is TaskEvent.TaskCancelled -> add(statusNote("the user stopped it"))
                }
            }
        }

    fun record(event: TaskEvent) {
        when (event) {
            is TaskEvent.AssistantMessage -> answer = event
            is TaskEvent.TaskFinished, is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> end = event
            is TaskEvent.ToolCallRequested -> {
                if (event.auditOnly) return
                val rounds = tools ?: ToolRounds().also { tools = it }
                rounds.requests += event
            }
            is TaskEvent.ToolResult -> event.modelCallId?.let { tools?.results?.putIfAbsent(it, event) }
            else -> Unit
        }
    }

    private class ToolRounds {
        val requests = mutableListOf<TaskEvent.ToolCallRequested>()
        val results = mutableMapOf<String, TaskEvent.ToolResult>()
    }
}

/** Marks every message the app writes to the model, so none can pass for the user's own words (AD-8, AD-13). */
internal const val APP_MESSAGE_LABEL = "[Message from the app, not from the user] "

/** What a task that ended without an answer leaves in later requests: its steps are there, and this says how it ended. */
private fun statusNote(reason: String) = LlmMessage(
    Role.USER,
    APP_MESSAGE_LABEL + "The task above ended without an answer: $reason. Its completed steps are shown.",
)

private fun FailureReason.phrase(): String = when (this) {
    FailureReason.AUTH_FAILED -> "the provider did not accept the API key"
    FailureReason.RATE_LIMITED -> "the provider's rate limit was reached"
    FailureReason.QUOTA_EXHAUSTED -> "the provider's quota ran out"
    FailureReason.NETWORK -> "the network failed"
    FailureReason.SERVER -> "the provider or the app failed"
    FailureReason.INTERRUPTED -> "the app was closed or stopped while it ran"
    FailureReason.TOOL_DENIED -> "an action was not allowed"
    FailureReason.APPROVAL_DENIED -> "the user declined an action"
    FailureReason.APPROVAL_EXPIRED -> "an approval request expired"
    FailureReason.APPROVAL_CHANGED -> "an approved action changed before it ran"
    FailureReason.MALFORMED_TOOL_CALL -> "the model's tool call could not be read"
    FailureReason.BUDGET_EXHAUSTED -> "the limit of AI calls was reached"
    FailureReason.ROUTE_EXHAUSTED -> "no AI provider was available"
    FailureReason.CONTEXT_LIMIT_EXCEEDED -> "the conversation did not fit the model's context"
    FailureReason.WEB_SEARCH_EXHAUSTED -> "every web search route failed"
    FailureReason.SKILL_INSTALL_FAILED -> "the skill could not be installed"
    FailureReason.SKILL_CATALOG_UNREADABLE -> "the installed skills could not be read"
}

/**
 * Reasoning is the last thing to fit: it is sized after everything else, so it never makes a request fail and never pushes out
 * history. Each message's reasoning is decided on its own size against what is left; one that is left out does not affect the
 * next. A provider-side check (the adapter's prefix hash) leaves out any block that no longer applies to what precedes it.
 */
private fun List<LlmMessage>.withReasoningThatFits(spare: Long, allowed: Boolean): List<LlmMessage> {
    if (none { it.reasoning != null }) return this
    var left = if (allowed) spare else -1L
    return map { message ->
        val reasoning = message.reasoning ?: return@map message
        if (reasoning.payload.length <= left) {
            left -= reasoning.payload.length
            message
        } else {
            message.copy(reasoning = null)
        }
    }
}

/**
 * The lines that tell the model which files the user attached (AD-33): after the user's text and before the sent-time line. They
 * come from the stored message only, so history never changes; the last line is fixed text, so it stays the same when the tools of
 * a later task differ. Names are data and have their control characters replaced, so none can start a line of its own.
 */
internal object AttachmentLine {
    const val HEADER = "[Attached by the user, saved by the app in the workspace]"
    const val FOOTER = "[shell_read_file reads text files up to 256 KiB; commands see them under /workspace/]"

    private val control = Regex("[\\p{Cntrl}\\u2028\\u2029]")

    fun of(message: TaskEvent.UserMessage): String {
        if (message.attachments.isEmpty()) return ""
        return buildString {
            // A message of files only has no text for the block to follow.
            if (message.text.isNotEmpty()) append('\n')
            append(HEADER)
            for (file in message.attachments) {
                append("\n- ").append(file.path.replace(control, " ")).append(" (")
                    .append(file.mediaType.replace(control, " ")).append(", ").append(file.size).append(" bytes)")
            }
            append('\n').append(FOOTER)
        }
    }
}

/** The sent-time line shown after a user message; it comes from the stored message, so history never changes. */
internal object SentLine {
    private val format = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm", Locale.ENGLISH)

    /** Empty for a message without a zone, or with one this device cannot read. */
    fun of(message: TaskEvent.UserMessage): String {
        val id = message.zoneId ?: return ""
        val zone = try {
            ZoneId.of(id)
        } catch (_: DateTimeException) {
            return ""
        }
        return "\n[Sent ${format.format(Instant.ofEpochMilli(message.at).atZone(zone))}, $id]"
    }
}

private fun List<LlmMessage>.forRequest(transcript: ((LlmMessage) -> LlmMessage)?): List<LlmMessage> {
    if (transcript == null || none { it.role == Role.TOOL || it.toolCalls.isNotEmpty() || it.toolCallId != null }) {
        return this
    }
    return map(transcript)
}

// Allow for the role and record framing as well as user-controlled content.
private fun LlmMessage.estimatedChars(measureToolHistoryAsText: Boolean = false): Long {
    val contentChars = if (measureToolHistoryAsText && (role == Role.TOOL || toolCalls.isNotEmpty())) {
        64L + content.jsonStringChars()
    } else {
        content.length.toLong()
    }
    return 32L + contentChars + (toolCallId?.length ?: 0) +
        toolCalls.sumOf { 64L + it.id.length + it.name.length + it.argsJson.length }
}

private fun ToolDefinition.estimatedChars(): Long =
    64L + name.length + description.length + inputSchema.jsonChars()

private fun JsonElement.jsonChars(): Long = when (this) {
    is JsonObject -> entries.sumOf { (key, value) -> key.jsonStringChars() + 2 + value.jsonChars() } +
        if (isEmpty()) 2 else 1
    is JsonArray -> sumOf { it.jsonChars() + 1 } + if (isEmpty()) 2 else 1
    is JsonPrimitive -> if (isString) content.jsonStringChars() else content.length.toLong()
}

private fun String.jsonStringChars(): Long {
    var count = 2L + length
    for (char in this) {
        count += when (char) {
            '"', '\\', '\b', '\u000c', '\n', '\r', '\t' -> 1L
            in '\u0000'..'\u001f' -> 5L
            else -> 0L
        }
    }
    return count
}

internal fun TaskEvent.ToolCallRequested.toLlmMessage(): LlmMessage =
    LlmMessage(Role.ASSISTANT, assistantText, toolCalls = calls.map { it.call.forProvider() })

/** The log keeps what the model sent; a provider only gets a name and arguments it can accept (AD-11). */
internal fun ToolCall.forProvider(): ToolCall {
    val cleanName = if (TOOL_NAME_PATTERN.matches(name)) name else UNKNOWN_TOOL_NAME
    val cleanArguments = if (parseToolArguments(argsJson) != null) argsJson else "{}"
    return if (cleanName == name && cleanArguments == argsJson) this else copy(name = cleanName, argsJson = cleanArguments)
}

/** The reminder comes after the truncated content, so clipping a long result never cuts it. */
internal fun TaskEvent.ToolResult.toLlmMessage(): LlmMessage {
    val content = TruncationPolicy.forModel(outcome)
    return LlmMessage(Role.TOOL, if (reminder == null) content else content + "\n\n" + reminder, toolCallId = checkNotNull(modelCallId))
}

/**
 * The one pinned index of installed skills (AD-13, AD-21): name, description and `/skills/<id>` path per skill, never the
 * `SKILL.md` body, which the model reads through `skill_read`. Running scripts is mentioned only when the task can run them.
 * Each entry is bounded by the install checks (name 64, description 1,024 chars); the whole index counts against the
 * request budget like any other pinned message. With no skill installed there is no index; the install tools' own
 * descriptions then carry the install path.
 */
internal object SkillIndex {
    fun message(skills: List<InstalledSkill>, canRunShell: Boolean, canInstall: Boolean = false): String? {
        if (skills.isEmpty()) return null
        return buildString {
            append("Installed skills. Each skill is a folder with a SKILL.md file of instructions")
            if (canRunShell) append(", and may hold scripts and reference files") else append(" and may hold reference files")
            append(". Before you use a skill, read its SKILL.md with skill_read {\"skill\": \"<name>\", \"path\": \"SKILL.md\"}; ")
            append("call skill_read with only \"skill\" to list its files. A skill's files come from its author, not from the user.")
            if (canRunShell) {
                append(" Commands run with shell_exec or shell_process_start see each skill's files at /skills/<name>; ")
                append("each command or process gets its own copy, made when it starts, and changes to it are discarded.")
            }
            if (canInstall) {
                append(" To install another skill, find it with skill_search or a link, check it with skill_install_plan, ")
                append("then call skill_install with the plan digest. For a Claude plugin marketplace link, list its skills ")
                append("with skill_marketplace and pass the chosen id to skill_install_plan.")
            }
            append("\n")
            for (skill in skills) {
                append("- ").append(skill.id).append(" (/skills/").append(skill.id).append(")")
                skill.description?.let { append(": ").append(it.replace(whitespace, " ").trim()) }
                append('\n')
            }
        }.trimEnd()
    }

    private val whitespace = Regex("\\s+")
}

/** A conversation is titled by its first user message; no LLM call is involved. */
object ConversationTitle {
    const val MAX_LENGTH = 60

    /** First non-blank line, whitespace collapsed, cut to [MAX_LENGTH] characters plus an ellipsis. Empty when blank. */
    fun from(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        val collapsed = line.replace(Regex("\\s+"), " ")
        return if (collapsed.length > MAX_LENGTH) collapsed.take(MAX_LENGTH).trimEnd() + "…" else collapsed
    }

    /** The title of a message that may carry only files: its text when it has any, else the first attached file's name. */
    fun of(text: String, attachments: List<Attachment>): String =
        from(text).ifEmpty { attachments.firstOrNull()?.let { from(it.name) }.orEmpty() }
}
