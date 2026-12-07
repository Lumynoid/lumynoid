package dev.lusalhi.lumynoid.app

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.delay

/** What the line above the composer says while a task runs. */
internal enum class StatusLine { NONE, WAITING, WORKING }

/** "Waiting for you" while the running task has an approval the user can still decide; "Working" otherwise. */
internal fun statusLine(rows: List<ChatRow>, runningTaskId: String?, deadlines: Map<String, Long>, now: Long): StatusLine {
    if (runningTaskId == null) return StatusLine.NONE
    val waiting = rows.any {
        it is ChatRow.Approval && it.event.taskId == runningTaskId && it.canDecide(deadlines[it.event.id], now)
    }
    return if (waiting) StatusLine.WAITING else StatusLine.WORKING
}

/** The icon beside a failure message. Every reason has one; `gauge` and `key_round` read in the text colour. */
@DrawableRes
internal fun failureIcon(reason: FailureReason): Int = when (reason) {
    FailureReason.AUTH_FAILED -> R.drawable.ic_lucide_key_round
    FailureReason.RATE_LIMITED, FailureReason.QUOTA_EXHAUSTED, FailureReason.BUDGET_EXHAUSTED,
    FailureReason.CONTEXT_LIMIT_EXCEEDED,
    -> R.drawable.ic_lucide_gauge
    FailureReason.NETWORK, FailureReason.ROUTE_EXHAUSTED -> R.drawable.ic_lucide_wifi_off
    FailureReason.SERVER, FailureReason.MALFORMED_TOOL_CALL -> R.drawable.ic_lucide_octagon_x
    FailureReason.INTERRUPTED -> R.drawable.ic_lucide_circle_alert
    FailureReason.TOOL_DENIED, FailureReason.APPROVAL_DENIED -> R.drawable.ic_lucide_ban
    FailureReason.APPROVAL_EXPIRED -> R.drawable.ic_lucide_clock
    FailureReason.APPROVAL_CHANGED -> R.drawable.ic_lucide_triangle_alert
    FailureReason.WEB_SEARCH_EXHAUSTED -> R.drawable.ic_lucide_globe
    FailureReason.SKILL_INSTALL_FAILED, FailureReason.SKILL_CATALOG_UNREADABLE -> R.drawable.ic_lucide_puzzle
}

internal fun failureIconUsesText(@DrawableRes icon: Int): Boolean =
    icon == R.drawable.ic_lucide_gauge || icon == R.drawable.ic_lucide_key_round

/** The elapsed-realtime clock, refreshed on resume and at each approval deadline, so expiry shows without a new event. */
@Composable
private fun rememberElapsedNow(deadlines: Collection<Long>): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LifecycleResumeEffect(Unit) {
        now = SystemClock.elapsedRealtime()
        onPauseOrDispose {}
    }
    val next = deadlines.filter { it > now }.minOrNull()
    LaunchedEffect(next) {
        if (next != null) {
            delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            now = maxOf(SystemClock.elapsedRealtime(), next)
        }
    }
    return now
}

