package dev.lusalhi.lumynoid.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.exp

/** What the chat list does when the conversation grows below it. */
internal enum class ChatFollow {
    /** Shows the newest row: its end, or its start when it is taller than the screen, so a long reply is read from the top. */
    NEWEST,

    /** Stays at the very end, because the user scrolled there. */
    END,

    /** Stays where the user scrolled to. */
    OFF,
}

/**
 * How far, in px, the list still has to move towards its end to show what [follow] asks for; zero when it is there or past it.
 * [rowStart] and [rowSize] place the newest row, with 0 as the top of the list and [listEnd] as its bottom.
 */
internal fun followDistance(follow: ChatFollow, rowStart: Int, rowSize: Int, listEnd: Int): Int {
    val toEnd = rowStart + rowSize - listEnd
    val distance = when (follow) {
        ChatFollow.NEWEST -> minOf(toEnd, rowStart)
        ChatFollow.END -> toEnd
        ChatFollow.OFF -> 0
    }
    return distance.coerceAtLeast(0)
}

/**
 * Moves the list to what [follow] asks for, and keeps it there while the room for the list changes, until it is cancelled. Nothing
 * here counts as a scroll in progress, so [LazyListState.isScrollInProgress] is true only while the user scrolls.
 */
internal suspend fun LazyListState.keepInView(follow: ChatFollow) {
    if (follow == ChatFollow.OFF) return
    var height = layoutInfo.viewportSize.height
    snapshotFlow { layoutInfo.viewportSize.height }.collectLatest { newHeight ->
        // The keyboard or a strip above the composer moves the edge itself: stay on it instead of gliding after it.
        if (newHeight != height) dispatchRawDelta(distanceTo(follow).toFloat())
        height = newHeight
        glide(follow)
    }
}

/** The time in which a glide covers about two thirds of what is left. */
private const val GLIDE_NANOS = 70_000_000f

/** A row that opens or fades in is still growing for this long after the change that added it. */
private const val SETTLE_NANOS = 400_000_000L

/**
 * Covers a part of the remaining distance in each frame. A chunk that arrives on the way only moves the goal, so a reply that is
 * being written glides up instead of jumping line by line.
 */
private suspend fun LazyListState.glide(follow: ChatFollow) {
    // Zero when animations are switched off in the system settings; the first step is then the whole way.
    val scale = currentCoroutineContext()[MotionDurationScale]?.scaleFactor ?: 1f
    var frame = withFrameNanos { it }
    val settled = frame + SETTLE_NANOS
    while (true) {
        val next = withFrameNanos { it }
        val part = 1f - exp((frame - next) / (GLIDE_NANOS * scale))
        frame = next
        val distance = distanceTo(follow)
        if (distance > 0) dispatchRawDelta((distance * part).coerceAtLeast(1f)) else if (frame > settled) return
    }
}

/** More new rows than this are not worth gliding through. */
private const val NEAR_ROWS = 3

/** [followDistance] for the rows as they are laid out now. Goes straight to a newest row that is too far away to glide to. */
private fun LazyListState.distanceTo(follow: ChatFollow): Int {
    val info = layoutInfo
    val row = info.visibleItemsInfo.lastOrNull()
    if (row == null || !canScrollForward) return 0
    val listEnd = info.viewportEndOffset - info.afterContentPadding
    val newest = info.totalItemsCount - 1
    if (row.index == newest) return followDistance(follow, row.offset, row.size, listEnd)
    // The newest row is not laid out yet, so its distance is not known: move past the last row that is.
    val screen = info.viewportSize.height
    val toNextRow = followDistance(ChatFollow.END, row.offset, row.size, listEnd)
    if (newest - row.index > NEAR_ROWS || toNextRow > screen) {
        requestScrollToItem(newest)
        return 0
    }
    return toNextRow + screen / 4
}
