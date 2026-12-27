package dev.lusalhi.lumynoid.app

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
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
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.error
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.launch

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
    /** Replaces the content colour, for a destructive action. A disabled button is always text-3. */
    tint: Color? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    IconButton(
        onClick = onClick,
        modifier = modifier.size(IconSlot).pressScale(interaction, pressedScale = 0.88f),
        enabled = enabled,
        interactionSource = interaction,
    ) {
        LucideIcon(
            icon, contentDescription, size = iconSize,
            tint = when {
                tint == null -> LocalContentColor.current
                enabled -> tint
                else -> LumynoidTheme.colors.text3
            },
        )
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
    labelStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    val interaction = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight).pressScale(interaction),
        enabled = enabled,
        interactionSource = interaction,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = LumynoidTheme.colors.fillStrong,
            disabledContentColor = LumynoidTheme.colors.text3,
        ),
        contentPadding = ButtonPadding,
    ) {
        ButtonContent(text, icon, trailingIcon, labelStyle)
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
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight).pressScale(interaction),
        enabled = enabled,
        interactionSource = interaction,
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
private fun RowScope.ButtonContent(
    text: String,
    @DrawableRes icon: Int?,
    @DrawableRes trailingIcon: Int? = null,
    labelStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    if (icon != null) {
        LucideIcon(icon, contentDescription = null, size = 18.dp)
        Spacer(Modifier.size(8.dp))
    }
    Text(text, Modifier.weight(1f, fill = false), style = labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
 * Inside a [LumynoidBottomSheet]: slides the sheet away and then runs the action, which takes the sheet out of the composition. Without it
 * a tap would make the sheet vanish, while a swipe makes it slide.
 */
internal val LocalCloseSheet = staticCompositionLocalOf<(then: () -> Unit) -> Unit> { { then -> then() } }

/**
 * The shared bottom sheet: page colour, 24 dp top corners, a handle, 20 dp side padding. The content scrolls when it is
 * taller than the screen. Swiping down or pressing Back calls [onDismiss]. Content that closes it uses [LocalCloseSheet].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LumynoidBottomSheet(
    onDismiss: () -> Unit,
    /** False keeps the sheet open: swipe, scrim and Back cannot hide it, so it never closes without [onDismiss]. */
    canDismiss: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LumynoidTheme.colors
    val dismissible by rememberUpdatedState(canDismiss)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || dismissible },
    )
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val close: (() -> Unit) -> Unit = { then ->
        // Once: a second tap while the sheet slides away must not run the action again.
        if (!closing) {
            closing = true
            scope.launch { sheetState.hide() }.invokeOnCompletion {
                closing = false
                then()
            }
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = colors.bg,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        dragHandle = { BottomSheetDefaults.DragHandle(color = colors.borderStrong) },
    ) {
        CompositionLocalProvider(LocalCloseSheet provides close) {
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
}

/** The destructive action: 48 dp tall pill in the error colour, for the final Delete in a confirmation sheet. */
@Composable
internal fun DangerButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        modifier = modifier.height(ButtonHeight).pressScale(interaction),
        enabled = enabled,
        interactionSource = interaction,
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
    /** Null leaves the back arrow out, for a screen there is nowhere to go back from. */
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** A 14 sp text-2 line under the title. */
    subtitle: String? = null,
    /** False greys the back arrow out, for a screen that is busy saving. */
    backEnabled: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().height(IconSlot), verticalAlignment = Alignment.CenterVertically) {
            // The 44 dp slot is wider than the glyph; pull it left so the arrow lines up with the title.
            if (onBack != null) {
                LumynoidIconButton(
                    R.drawable.ic_lucide_arrow_left, backDescription, onBack,
                    modifier = Modifier.offset(x = (-11).dp), iconSize = 22.dp, enabled = backEnabled,
                )
            }
            Spacer(Modifier.weight(1f))
            actions()
        }
        Text(
            title,
            modifier = Modifier.padding(top = 8.dp, bottom = if (subtitle == null) 16.dp else 4.dp),
            style = MaterialTheme.typography.headlineMedium,
            color = LumynoidTheme.colors.text,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                modifier = Modifier.padding(bottom = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = LumynoidTheme.colors.text2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier
            .pressScale(interaction, pressedScale = 0.94f)
            .shadow(16.dp, CircleShape, ambientColor = Color(0x33000000), spotColor = Color(0x33000000))
            .height(52.dp)
            .clip(CircleShape)
            .background(colors.signal, CircleShape)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_plus, contentDescription = null, size = 18.dp, tint = colors.onSignal)
        Text(text, style = MaterialTheme.typography.labelLarge, color = colors.onSignal, maxLines = 1)
    }
}

