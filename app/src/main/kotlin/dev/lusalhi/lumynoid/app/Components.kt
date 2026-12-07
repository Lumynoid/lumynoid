package dev.lusalhi.lumynoid.app

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max

private val ButtonHeight = 48.dp
private val ButtonPadding = PaddingValues(horizontal = 20.dp)
private val BarHeight = 56.dp
private val IconSlot = 44.dp

/** A Lucide drawable (`ic_lucide_*`) tinted with the current content colour. */
@Composable
internal fun LucideIcon(
    @DrawableRes icon: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        painter = painterResource(icon),
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}

/** A 44 dp tap slot holding one icon. The description is required because the icon is the only label. */
@Composable
internal fun LumynoidIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 20.dp,
    enabled: Boolean = true,
) {
    IconButton(onClick = onClick, modifier = modifier.size(IconSlot), enabled = enabled) {
        LucideIcon(icon, contentDescription, size = iconSize)
    }
}

/** The main action: 48 dp tall pill in the signal colour. */
@Composable
internal fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    /** An 18 dp icon after the text, such as an arrow. */
    @DrawableRes trailingIcon: Int? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = LumynoidTheme.colors.fillStrong,
            disabledContentColor = LumynoidTheme.colors.text3,
        ),
        contentPadding = ButtonPadding,
    ) {
        ButtonContent(text, icon, trailingIcon)
    }
}

/** The quiet action: 48 dp tall pill with a 1 dp strong border and plain text. */
@Composable
internal fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
) {
    val colors = LumynoidTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.text,
            disabledContentColor = colors.text3,
        ),
        border = BorderStroke(1.dp, colors.borderStrong),
        contentPadding = ButtonPadding,
    ) {
        ButtonContent(text, icon)
    }
}

@Composable
private fun RowScope.ButtonContent(text: String, @DrawableRes icon: Int?, @DrawableRes trailingIcon: Int? = null) {
    if (icon != null) {
        LucideIcon(icon, contentDescription = null, size = 18.dp)
        Spacer(Modifier.size(8.dp))
    }
    Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (trailingIcon != null) {
        Spacer(Modifier.size(8.dp))
        LucideIcon(trailingIcon, contentDescription = null, size = 18.dp)
    }
}

/**
 * Top app bar: 56 dp, 1 dp bottom border, a 44 dp navigation slot on the left, actions on the right and the title
 * centred between them on one line. Put [LumynoidIconButton]s in the slots (nav icon 22 dp, actions 20 dp).
 */
@Composable
internal fun LumynoidTopBar(
    title: String,
    modifier: Modifier = Modifier,
    navigation: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    /** Replaces the one-line [title], for a title with a second line. [title] is then unused. */
    titleContent: (@Composable () -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
        Layout(
            content = {
                Row(verticalAlignment = Alignment.CenterVertically) { navigation() }
                if (titleContent != null) {
                    Box(contentAlignment = Alignment.Center) { titleContent() }
                } else {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) { actions() }
            },
            modifier = Modifier.fillMaxWidth().height(BarHeight - 1.dp).padding(horizontal = 4.dp),
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val slot = IconSlot.roundToPx()
            val nav = measurables[0].measure(loose)
            val end = measurables[2].measure(loose)
            // The same space on both sides keeps the title centred whatever the slots hold.
            val side = max(max(nav.width, end.width), slot)
            val titlePlaceable = measurables[1].measure(
                loose.copy(maxWidth = max(constraints.maxWidth - 2 * side, 0)),
            )
            val height = constraints.maxHeight
            layout(constraints.maxWidth, height) {
                nav.placeRelative(0, (height - nav.height) / 2)
                end.placeRelative(constraints.maxWidth - end.width, (height - end.height) / 2)
                titlePlaceable.placeRelative(
                    (constraints.maxWidth - titlePlaceable.width) / 2,
                    (height - titlePlaceable.height) / 2,
                )
            }
        }
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
    }
}

internal enum class LumynoidCardStyle { Default, Approval }

/** Content card: default is the page colour with a 1 dp border; approval is signal-soft with a 1.5 dp signal border. */
@Composable
internal fun LumynoidCard(
    modifier: Modifier = Modifier,
    style: LumynoidCardStyle = LumynoidCardStyle.Default,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LumynoidTheme.colors
    val approval = style == LumynoidCardStyle.Approval
    Surface(
        modifier = modifier,
        shape = LumynoidShapes.card,
        color = if (approval) colors.signalSoft else colors.bg,
        contentColor = colors.text,
        border = if (approval) BorderStroke(1.5.dp, colors.signal) else BorderStroke(1.dp, colors.border),
    ) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

/**
 * The shared bottom sheet: page colour, 24 dp top corners, a handle, 20 dp side padding. The content scrolls when it is
 * taller than the screen. Swiping down or pressing Back calls [onDismiss].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LumynoidBottomSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = LumynoidTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = colors.bg,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.borderStrong) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            content = content,
        )
    }
}

/** The destructive action: 48 dp tall pill in the error colour, for the final Delete in a confirmation sheet. */
@Composable
internal fun DangerButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
            disabledContainerColor = LumynoidTheme.colors.fillStrong,
            disabledContentColor = LumynoidTheme.colors.text3,
        ),
        contentPadding = ButtonPadding,
    ) {
        ButtonContent(text, null)
    }
}

/**
 * Header of a full screen: a back arrow in a 44 dp row with [actions] on the right, then the 28/34 title.
 * The caller adds the status bar padding.
 */
@Composable
internal fun LumynoidScreenHeader(
    title: String,
    backDescription: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().height(IconSlot), verticalAlignment = Alignment.CenterVertically) {
            // The 44 dp slot is wider than the glyph; pull it left so the arrow lines up with the title.
            LumynoidIconButton(
                R.drawable.ic_lucide_arrow_left, backDescription, onBack,
                modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp,
            )
            Spacer(Modifier.weight(1f))
            actions()
        }
        Text(
            title,
            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
            style = MaterialTheme.typography.headlineMedium,
            color = LumynoidTheme.colors.text,
        )
    }
}

/** A list group label: 12 sp semibold capitals with wide tracking. */
@Composable
internal fun GroupLabel(text: String, modifier: Modifier = Modifier, color: Color = LumynoidTheme.colors.text3) {
    Text(
        text.uppercase(java.util.Locale.getDefault()),
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.72.sp),
        color = color,
    )
}

/** The floating action: a 52 dp signal pill with a plus and a label. */
@Composable
internal fun LumynoidFab(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(
        modifier
            .shadow(16.dp, CircleShape, ambientColor = Color(0x33000000), spotColor = Color(0x33000000))
            .height(52.dp)
            .background(colors.signal, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_plus, contentDescription = null, size = 18.dp, tint = colors.onSignal)
        Text(text, style = MaterialTheme.typography.labelLarge, color = colors.onSignal, maxLines = 1)
    }
}