@Composable
internal fun ChatScreen(
    state: ChatState,
    onSend: (String, (Boolean) -> Unit) -> Unit,
    onStop: () -> Unit,
    onOpenProvider: () -> Unit,
    onOpenWebSearchSettings: () -> Unit,
    onInstallSampleSkill: (() -> Unit)?,
    onOpenConversations: () -> Unit,
    onNewConversation: () -> Unit,
    onApprovalDecision: (String, ApprovalDecision) -> Unit,
    onOpenActionLog: () -> Unit,
    onOpenArtifact: (ArtifactIdentity) -> Unit,
    onInstallSkillPackage: (() -> Unit)? = null,
    onRequestSkillInstall: ((String) -> Unit)? = null,
    onSkillSourceDecision: ((SkillSourceChoices, String?) -> Unit)? = null,
    skillAccountIds: Set<String> = emptySet(),
    onConnectSkillAccount: (String, String) -> Unit = { _, _ -> },
    onRevokeSkillAccount: (String) -> Unit = {},
    onPickSkillInput: (() -> Unit)? = null,
    onClearSkillInput: () -> Unit = {},
    /** Approval ids whose setup sheet was already offered. The caller keeps them across screens. */
    shownSetupSheetIds: List<String> = emptyList(),
    onSetupSheetShown: (String) -> Unit = {},
) {
    val colors = LumynoidTheme.colors
    val draftState = key(state.composerKey) { rememberSaveable { mutableStateOf("") } }
    var draft by draftState
    var sending by remember(draftState) { mutableStateOf(false) }
    var enteringSkill by remember(state.composerKey) { mutableStateOf(false) }
    var connectingAccount by remember(state.composerKey) { mutableStateOf<String?>(null) }
    if (enteringSkill && onRequestSkillInstall != null) {
        SkillSettingInput(R.string.chat_skill_discover, R.string.chat_skill_name_or_url, KeyboardType.Text,
            onDismiss = { enteringSkill = false }, onSubmit = onRequestSkillInstall)
    }
    val sources = state.skillSourceChoices
    if (!enteringSkill && sources != null && onSkillSourceDecision != null) {
        key(sources.taskId) {
            SkillSourceDialog(sources.urls) { onSkillSourceDecision(sources, it) }
        }
    }
    connectingAccount?.let { skill ->
        SkillSettingInput(R.string.chat_skill_pair_title, R.string.chat_skill_credential, KeyboardType.Password,
            onDismiss = { connectingAccount = null }, onSubmit = { onConnectSkillAccount(skill, it) })
    }
    val listState = rememberLazyListState()
    val liveText = state.live?.text.orEmpty()
    val rows = remember(state.events) { chatRows(state.events) }
    val itemCount = rows.size + if (state.live != null) 1 else 0
    val focus = state.approvalFocus
    val focusIndex = remember(rows, focus) { if (focus == null) -1 else rows.indexOfFirst { it.key == focus.eventId } }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val now = rememberElapsedNow(state.approvalDeadlines.values)
    val status = statusLine(rows, state.runningTaskId, state.approvalDeadlines, now)

    // The setup sheet opens once per approval id. Swiping it away only hides it; the card stays pending in the chat.
    var sheetApprovalId by rememberSaveable { mutableStateOf<String?>(null) }
    val offered = setupSheetApproval(rows, state.approvalDeadlines, now, shownSetupSheetIds)
    LaunchedEffect(offered?.event?.approval?.id) {
        val id = offered?.event?.approval?.id ?: return@LaunchedEffect
        onSetupSheetShown(id)
        sheetApprovalId = id
    }
    val sheetRow = sheetApprovalId?.let { id ->
        rows.firstOrNull {
            it is ChatRow.Approval && it.event.approval.id == id && it.canDecide(state.approvalDeadlines[it.event.id], now)
        } as? ChatRow.Approval
    }
    if (sheetRow != null) {
        WorkspaceSetupSheet(
            row = sheetRow,
            onDecision = {
                sheetApprovalId = null
                onApprovalDecision(sheetRow.event.id, it)
            },
            onDismiss = { sheetApprovalId = null },
        )
    }

    LaunchedEffect(focus, focusIndex) {
        if (focusIndex >= 0) {
            focusManager.clearFocus()
            keyboard?.hide()
            listState.scrollToItem(focusIndex)
        }
    }
    LaunchedEffect(state.conversationId, itemCount, liveText.length, focus) {
        if (focus == null && itemCount > 0) listState.scrollToItem(itemCount - 1)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        ChatTopBar(
            title = state.title.ifBlank { stringResource(R.string.conversation_untitled) },
            projectName = state.chatProjectName,
            onOpenConversations = onOpenConversations,
        ) {
            ChatSettingsMenu(
                onNewConversation, onOpenActionLog, state.conversationId != null,
                onOpenProvider, onOpenWebSearchSettings, onInstallSampleSkill, onInstallSkillPackage, onPickSkillInput,
                onRequestSkillInstall?.let { { enteringSkill = true } },
                skillAccountIds, { connectingAccount = it }, onRevokeSkillAccount,
            )
        }

        Box(Modifier.weight(1f)) {
            if (itemCount == 0) {
                if (state.providerConfigured) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
                    ) {
                        Text(
                            stringResource(R.string.chat_greeting),
                            style = MaterialTheme.typography.headlineLarge,
                            color = colors.text,
                        )
                        Text(stringResource(R.string.chat_empty), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text2)
                    }
                } else {
                    SetupPrompt(R.string.setup_first, onOpenProvider, Modifier.align(Alignment.Center).padding(24.dp))
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(rows, key = { it.key }) { row ->
                        when (row) {
                            is ChatRow.Event -> EventRow(row.event, state.conversationId != null, onOpenWebSearchSettings, onOpenActionLog)
                            is ChatRow.TextOnlyFallback -> CenteredNote(R.drawable.ic_lucide_info, stringResource(R.string.chat_text_only_fallback))
                            is ChatRow.Activity -> ActivityCard(row, state.conversationId, state.runningTaskId, onOpenArtifact)
                            is ChatRow.Approval -> ApprovalCard(row, state.approvalDeadlines[row.event.id]) {
                                onApprovalDecision(row.event.id, it)
                            }
                        }
                    }
                    state.live?.let { item(key = "live") { AssistantText(it.text) } }
                }
            }
        }

        if (!state.providerConfigured) {
            // An empty chat already shows the prompt and its button above.
            if (itemCount > 0) SetupBanner(onOpenProvider, Modifier.padding(16.dp))
        } else {
            StatusRow(status)
            state.skillInputName?.let { name ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.chat_skill_input_selected, name), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = onClearSkillInput) { Text(stringResource(R.string.chat_skill_input_remove)) }
                }
            }
            Composer(
                draft = draft,
                onDraft = { draft = it },
                running = state.runningTaskId != null,
                canSend = draft.isNotBlank() && !sending,
                onSend = {
                    val submitted = draft
                    sending = true
                    onSend(submitted) { accepted ->
                        if (accepted && draft == submitted) draft = ""
                        sending = false
                    }
                },
                onStop = onStop,
            )
        }
    }
}

