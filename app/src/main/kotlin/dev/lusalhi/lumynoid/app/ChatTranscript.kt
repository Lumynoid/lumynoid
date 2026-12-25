package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.ToolOutputLimits
import java.time.Instant
import java.util.Locale

/*
 * The text file of an exported chat, made for a bug report. Pure Kotlin, no android.*, so every rule here runs in JVM tests.
 *
 * It is written in English like the crash report, because the reader is whoever looks into the bug. Unlike the crash report it does
 * hold what the user and the model wrote, so it only ever leaves the phone by the user's own tap, after a sheet that says so.
 */

/** What the export says about the chat besides its events. */
internal class TranscriptInfo(
    val env: CrashEnv,
    val exportedAtMillis: Long,
    val conversationId: String,
    val title: String,
    /** Provider names by ID; the log itself holds only the IDs. */
    val providerNames: Map<String, String>,
)

/**
 * The whole chat in the order of its log: messages and answers in full, tool arguments and outputs shortened when they are long, and
 * how each task ended. Text that looks like a key is hidden everywhere ([hideKeys]).
 */
internal fun chatTranscript(info: TranscriptInfo, events: List<TaskEvent>): String = buildString {
    append("Lumynoid chat export\n")
    append("App: ").append(info.env.appVersion).append('\n')
    append("Android: ").append(info.env.androidVersion).append('\n')
    append("Device: ").append(info.env.deviceModel).append('\n')
    append("Exported: ").append(Instant.ofEpochMilli(info.exportedAtMillis)).append('\n')
    append("Chat: ").append(info.conversationId).append('\n')
    if (info.title.isNotBlank()) append("Title: ").append(hideKeys(info.title)).append('\n')
    append("Text that looks like a key or password is replaced with ").append(HIDDEN)
    append(". Other private details can remain, so read this file before you share it.\n")

    // Calls are numbered in the order they were asked for, so a result can be matched to its call without long IDs.
    val calls = mutableMapOf<Pair<String, String>, String>()
    fun callLabel(taskId: String, callId: String, name: String = "unknown tool") =
        calls.getOrPut(taskId to callId) { "${calls.size + 1} ($name)" }

    fun entry(event: TaskEvent, heading: String, body: String = "") {
        append("\n== ").append(Instant.ofEpochMilli(event.at)).append(' ').append(hideKeys(heading)).append('\n')
        if (body.isNotBlank()) append(hideKeys(body).trimEnd()).append('\n')
    }

    for (event in events) {
        when (event) {
            is TaskEvent.TaskQueued -> Unit
            is TaskEvent.UserMessage -> entry(
                event, event.origin.label(),
                (listOf(event.text) + event.attachments.map { "[Attached: ${it.name}, ${it.mediaType}, ${it.size} bytes]" })
                    .filter { it.isNotEmpty() }.joinToString("\n"),
            )
            is TaskEvent.AssistantMessage -> entry(
                event,
                "Answer" + noteOf("without tools".takeIf { event.textOnlyFallback }, "images left out".takeIf { event.imagesLeftOut }),
                event.text,
            )
            is TaskEvent.ToolCallRequested -> {
                if (event.assistantText.isNotBlank()) entry(event, "Answer", event.assistantText)
                for (requested in event.calls) {
                    val call = requested.call
                    entry(
                        event,
                        "Tool call " + callLabel(event.taskId, call.id, call.name) + noteOf("denied".takeIf { call.id in event.deniedCallIds }),
                        shortened(call.argsJson),
                    )
                }
            }
            is TaskEvent.ToolResult -> {
                val outcome = event.outcome
                val status = when (outcome.succeeded) {
                    true -> "succeeded"
                    false -> "failed"
                    null -> "success not recorded"
                }
                entry(
                    event,
                    "Result of tool call " + callLabel(event.taskId, event.callId) + ": " + status + noteOf(
                        outcome.exitCode?.let { "exit code $it" },
                        event.source?.let { "ran without a card: ${it.code()}" },
                    ),
                    listOfNotNull(
                        outcome.target?.let { "Target: $it" },
                        outcome.artifacts.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Files: ") { it.path },
                        outcome.sourceUrls.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Sources: "),
                        shortened(outcome.output),
                    ).joinToString("\n"),
                )
            }
            is TaskEvent.ApprovalRequested -> {
                val call = event.approval.call.call
                entry(event, "Approval asked for tool call " + callLabel(event.taskId, call.id, call.name) + noteOf(event.approval.risk.code()))
            }
            is TaskEvent.ApprovalResolved -> entry(
                event,
                "Approval of tool call " + callLabel(event.taskId, event.callId) + ": " + event.decision.code() + noteOf(
                    "all commands in this chat".takeIf { event.conversationGrant },
                    event.projectRule?.let { "project rule: ${it.code()}" },
                ),
            )
            is TaskEvent.ToolExecutionDenied -> entry(event, "Tool call " + callLabel(event.taskId, event.callId) + " denied before it ran")
            is TaskEvent.ToolCallRejected -> entry(event, "AI call ${event.callNumber} returned an invalid tool call")
            is TaskEvent.LlmRetry -> entry(event, "AI call ${event.callNumber} is a retry")
            is TaskEvent.LlmUsage -> entry(
                event,
                "AI call ${event.callNumber}: ${event.modelId ?: "unknown model"}" + noteOf(
                    event.providerId?.let { info.providerNames[it] ?: "removed provider" },
                    event.inputTokens?.let { "$it tokens in" },
                    event.cacheReadTokens?.let { "$it cached" },
                    event.cacheWriteTokens?.let { "$it written to the cache" },
                    event.outputTokens?.let { "$it out" },
                ),
            )
            is TaskEvent.ProviderSwitched -> entry(event, "Switched from ${event.primaryName} to ${event.backupName}: ${event.reason.code()}")
            is TaskEvent.BudgetReached -> entry(event, "Reached the limit of ${event.limit} AI calls")
            is TaskEvent.ContextLimitAdjusted -> entry(
                event,
                "Context limit of ${event.modelId} lowered to ${event.tokens} tokens" + noteOf("this task only".takeIf { !event.saved }),
            )
            // The summary only repeats the chat, which is here in full.
            is TaskEvent.ContextCompacted -> entry(
                event, "Older messages summarized: about ${event.estimateBefore} tokens before, ${event.estimateAfter} after",
            )
            is TaskEvent.ScheduleReported -> entry(event, "Scheduled run reported: ${event.outcome.code()}", event.summary)
            is TaskEvent.CanvasShown -> entry(event, "Canvas shown: ${event.title}")
            is TaskEvent.FormShown -> entry(event, "Form shown: ${event.title}")
            is TaskEvent.TaskFinished -> entry(event, "Task finished")
            is TaskEvent.TaskFailed -> entry(event, "TASK FAILED: ${event.reason.code()}")
            is TaskEvent.TaskCancelled -> entry(event, "Task stopped by the user")
            is TaskEvent.Unknown -> entry(event, "An event that this version of the app cannot read")
        }
    }
    if (events.lastOrNull()?.needsRecovery == true) {
        append("\nThe last task had not ended when this file was made. ")
        append("An answer that was still being written is not included.\n")
    }
}