/** A settings-style row: icon, title with a detail line, an optional value, and a chevron when it opens something. */
@Composable
internal fun SettingsRow(
    @DrawableRes icon: Int,
    title: String,
    detail: String,
    onClick: (() -> Unit)?,
    value: String? = null,
    valueMono: Boolean = false,
    valueColor: Color = LumynoidTheme.colors.text,
) {
    val colors = LumynoidTheme.colors
    Column {
        Row(
            Modifier.fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LucideIcon(icon, contentDescription = null, size = 18.dp, tint = colors.text)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = colors.text)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
            if (value != null) {
                Text(
                    value,
                    style = if (valueMono) LumynoidTheme.mono.copy(color = valueColor) else MaterialTheme.typography.labelLarge,
                    color = valueColor,
                )
            }
            if (onClick != null) {
                LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = colors.text3)
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = colors.border)
    }
}

/** One action row in a bottom sheet: 20 dp icon, a title and an optional hint. A tap closes the sheet first. Disabled rows turn text-3. */
@Composable
internal fun SheetAction(
    @DrawableRes icon: Int,
    text: String,
    hint: String?,
    color: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val tint = if (enabled) color else colors.text3
    val close = LocalCloseSheet.current
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) { close(onClick) }.padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LucideIcon(icon, contentDescription = null, size = 20.dp, tint = tint)
        Column {
            Text(text, style = MaterialTheme.typography.titleMedium, color = tint)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.text3)
        }
    }
}

/** The long-press sheet of a row: Rename and Delete. A null [onRename] leaves Rename out. */
@Composable
internal fun ActionsSheet(
    onDismiss: () -> Unit,
    deleteLabel: String,
    deleteEnabled: Boolean,
    deleteHint: String?,
    onRename: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss) {
        Column(Modifier.padding(bottom = 16.dp)) {
            if (onRename != null) {
                SheetAction(R.drawable.ic_lucide_pencil, stringResource(R.string.conversation_rename), null, colors.text, true, onRename)
            }
            SheetAction(R.drawable.ic_lucide_trash_2, deleteLabel, deleteHint, colors.error, deleteEnabled, onDelete)
        }
    }
}

/**
 * The shared confirmation sheet for a risky change: a deletion, or the shell permission of a schedule. Trash icon (or the [icon] of
 * another change) and title, body, Cancel and a red confirm.
 * [error] shows under the body when the last attempt failed; [busy] blocks both buttons and dismissal.
 * [confirmCloses] is false for a change that can fail: the sheet then stays until the caller takes it away.
 */
@Composable
internal fun ConfirmSheet(
    title: String,
    body: String,
    confirm: String,
    canConfirm: Boolean,
    blockedHint: String? = null,
    error: String? = null,
    busy: Boolean = false,
    confirmCloses: Boolean = true,
    @DrawableRes icon: Int = R.drawable.ic_lucide_trash_2,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss = onDismiss, canDismiss = !busy) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LucideIcon(icon, contentDescription = null, size = 22.dp, tint = colors.error)
                Text(
                    title, Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = colors.text,
                )
            }
            Text(body, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text2)
            if (blockedHint != null) Text(blockedHint, style = MaterialTheme.typography.bodySmall, color = colors.text3)
            if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = colors.error)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SecondaryButton(stringResource(R.string.conversation_cancel), { close(onDismiss) }, Modifier.weight(1f), enabled = !busy)
                DangerButton(
                    confirm, { if (confirmCloses) close(onConfirm) else onConfirm() }, Modifier.weight(1f), enabled = canConfirm && !busy,
                )
            }
        }
    }
}