@Composable
private fun ChatTopBar(
    title: String,
    projectName: String?,
    onOpenConversations: () -> Unit,
    actions: @Composable () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidTopBar(
        title = title,
        navigation = {
            LumynoidIconButton(
                R.drawable.ic_lucide_menu, stringResource(R.string.chat_conversations), onOpenConversations, iconSize = 22.dp,
            )
        },
        actions = { actions() },
        titleContent = if (projectName == null) null else {
            {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 15.sp, lineHeight = 20.sp),
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        LucideIcon(R.drawable.ic_lucide_folder, contentDescription = null, size = 12.dp, tint = colors.text2)
                        Text(
                            projectName,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                            color = colors.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun StatusRow(status: StatusLine) {
    val colors = LumynoidTheme.colors
    when (status) {
        StatusLine.NONE -> Unit
        StatusLine.WAITING -> Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(7.dp).background(colors.signal, CircleShape))
            Text(stringResource(R.string.chat_status_waiting), style = MaterialTheme.typography.bodySmall, color = colors.signalText)
        }
        StatusLine.WORKING -> Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Spinner(13.dp, colors.text2)
            Text(stringResource(R.string.chat_status_working), style = MaterialTheme.typography.bodySmall, color = colors.text2)
        }
    }
}

@Composable
private fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    running: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val dark = isSystemInDarkTheme()
    val shape = LumynoidShapes.composer
    val hint = stringResource(R.string.chat_input_hint)
    val stopLabel = stringResource(R.string.chat_stop)
    val bodyStyle = MaterialTheme.typography.bodyLarge
    // The hint lives in the field's decoration, so TalkBack reads it with the field. The button keeps its own focus.
    BasicTextField(
        value = draft,
        onValueChange = onDraft,
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, end = 12.dp, bottom = 12.dp),
        textStyle = bodyStyle.copy(color = colors.text),
        cursorBrush = SolidColor(colors.signal),
        maxLines = 5,
        decorationBox = { inner ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (dark) Modifier
                        else Modifier.shadow(6.dp, shape, ambientColor = Color(0x14000000), spotColor = Color(0x14000000)),
                    )
                    .background(if (dark) colors.fill else colors.bg, shape)
                    .border(1.dp, colors.borderStrong, shape)
                    .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    if (draft.isEmpty()) Text(hint, style = bodyStyle, color = colors.text3)
                    inner()
                }
                if (running) {
                    ComposerButton(enabled = true, onClick = onStop, containerColor = colors.signal) {
                        Box(
                            Modifier
                                .size(13.dp)
                                .background(colors.onSignal, RoundedCornerShape(3.dp))
                                .semantics { contentDescription = stopLabel },
                        )
                    }
                } else {
                    ComposerButton(
                        enabled = canSend,
                        onClick = onSend,
                        containerColor = if (canSend) colors.signal else colors.fillStrong,
                    ) {
                        LucideIcon(
                            R.drawable.ic_lucide_arrow_up,
                            stringResource(R.string.chat_send),
                            size = 18.dp,
                            tint = if (canSend) colors.onSignal else colors.text3,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun ComposerButton(
    enabled: Boolean,
    onClick: () -> Unit,
    containerColor: Color,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(containerColor)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun ChatSettingsMenu(
    onNewConversation: () -> Unit,
    onOpenActionLog: () -> Unit,
    actionLogEnabled: Boolean,
    onOpenProvider: () -> Unit,
    onOpenWebSearchSettings: () -> Unit,
    onInstallSampleSkill: (() -> Unit)?,
    onInstallSkillPackage: (() -> Unit)?,
    onPickSkillInput: (() -> Unit)?,
    onRequestSkillInstall: (() -> Unit)?,
    skillAccountIds: Set<String>,
    onConnectSkillAccount: (String) -> Unit,
    onRevokeSkillAccount: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        LumynoidIconButton(
            R.drawable.ic_lucide_ellipsis_vertical, stringResource(R.string.chat_more), { expanded = true }, iconSize = 20.dp,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_menu_new)) },
                onClick = {
                    expanded = false
                    onNewConversation()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_log_title)) },
                enabled = actionLogEnabled,
                onClick = {
                    expanded = false
                    onOpenActionLog()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_settings)) },
                onClick = {
                    expanded = false
                    onOpenProvider()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.web_search_settings_title)) },
                onClick = {
                    expanded = false
                    onOpenWebSearchSettings()
                },
            )
            if (onInstallSampleSkill != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_sample_skill)) },
                    onClick = {
                        expanded = false
                        onInstallSampleSkill()
                    },
                )
            }
            if (onInstallSkillPackage != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_skill_package)) },
                    onClick = { expanded = false; onInstallSkillPackage() },
                )
            }
            if (onRequestSkillInstall != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_skill_discover)) },
                    onClick = { expanded = false; onRequestSkillInstall() },
                )
            }
            for (skill in skillAccountIds) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_skill_pair_menu, skill)) },
                    onClick = { expanded = false; onConnectSkillAccount(skill) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_skill_revoke_menu, skill)) },
                    onClick = { expanded = false; onRevokeSkillAccount(skill) },
                )
            }
            if (onPickSkillInput != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_skill_input_pick)) },
                    onClick = { expanded = false; onPickSkillInput() },
                )
            }
        }
    }
}

