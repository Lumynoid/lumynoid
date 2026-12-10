package dev.lusalhi.lumynoid.app

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The app's motion tokens. Movement is short and eased so it reads as feedback, never as decoration; every value
 * here is scaled (or switched off) by the system's animator duration setting, which Compose honours.
 */
internal object LumynoidMotion {
    /** Material "emphasized decelerate": things arriving on screen. */
    val EnterEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** Material "emphasized accelerate": things leaving the screen. */
    val ExitEasing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** Material "standard": state changes in place. */
    val StandardEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    const val SHORT = 150
    const val MEDIUM = 260
    const val LONG = 360

    fun <T> standard(duration: Int = MEDIUM): FiniteAnimationSpec<T> = tween(duration, easing = StandardEasing)

    /** A quick, barely bouncy spring for presses, toggles and moving list rows. */
    fun <T> snappy(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)

    val itemPlacement = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = IntOffset.VisibilityThreshold,
    )
}

/** Scales the element down a little while [interactionSource] reports a press, and springs back on release. */
@Composable
internal fun Modifier.pressScale(interactionSource: InteractionSource, pressedScale: Float = 0.96f): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = LumynoidMotion.snappy(),
        label = "press-scale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Push/pop between two levels of the app: a deeper [targetDepth] slides in from the end, a shallower one from the
 * start, and two screens on the same level fade through each other with a small zoom.
 */
internal fun <S> AnimatedContentTransitionScope<S>.depthTransition(initialDepth: Int, targetDepth: Int): ContentTransform {
    val transform = when {
        initialDepth < 0 || targetDepth < 0 ->
            fadeIn(tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing)) togetherWith
                fadeOut(tween(LumynoidMotion.SHORT, easing = LumynoidMotion.ExitEasing))
        targetDepth > initialDepth ->
            (slideInHorizontally(tween(LumynoidMotion.LONG, easing = LumynoidMotion.EnterEasing)) { it / 4 } +
                fadeIn(tween(LumynoidMotion.MEDIUM, delayMillis = 40, easing = LumynoidMotion.EnterEasing))) togetherWith
                (slideOutHorizontally(tween(LumynoidMotion.LONG, easing = LumynoidMotion.EnterEasing)) { -it / 10 } +
                    fadeOut(tween(LumynoidMotion.SHORT, easing = LumynoidMotion.ExitEasing)))
        targetDepth < initialDepth ->
            (slideInHorizontally(tween(LumynoidMotion.LONG, easing = LumynoidMotion.EnterEasing)) { -it / 4 } +
                fadeIn(tween(LumynoidMotion.MEDIUM, delayMillis = 40, easing = LumynoidMotion.EnterEasing))) togetherWith
                (slideOutHorizontally(tween(LumynoidMotion.LONG, easing = LumynoidMotion.EnterEasing)) { it / 10 } +
                    fadeOut(tween(LumynoidMotion.SHORT, easing = LumynoidMotion.ExitEasing)))
        else ->
            (fadeIn(tween(LumynoidMotion.MEDIUM, delayMillis = 60, easing = LumynoidMotion.EnterEasing)) +
                scaleIn(tween(LumynoidMotion.LONG, easing = LumynoidMotion.EnterEasing), initialScale = 0.96f)) togetherWith
                (fadeOut(tween(LumynoidMotion.SHORT, easing = LumynoidMotion.ExitEasing)) +
                    scaleOut(tween(LumynoidMotion.SHORT, easing = LumynoidMotion.ExitEasing), targetScale = 1.02f))
    }
    // The entering screen is drawn on top, so the leaving one never covers it while both are on screen.
    return transform.apply { targetContentZIndex = targetDepth.toFloat() }
        .using(SizeTransform(clip = false))
}

/** Expands a details block open and closed instead of snapping it. */
@Composable
internal fun ColumnScope.ExpandableSection(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(LumynoidMotion.standard(), expandFrom = Alignment.Top) +
            fadeIn(tween(LumynoidMotion.MEDIUM, delayMillis = 60)),
        exit = shrinkVertically(LumynoidMotion.standard(LumynoidMotion.SHORT + 60)) +
            fadeOut(tween(LumynoidMotion.SHORT)),
    ) { content() }
}

/**
 * Plays [content] in once when it first enters the composition: a short rise and fade, optionally after [delayMillis]
 * so a few siblings can stagger. Restoring after a configuration change does not replay it.
 */
@Composable
internal fun AppearOnce(delayMillis: Int = 0, offset: Dp = 12.dp, content: @Composable () -> Unit) {
    var shown by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val progress by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(LumynoidMotion.LONG + 80, delayMillis, easing = LumynoidMotion.EnterEasing),
        label = "appear",
    )
    val rise = with(LocalDensity.current) { offset.toPx() }
    // Drawn moved and faded only: the layout keeps its final size, so nothing around it jumps.
    Box(
        Modifier.graphicsLayer {
            alpha = progress
            translationY = (1f - progress) * rise
        },
    ) { content() }
}

/** The chevron of an expandable row: one down chevron that turns to point up while open. */
@Composable
internal fun ExpandChevron(expanded: Boolean, size: Dp, tint: Color, modifier: Modifier = Modifier) {
    val turn by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = LumynoidMotion.standard(),
        label = "chevron-turn",
    )
    LucideIcon(R.drawable.ic_lucide_chevron_down, contentDescription = null, modifier = modifier.rotate(turn), size = size, tint = tint)
}

/**
 * A lazy list row that fades in when it is added, fades out when it is removed and glides to its new place when the
 * list reorders, instead of jumping.
 */
@Composable
internal fun LazyItemScope.AnimatedRow(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.animateItem(
            fadeInSpec = tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing),
            placementSpec = LumynoidMotion.itemPlacement,
            fadeOutSpec = tween(LumynoidMotion.SHORT),
        ),
        content = content,
    )
}