/** For fields that take prose: the keyboard starts each sentence with a capital letter. */
internal val SentenceKeyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)

/**
 * A text field with the label above it: 1 dp strong border, 1.5 dp signal border while focused, an error line below.
 * One line and 48 dp tall by default; [minLines] above 1 makes it a multi-line box that grows.
 * The keyboard starts sentences with a capital, except in a [mono] field, which holds names and addresses.
 * [fill] makes the box take the height its parent gives the field (pass a `weight` in [modifier]). Use it with
 * [minLines] above 1.
 */
@Composable
internal fun OnboardingField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String? = null,
    mono: Boolean = false,
    errorText: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = if (mono) KeyboardOptions.Default else SentenceKeyboard,
    enabled: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (minLines > 1) Int.MAX_VALUE else 1,
    shape: Shape = LumynoidShapes.field,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    fill: Boolean = false,
    modifier: Modifier = Modifier,
    labelAction: (@Composable () -> Unit)? = null,
) {
    val colors = LumynoidTheme.colors
    var focused by remember { mutableStateOf(false) }
    val singleLine = minLines <= 1 && maxLines <= 1
    val style = (if (mono) LumynoidTheme.mono.copy(fontSize = 14.sp) else MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp))
        .copy(color = if (enabled) colors.text else colors.text3)
    // The label and error live inside the text field's decoration, so TalkBack reads them with the field's own value.
    // The trailing button keeps its own focus.
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
            .then(if (errorText != null) Modifier.semantics { error(errorText) } else Modifier),
        enabled = enabled,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else minLines,
        maxLines = if (singleLine) 1 else maxLines,
        textStyle = style,
        cursorBrush = SolidColor(colors.signal),
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        decorationBox = { inner ->
            Column(
                if (fill) Modifier.fillMaxSize() else Modifier,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (labelAction == null) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.text2)
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), style = OnboardingRowTitle, color = colors.text)
                        labelAction()
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            when {
                                singleLine -> Modifier.height(if (labelAction != null) 52.dp else 48.dp)
                                fill -> Modifier.weight(1f).heightIn(min = 48.dp)
                                else -> Modifier.heightIn(min = 48.dp)
                            },
                        )
                        .border(
                            width = if (focused && errorText == null) 1.5.dp else 1.dp,
                            color = when {
                                errorText != null -> colors.error
                                focused -> colors.signal
                                else -> colors.borderStrong
                            },
                            shape = shape,
                        )
                        .padding(
                            start = if (leading != null) 12.dp else 14.dp,
                            end = if (trailing != null) 2.dp else 14.dp,
                            top = if (singleLine) 0.dp else 12.dp,
                            bottom = if (singleLine) 0.dp else 12.dp,
                        ),
                    verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
                ) {
                    if (leading != null) {
                        leading()
                        Spacer(Modifier.width(10.dp))
                    }
                    Box(Modifier.weight(1f), contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                        if (value.isEmpty() && placeholder != null) {
                            Text(placeholder, style = style.copy(color = colors.text3), maxLines = if (singleLine) 1 else 3)
                        }
                        inner()
                    }
                    trailing?.invoke()
                }
                if (errorText != null) Text(errorText, style = MaterialTheme.typography.labelSmall, color = colors.error)
            }
        },
    )
}

/** A 38 dp outlined pill for small actions next to content. */
@Composable
internal fun SmallPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
) {
    val colors = LumynoidTheme.colors
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(38.dp).pressScale(interaction),
        enabled = enabled,
        interactionSource = interaction,
        shape = CircleShape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.text, disabledContentColor = colors.text3),
        border = BorderStroke(1.dp, colors.borderStrong),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        if (icon != null) {
            LucideIcon(icon, contentDescription = null, size = 16.dp)
            Spacer(Modifier.size(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp))
    }
}

/**
 * The design's switch: a 44x26 pill. On is signal with an on-signal thumb at the end; off is fill-strong with a
 * page-colour thumb. Pass a [contentDescription] when no text next to it names what it switches.
 */