@Composable
private fun SkillSourceDialog(urls: List<String>, onDecision: (String?) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDecision(null) },
        title = { Text(stringResource(R.string.chat_skill_choose_source)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                for (url in urls) {
                    TextButton(onClick = { onDecision(url) }, modifier = Modifier.fillMaxWidth()) {
                        Text(url)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDecision(null) }) { Text(stringResource(R.string.conversation_cancel)) }
        },
    )
}

@Composable
private fun SkillSettingInput(
    @StringRes title: Int,
    @StringRes label: Int,
    keyboardType: KeyboardType,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    // A credential must not be stored in saved instance state.
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                value, { if (it.length <= 2_048) value = it },
                label = { Text(stringResource(label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                visualTransformation = if (keyboardType == KeyboardType.Password) PasswordVisualTransformation()
                    else VisualTransformation.None,
            )
        },
        confirmButton = {
            TextButton(enabled = value.isNotBlank(), onClick = { onSubmit(value.trim()); onDismiss() }) {
                Text(stringResource(R.string.chat_skill_review))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.conversation_cancel)) }
        },
    )
}

@Composable
private fun EventRow(
    event: TaskEvent,
    canOpenActionLog: Boolean,
    onOpenWebSearchSettings: () -> Unit,
    onOpenActionLog: () -> Unit,
) {
    when (event) {
        is TaskEvent.UserMessage -> UserBubble(event.text)
        is TaskEvent.AssistantMessage -> AssistantText(event.text)
        is TaskEvent.ToolCallRequested -> AssistantText(event.assistantText)
        is TaskEvent.ProviderSwitched -> CenteredNote(
            R.drawable.ic_lucide_shuffle,
            stringResource(
                R.string.chat_provider_switched, event.primaryName, event.backupName,
                stringResource(event.reason.messageRes()),
            ),
        )
        is TaskEvent.TaskFailed ->
            if (event.reason == FailureReason.INTERRUPTED) InterruptedRow()
            else FailureBlock(event.reason, canOpenActionLog, onOpenWebSearchSettings, onOpenActionLog)
        is TaskEvent.TaskCancelled -> {
            val colors = LumynoidTheme.colors
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(11.dp).background(colors.text3, RoundedCornerShape(2.dp)))
                Text(stringResource(R.string.task_cancelled), style = MaterialTheme.typography.labelSmall, color = colors.text3)
            }
        }
        else -> Unit
    }
}

