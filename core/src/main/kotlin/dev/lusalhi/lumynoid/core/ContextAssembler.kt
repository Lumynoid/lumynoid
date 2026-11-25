package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal sealed interface ContextContributor {
    class Pinned(val instructions: LlmMessage?) : ContextContributor
    class Trimmable(val turns: List<ContextTurn>, val current: ContextTurn) : ContextContributor
}

class ContextAssembler private constructor(
    private val pinned: ContextContributor.Pinned,
    private val history: ContextContributor.Trimmable,
) {
    internal fun appendToCurrent(event: TaskEvent, message: LlmMessage) = history.current.append(event, message)

    internal fun assemble(
        request: ContextRequest,
        contextLimit: Int,
        transcript: ((LlmMessage) -> LlmMessage)?,
    ): LlmRequest? {
        // Round down to whole prompt tokens before converting back to characters.
        var remaining = (contextLimit * 4L / 5) * 4
        val current = history.current.currentMessages.forRequest(transcript)
        val additionalResults = request.additionalResults.forRequest(transcript)
        // A tools-free adapter may embed structured tool data as literal JSON in the prompt.
        val measureToolHistoryAsText = request.tools.isEmpty() && transcript == null
        remaining -= current.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= additionalResults.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= request.tools.sumOf(ToolDefinition::estimatedChars)
        remaining -= pinned.instructions?.estimatedChars() ?: 0
        remaining -= request.instruction?.estimatedChars() ?: 0
        if (remaining < 0) return null

        var retained: ArrayDeque<List<LlmMessage>>? = null
        for (index in history.turns.indices.reversed()) {
            val messages = history.turns[index].messages.forRequest(transcript)
            remaining -= messages.sumOf { it.estimatedChars(measureToolHistoryAsText) }
            if (remaining < 0) break
            val kept = retained ?: ArrayDeque<List<LlmMessage>>().also { retained = it }
            kept.addFirst(messages)
        }
        val messages = buildList {
            request.instruction?.let { add(it) }
            pinned.instructions?.let { add(it) }
            retained?.forEach { addAll(it) }
            addAll(current)
            addAll(additionalResults)
        }
        return LlmRequest(messages, request.tools, request.requireCompleteText, request.maxAttempts)
    }

    companion object {
        const val DEFAULT_CONTEXT_LIMIT = 32_000

        /** Capture only this conversation, stopping before user messages queued behind this task. */
        fun capture(history: List<TaskEvent>, taskId: String, instructions: String? = null): ContextRequest {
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
                ContextContributor.Pinned(instructions?.takeIf { it.isNotBlank() }?.let { LlmMessage(Role.SYSTEM, it) }),
                ContextContributor.Trimmable(turns.values.filter { it.completed }, current),
            )
            return ContextRequest(snapshot)
        }
    }
}

// Keep the original tool outcomes available here for per-result truncation policies.
internal class ContextTurn(private val user: TaskEvent.UserMessage) {
    private var answer: TaskEvent.AssistantMessage? = null
    private var unsuccessful = false
    private var tools: ToolRounds? = null
    val completed get() = answer != null && !unsuccessful

    val messages: List<LlmMessage> by lazy { project(includeAnswer = true) }
    val currentMessages: List<LlmMessage> get() = mutableCurrentMessages()
    private var currentProjection: MutableList<LlmMessage>? = null

    fun append(event: TaskEvent, message: LlmMessage) {
        val messages = mutableCurrentMessages()
        record(event)
        messages += message
    }

    private fun mutableCurrentMessages(): MutableList<LlmMessage> =
        currentProjection ?: project(includeAnswer = false).also { currentProjection = it }

    private fun project(includeAnswer: Boolean): MutableList<LlmMessage> =
        ArrayList<LlmMessage>().apply {
            add(LlmMessage(Role.USER, user.text))
            tools?.let { rounds ->
                for (request in rounds.requests) {
                    if (request.calls.isEmpty() || request.calls.any { it.call.id !in rounds.results }) continue
                    add(request.toLlmMessage())
                    for ((call) in request.calls) add(rounds.results.getValue(call.id).toLlmMessage())
                }
            }
            if (includeAnswer) answer?.let { add(LlmMessage(Role.ASSISTANT, it.text)) }
        }

    fun record(event: TaskEvent) {
        when (event) {
            is TaskEvent.AssistantMessage -> answer = event
            is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> unsuccessful = true
            is TaskEvent.ToolCallRequested -> {
                val rounds = tools ?: ToolRounds().also { tools = it }
                rounds.requests += event
            }
            is TaskEvent.ToolResult -> tools?.results?.putIfAbsent(event.callId, event)
            else -> Unit
        }
    }

    private class ToolRounds {
        val requests = mutableListOf<TaskEvent.ToolCallRequested>()
        val results = mutableMapOf<String, TaskEvent.ToolResult>()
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
    LlmMessage(Role.ASSISTANT, assistantText, toolCalls = calls.map { it.call })

internal fun TaskEvent.ToolResult.toLlmMessage(): LlmMessage =
    LlmMessage(Role.TOOL, TruncationPolicy.forModel(outcome), toolCallId = callId)

/** A conversation is titled by its first user message; no LLM call is involved. */
object ConversationTitle {
    const val MAX_LENGTH = 60

    /** First non-blank line, whitespace collapsed, cut to [MAX_LENGTH] characters plus an ellipsis. Empty when blank. */
    fun from(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        val collapsed = line.replace(Regex("\\s+"), " ")
        return if (collapsed.length > MAX_LENGTH) collapsed.take(MAX_LENGTH).trimEnd() + "…" else collapsed
    }
}