@Composable
internal fun LumynoidSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val colors = LumynoidTheme.colors
    val track by animateColorAsState(if (checked) colors.signal else colors.fillStrong, LumynoidMotion.standard(), label = "switch-track")
    val thumb by animateColorAsState(if (checked) colors.onSignal else colors.bg, LumynoidMotion.standard(), label = "switch-thumb")
    // 44 dp track, 3 dp padding each side, 20 dp thumb: the thumb travels 18 dp.
    val travel by animateDpAsState(if (checked) 18.dp else 0.dp, LumynoidMotion.snappy(), label = "switch-thumb-offset")
    val shadow by animateDpAsState(if (checked) 0.dp else 1.dp, LumynoidMotion.standard(), label = "switch-thumb-shadow")
    Box(
        modifier
            .size(width = 44.dp, height = 26.dp)
            .clip(CircleShape)
            .background(if (enabled) track else track.copy(alpha = 0.5f))
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .then(if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier)
            .padding(horizontal = 3.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = travel)
                .size(20.dp)
                .shadow(shadow, CircleShape)
                .background(thumb, CircleShape),
        )
    }
}

/**
 * A segmented control: a fill track with the selected option on a raised page-colour segment. The track is one
 * selectable group; [role] is Tab for a view switch, RadioButton for a setting with one value out of several.
 */
@Composable
internal fun <T> LumynoidSegmented(
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.Tab,
) {
    val colors = LumynoidTheme.colors
    val gap = 3.dp
    val segmentShape = RoundedCornerShape(10.dp)
    // One opaque segment that slides. Fading a segment per option would show each shadow through its half-clear fill.
    val position by animateFloatAsState(options.indexOf(selected).toFloat(), LumynoidMotion.standard(), label = "segment-position")
    BoxWithConstraints(modifier.fillMaxWidth().height(44.dp).background(colors.fill, LumynoidShapes.field).padding(gap)) {
        val step = (maxWidth + gap) / options.size
        Box(
            Modifier
                .offset { IntOffset((step * position).roundToPx(), 0) }
                .width(step - gap)
                .fillMaxHeight()
                .shadow(1.dp, segmentShape)
                .background(colors.bg, segmentShape),
        )
        Row(Modifier.fillMaxSize().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (option in options) {
                val isSelected = option == selected
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val textColor by animateColorAsState(
                    if (isSelected) colors.text else colors.text2, LumynoidMotion.standard(), label = "segment-text",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(segmentShape)
                        .then(if (focused) Modifier.border(1.5.dp, colors.signal, segmentShape) else Modifier)
                        // No ripple: it would grey the segment that just slid in. Keyboard focus gets a border instead.
                        .selectable(
                            selected = isSelected, interactionSource = interaction, indication = null, enabled = enabled, role = role,
                        ) { onSelect(option) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label(option),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                        ),
                        color = textColor,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** For a bordered card that is one button: it presses in a little, and its ripple stays inside its corners. */
@Composable
internal fun Modifier.cardButton(shape: Shape, borderColor: Color, onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    return this
        .pressScale(interaction, pressedScale = 0.98f)
        .clip(shape)
        .border(1.dp, borderColor, shape)
        .clickable(interaction, LocalIndication.current, role = Role.Button, onClick = onClick)
}

/**
 * A bordered banner card that opens something: 18 dp [icon], a 14 sp medium title, a 13 sp body and a chevron.
 * The whole card is the button.
 */
@Composable
internal fun BannerCard(
    @DrawableRes icon: Int,
    title: String,
    body: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LumynoidTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .cardButton(LumynoidShapes.card, colors.borderStrong, onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LucideIcon(icon, contentDescription = null, size = 18.dp, tint = colors.text)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.text)
            if (body != null) Text(body, style = MaterialTheme.typography.bodySmall, color = colors.text2)
        }
        LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 18.dp, tint = colors.text3)
    }
}

/** A clickable field that opens a picker: label above, 48 dp bordered box with an icon, a mono value and a trailing note. */
@Composable
internal fun PickerField(
    label: String,
    @DrawableRes icon: Int,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingText: String? = null,
    enabled: Boolean = true,
    errorText: String? = null,
) {
    val colors = LumynoidTheme.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal), color = colors.text2)
        Row(
            Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(LumynoidShapes.card)
                .border(1.dp, if (errorText == null) colors.borderStrong else colors.error, LumynoidShapes.card)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
                .then(if (errorText != null) Modifier.semantics { error(errorText) } else Modifier)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LucideIcon(icon, contentDescription = null, size = 18.dp, tint = colors.text)
            Text(
                value,
                Modifier.weight(1f),
                style = LumynoidTheme.mono.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                color = if (enabled) colors.text else colors.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trailingText != null) {
                Text(trailingText, style = MaterialTheme.typography.bodySmall, color = colors.text3, maxLines = 1)
            }
        }
        if (errorText != null) Text(errorText, style = MaterialTheme.typography.labelSmall, color = colors.error)
    }
}