private fun Origin.label(): String = when (this) {
    Origin.User -> "User"
    is Origin.Scheduled -> "Scheduled task"
    is Origin.Continue -> "Continue (text by the app)"
    is Origin.Goal -> "Goal round $round (text by the app)"
    is Origin.Canvas -> "Answer of a canvas"
    is Origin.Form -> "Answer of a form"
}

/** The stable name a reader can search the code for, such as `rate_limited`. */
private fun Enum<*>.code(): String = name.lowercase(Locale.ROOT)

private fun noteOf(vararg notes: String?): String {
    val shown = notes.filterNotNull()
    return if (shown.isEmpty()) "" else shown.joinToString(prefix = " (", postfix = ")")
}

/**
 * The start and end of a long tool text, by the limits the model's own excerpt has (AD-31). Keys are hidden first, because a cut
 * through a key would leave a piece that no pattern knows.
 */
private fun shortened(text: String): String {
    val clean = hideKeys(text)
    if (clean.length <= ToolOutputLimits.WHOLE_TEXT_CHARS) return clean
    var head = ToolOutputLimits.EXCERPT_PART_CHARS
    if (clean[head - 1].isHighSurrogate()) head--
    var tail = clean.length - ToolOutputLimits.EXCERPT_PART_CHARS
    if (clean[tail].isLowSurrogate()) tail++
    return clean.substring(0, head) + "\n[... ${tail - head} of ${clean.length} characters left out ...]\n" + clean.substring(tail)
}

