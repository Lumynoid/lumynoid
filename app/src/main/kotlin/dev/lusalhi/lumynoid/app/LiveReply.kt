package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.LiveAnswer
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest

/** A reply on its way into the log. [ended] is true once the runner let go of it: its saved copy is then read back a moment later. */
internal data class LiveReply(val answer: LiveAnswer, val ended: Boolean)

/** How long a reply that ended is kept when nothing in the log takes its place, such as the text before a malformed tool call. */
private const val ENDED_REPLY_MILLIS = 500L

/**
 * Keeps a reply that ended until its saved copy can be there. Without it the chat is shorter for a few frames between the live copy
 * and the saved one: the text blinks, and a list that was scrolled into it loses its place.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<LiveAnswer?>.keepingEnded(): Flow<LiveReply?> = flow {
    var last: LiveAnswer? = null
    emitAll(
        transformLatest { answer ->
            val ended = last
            last = answer
            if (answer == null && ended != null) {
                emit(LiveReply(ended, ended = true))
                delay(ENDED_REPLY_MILLIS)
            }
            emit(answer?.let { LiveReply(it, ended = false) })
        },
    )
}

/** True when [events] already show this reply, or the end of its task, so the live copy must not show too. */
internal fun LiveReply.isIn(events: List<TaskEvent>): Boolean = events.any { event ->
    event.taskId == answer.taskId && when (event) {
        is TaskEvent.AssistantMessage, is TaskEvent.TaskFinished, is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> true
        // Only a whole reply is compared: while one is written, it can pass through the words of an earlier round.
        is TaskEvent.ToolCallRequested -> ended && event.assistantText == answer.text
        else -> false
    }
}