/** A 13 sp text-2 line led by a 14 dp icon, for short facts under a form. */
@Composable
internal fun InfoLine(@DrawableRes icon: Int, text: String, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(modifier, verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LucideIcon(icon, contentDescription = null, size = 15.dp, tint = colors.text2, modifier = Modifier.padding(top = 1.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = colors.text2)
    }
}

/** A small capsule tag: an optional 11 dp icon and 12 sp text in text-2 inside a strong border. */
@Composable
internal fun TagChip(text: String, @DrawableRes icon: Int? = null, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(
        modifier.border(1.dp, colors.borderStrong, CircleShape).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) LucideIcon(icon, contentDescription = null, size = 11.dp, tint = colors.text2)
        Text(text, style = MaterialTheme.typography.labelSmall, color = colors.text2)
    }
}

/** Transparent room around the menu card inside its popup window, so the window does not clip the shadow. */
private val MenuShadowSide = 12.dp
private val MenuShadowTop = 4.dp
private val MenuShadowBottom = 24.dp

/**
 * The floating menu: a 272 dp card in the page colour with a 1 dp border and a soft shadow, at the end edge right under
 * its anchor. Put it in a [Box] with the button that opens it, and fill it with [LumynoidMenuItem]s. The popup takes
 * focus, so Back and a tap outside call [onDismiss].
 */
@Composable
internal fun LumynoidMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val colors = LumynoidTheme.colors
    val density = LocalDensity.current
    val position = remember(density) {
        with(density) {
            MenuPosition(side = MenuShadowSide.roundToPx(), top = MenuShadowTop.roundToPx(), bottom = MenuShadowBottom.roundToPx())
        }
    }
    Popup(popupPositionProvider = position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        // A tap on the transparent shadow room is outside the card, so it dismisses like any outside tap.
        Box(
            Modifier
                .pointerInput(onDismiss) {
                    val side = MenuShadowSide.toPx()
                    val top = MenuShadowTop.toPx()
                    val bottom = MenuShadowBottom.toPx()
                    detectTapGestures(onTap = { at ->
                        val onCard = at.x in side..(size.width - side) && at.y in top..(size.height - bottom)
                        if (!onCard) onDismiss()
                    })
                }
                .padding(start = MenuShadowSide, end = MenuShadowSide, top = MenuShadowTop, bottom = MenuShadowBottom),
        ) {
            // Grows out of the corner of the button that opened it.
            val opened = remember { MutableTransitionState(false).apply { targetState = true } }
            AnimatedVisibility(
                visibleState = opened,
                enter = fadeIn(tween(LumynoidMotion.SHORT)) +
                    scaleIn(
                        tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing),
                        initialScale = 0.85f,
                        transformOrigin = TransformOrigin(1f, 0f),
                    ),
            ) {
            Column(
                Modifier
                    .width(272.dp)
                    .shadow(16.dp, LumynoidShapes.card, ambientColor = MenuShadow, spotColor = MenuShadow)
                    .background(colors.bg, LumynoidShapes.card)
                    .border(1.dp, colors.border, LumynoidShapes.card)
                    .clip(LumynoidShapes.card)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp),
                content = content,
            )
            }
        }
    }
}