internal const val HIDDEN = "[hidden]"

/** Whole matches are hidden: formats that are a key wherever they stand. */
private val KEY_FORMATS = listOf(
    // A private key block, also one whose end was cut off.
    """-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|\z)""",
    // OpenAI, Anthropic, OpenRouter and others; GitLab; Slack.
    """(?<![A-Za-z0-9])(?:c?sk|glpat|xox[abeprs]|xai|nvapi|tvly|pplx)-[A-Za-z0-9_-]{16,}""",
    // Groq, Hugging Face, GitHub, npm.
    """(?<![A-Za-z0-9])(?:gsk|hf|gh[opusr]|npm)_[A-Za-z0-9]{20,}""",
    """(?<![A-Za-z0-9])github_pat_[A-Za-z0-9_]{20,}""",
    // Google, AWS, Brave Search.
    """(?<![A-Za-z0-9])(?:AIza[A-Za-z0-9_-]{30,}|AQ\.[A-Za-z0-9_-]{30,}|A[KS]IA[A-Z0-9]{16}|BSA[A-Za-z0-9_-]{20,})""",
    // A Telegram bot token and a JSON web token.
    """(?<![A-Za-z0-9])[0-9]{8,10}:[A-Za-z0-9_-]{35}""",
    """(?<![A-Za-z0-9])eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]*""",
).map(::Regex)

/** Only what follows the first group is hidden: a value that its name gives away. A quote may be escaped, as in tool arguments. */
private val NAMED_VALUES = listOf(
    // A password can be short, so any length counts.
    """((?:secret(?:[_-]?key)?|password|passwd)\\?["']?\s*[:=]\s*\\?["']?)[^\s"'\\,;&]+""",
    """(authorization\\?["']?\s*[:=]\s*\\?["']?(?:(?:bearer|basic|token)\s+)?)[^\s"'\\,;]+""",
    // A key or token is long. Without a minimum, an error such as "Unexpected token: }" would lose the part that explains it.
    """((?:api[_-]?key|access[_-]?key|token)\\?["']?\s*[:=]\s*\\?["']?)[^\s"'\\,;&]{8,}""",
    """(\bbearer\s+)[A-Za-z0-9._~+/=-]{16,}""",
    """([?&]key=)[^\s"'\\&#]{8,}""",
    // The name and password in an address: https://name:password@host
    """(://)[^/\s:@"'\\]+:[^/\s@"'\\]+(?=@)""",
).map { Regex(it, RegexOption.IGNORE_CASE) }

/**
 * [text] with everything that looks like a key or a password replaced by [HIDDEN]. The app never writes a key to the log (AD-15), but
 * the user can type one and a command can print one. This is a help and no guarantee: a secret without a known format or name stays.
 */
internal fun hideKeys(text: String): String {
    val formats = KEY_FORMATS.fold(text) { shown, format -> format.replace(shown, HIDDEN) }
    return NAMED_VALUES.fold(formats) { shown, named -> named.replace(shown) { it.groupValues[1] + HIDDEN } }
}