@Composable
private fun CenteredNote(@DrawableRes icon: Int, text: String) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        LucideIcon(icon, contentDescription = null, size = 13.dp, tint = colors.text3)
        Text(text, style = MaterialTheme.typography.labelSmall, color = colors.text3, textAlign = TextAlign.Center)
    }
}

@Composable
private fun InterruptedRow() {
    val colors = LumynoidTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().border(1.dp, colors.border, shape).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_circle_alert, contentDescription = null, size = 14.dp, tint = colors.text2)
        Text(stringResource(FailureReason.INTERRUPTED.messageRes()), style = MaterialTheme.typography.bodySmall, color = colors.text2)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FailureBlock(
    reason: FailureReason,
    canOpenActionLog: Boolean,
    onOpenWebSearchSettings: () -> Unit,
    onOpenActionLog: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val shape = LumynoidShapes.card
    val icon = failureIcon(reason)
    Column(
        Modifier.fillMaxWidth().border(1.dp, colors.borderStrong, shape).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LucideIcon(
                icon,
                contentDescription = null,
                size = 18.dp,
                tint = if (failureIconUsesText(icon)) colors.text else colors.error,
            )
            Text(
                stringResource(reason.messageRes()),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (reason == FailureReason.WEB_SEARCH_EXHAUSTED) {
                SmallPill(stringResource(R.string.web_search_open_settings), onOpenWebSearchSettings)
            }
            SmallPill(stringResource(R.string.chat_see_action_log), onOpenActionLog, enabled = canOpenActionLog)
        }
    }
}