private val MenuShadow = Color(0x38000000)

/** Places the card's end edge on the anchor's end edge and its top on the anchor's bottom, flipping up when it would not fit. */
private class MenuPosition(val side: Int, val top: Int, val bottom: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val rawX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width + side
        else anchorBounds.left - side
        val minX = -side
        val maxX = windowSize.width - popupContentSize.width + side
        val x = if (maxX < minX) minX else rawX.coerceIn(minX, maxX)
        val below = anchorBounds.bottom - top
        val y = if (below + popupContentSize.height - bottom <= windowSize.height) below
        else (anchorBounds.top - popupContentSize.height + bottom).coerceAtLeast(-top)
        return IntOffset(x, y)
    }
}

/**
 * One row of a [LumynoidMenu]: 15 dp icon and 15 sp text, 42 dp tall, with an optional [detail] line under it. A disabled row turns
 * text-3 and shows [disabledReason] there instead. [divider] draws a border line above the row and gives it 10 dp of room above and below.
 * Close the menu in [onClick] before acting.
 */
@Composable
internal fun LumynoidMenuItem(
    text: String,
    onClick: () -> Unit,
    @DrawableRes icon: Int? = null,
    enabled: Boolean = true,
    disabledReason: String? = null,
    divider: Boolean = false,
    detail: String? = null,
) {
    val colors = LumynoidTheme.colors
    val tint = if (enabled) colors.text else colors.text3
    val note = disabledReason?.takeIf { !enabled } ?: detail
    val sectioned = divider || note != null
    if (divider) HorizontalDivider(thickness = 1.dp, color = colors.border)
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (sectioned) Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                else Modifier.height(42.dp).padding(horizontal = 14.dp),
            ),
        verticalArrangement = if (sectioned) Arrangement.spacedBy(4.dp) else Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) LucideIcon(icon, contentDescription = null, size = 15.dp, tint = tint)
            Text(
                text,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 20.sp),
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (note != null) {
            Text(
                note,
                Modifier.padding(start = if (icon != null) 25.dp else 0.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text2,
            )
        }
    }
}

/**
 * The sheet that asks for a name: icon and title, an optional [helper], the name field with the keyboard up, then
 * Cancel and [confirm]. Confirm stays disabled while the name is blank.
 */
@Composable
internal fun NameSheet(
    @DrawableRes icon: Int,
    title: String,
    helper: String?,
    label: String,
    confirm: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var name by remember { mutableStateOf(initial) }
    LumynoidBottomSheet(onDismiss) {
        val focus = remember { FocusRequester() }
        // Runs after the sheet's own content is composed, so the requester is attached.
        LaunchedEffect(focus) { focus.requestFocus() }
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LucideIcon(icon, contentDescription = null, size = 20.dp, tint = colors.text)
                Text(
                    title, Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
                    color = colors.text,
                )
            }
            if (helper != null) Text(helper, style = MaterialTheme.typography.bodyMedium, color = colors.text2)
            OnboardingField(label = label, value = name, onValueChange = { name = it }, modifier = Modifier.focusRequester(focus))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(stringResource(R.string.conversation_cancel), { close(onDismiss) }, Modifier.weight(1f))
                PrimaryButton(confirm, { close { onConfirm(name) } }, Modifier.weight(1f), enabled = name.isNotBlank())
            }
        }
    }
}

/**
 * A text-only action: Geist 15 sp medium in [color], 46 dp tall. [enabled] only gates the tap; pass the colour to show it. With
 * [wrap] the label may use several centred lines and the action grows with them and with large text, so a long one keeps its end.
 */
@Composable
internal fun TextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = LumynoidTheme.colors.text,
    enabled: Boolean = true,
    wrap: Boolean = false,
) {
    Box(
        modifier
            .then(if (wrap) Modifier.heightIn(min = 46.dp) else Modifier.height(46.dp))
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = if (wrap) 8.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (wrap) {
            Text(text, style = MaterialTheme.typography.labelLarge, color = color, textAlign = TextAlign.Center)
        } else {
            Text(text, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