@Composable
private fun SmallPill(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    val colors = LumynoidTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.height(38.dp),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.text, disabledContentColor = colors.text3),
        border = BorderStroke(1.dp, colors.borderStrong),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp))
    }
}

@Composable
private fun UserBubble(text: String) {
    val colors = LumynoidTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(shape = RoundedCornerShape(18.dp), color = colors.fill, contentColor = colors.text, modifier = Modifier.widthIn(max = 280.dp)) {
            Text(
                text,
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

/** Assistant text sits on the page with no bubble, full width. */
@Composable
private fun AssistantText(text: String) {
    CompositionLocalProvider(LocalContentColor provides LumynoidTheme.colors.text) {
        AssistantMarkdown(text, Modifier.fillMaxWidth())
    }
}

internal fun FailureReason.messageRes(): Int = when (this) {
    FailureReason.AUTH_FAILED -> R.string.error_auth_failed
    FailureReason.RATE_LIMITED -> R.string.error_rate_limited
    FailureReason.QUOTA_EXHAUSTED -> R.string.error_quota_exhausted
    FailureReason.NETWORK -> R.string.error_network
    FailureReason.SERVER -> R.string.error_server
    FailureReason.SKILL_INSTALL_FAILED -> R.string.error_skill_install_failed
    FailureReason.SKILL_CATALOG_UNREADABLE -> R.string.error_skill_catalog_unreadable
    FailureReason.INTERRUPTED -> R.string.error_interrupted
    FailureReason.TOOL_DENIED -> R.string.error_tool_denied
    FailureReason.APPROVAL_DENIED -> R.string.error_approval_denied
    FailureReason.APPROVAL_EXPIRED -> R.string.error_approval_expired
    FailureReason.APPROVAL_CHANGED -> R.string.error_approval_changed
    FailureReason.MALFORMED_TOOL_CALL -> R.string.error_malformed_tool_call
    FailureReason.BUDGET_EXHAUSTED -> R.string.error_budget_exhausted
    FailureReason.ROUTE_EXHAUSTED -> R.string.chat_failure_route_exhausted
    FailureReason.WEB_SEARCH_EXHAUSTED -> R.string.web_search_exhausted
    FailureReason.CONTEXT_LIMIT_EXCEEDED -> R.string.error_context_limit_exceeded
}

@StringRes
internal fun ProviderSwitchReason.messageRes(): Int = when (this) {
    ProviderSwitchReason.RATE_LIMITED -> R.string.chat_switch_rate_limited
    ProviderSwitchReason.QUOTA_EXHAUSTED -> R.string.chat_switch_quota_exhausted
    ProviderSwitchReason.AUTH_FAILED -> R.string.chat_switch_auth_failed
    ProviderSwitchReason.TOOLS_UNSUPPORTED -> R.string.chat_switch_tools_unsupported
}

/** Offers the saved crash report. Shown above every screen, so a crash during first-run setup can be shared too. */
@Composable
fun CrashBanner(onShare: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                stringResource(R.string.crash_banner_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                stringResource(R.string.crash_banner_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.crash_dismiss)) }
                TextButton(onClick = onShare) { Text(stringResource(R.string.crash_share)) }
            }
        }
    }
}

/** Shown in place of an empty list or chat while no provider is set up: what to do, and the button that does it. */
@Composable
fun SetupPrompt(@StringRes message: Int, onOpenProvider: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Button(onClick = onOpenProvider) { Text(stringResource(R.string.chat_open_provider)) }
    }
}

/** A one-line reminder with the setup button, for screens that already show content. */
@Composable
fun SetupBanner(onOpenProvider: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.chat_needs_provider), Modifier.weight(1f))
        Button(onClick = onOpenProvider) { Text(stringResource(R.string.chat_open_provider)) }
    }
}
