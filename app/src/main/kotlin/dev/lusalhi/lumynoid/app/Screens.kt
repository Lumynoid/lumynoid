package dev.lusalhi.lumynoid.app

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.TaskEvent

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
) {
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
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                state.title.ifBlank { state.chatProjectName ?: stringResource(R.string.conversation_untitled) },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenConversations) { Text(stringResource(R.string.chat_conversations)) }
            TextButton(onClick = onOpenActionLog, enabled = state.conversationId != null) {
                Text(stringResource(R.string.chat_action_log))
            }
            TextButton(onClick = onNewConversation) { Text(stringResource(R.string.chat_new)) }
            ChatSettingsMenu(
                onOpenProvider, onOpenWebSearchSettings, onInstallSampleSkill, onInstallSkillPackage, onPickSkillInput,
                onRequestSkillInstall?.let { { enteringSkill = true } },
                skillAccountIds, { connectingAccount = it }, onRevokeSkillAccount,
            )
        }

        Box(Modifier.weight(1f)) {
            if (itemCount == 0) {
                if (state.providerConfigured) {
                    Text(
                        stringResource(R.string.chat_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    )
                } else {
                    SetupPrompt(R.string.setup_first, onOpenProvider, Modifier.align(Alignment.Center).padding(24.dp))
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(rows, key = { it.key }) { row ->
                        when (row) {
                            is ChatRow.Event -> EventRow(row.event, onOpenWebSearchSettings)
                            is ChatRow.TextOnlyFallback -> Text(
                                stringResource(R.string.chat_text_only_fallback),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                            is ChatRow.Activity -> ActivityCard(row, state.conversationId, onOpenArtifact)
                            is ChatRow.Approval -> ApprovalCard(row, state.approvalDeadlines[row.event.id]) {
                                onApprovalDecision(row.event.id, it)
                            }
                        }
                    }
                    state.live?.let { item(key = "live") { Bubble(it.text, fromUser = false) } }
                }
            }
        }

        if (!state.providerConfigured) {
            // An empty chat already shows the prompt and its button above.
            if (itemCount > 0) SetupBanner(onOpenProvider, Modifier.padding(16.dp))
        } else {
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
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text(stringResource(R.string.chat_input_hint)) },
                    modifier = Modifier.weight(1f),
                    maxLines = 5,
                )
                if (state.runningTaskId != null) {
                    Button(onClick = onStop) { Text(stringResource(R.string.chat_stop)) }
                } else {
                    Button(
                        onClick = {
                            val submitted = draft
                            sending = true
                            onSend(submitted) { accepted ->
                                if (accepted && draft == submitted) draft = ""
                                sending = false
                            }
                        },
                        enabled = draft.isNotBlank() && !sending,
                    ) { Text(stringResource(R.string.chat_send)) }
                }
            }
        }
    }
}

@Composable
private fun ChatSettingsMenu(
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
        TextButton(onClick = { expanded = true }) { Text(stringResource(R.string.chat_settings_menu)) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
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
private fun EventRow(event: TaskEvent, onOpenWebSearchSettings: () -> Unit) {
    when (event) {
        is TaskEvent.UserMessage -> Bubble(event.text, fromUser = true)
        is TaskEvent.AssistantMessage -> Bubble(event.text, fromUser = false)
        is TaskEvent.ToolCallRequested -> Bubble(event.assistantText, fromUser = false)
        is TaskEvent.ProviderSwitched -> Text(
            stringResource(
                R.string.chat_provider_switched, event.primaryName, event.backupName,
                stringResource(event.reason.messageRes()),
            ),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        is TaskEvent.TaskFailed -> Column(Modifier.padding(horizontal = 4.dp)) {
            Text(
                stringResource(event.reason.messageRes()),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (event.reason == FailureReason.WEB_SEARCH_EXHAUSTED) {
                TextButton(onClick = onOpenWebSearchSettings) {
                    Text(stringResource(R.string.web_search_open_settings))
                }
            }
        }
        is TaskEvent.TaskCancelled -> Text(
            stringResource(R.string.task_cancelled),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        else -> Unit
    }
}

@Composable
private fun Bubble(text: String, fromUser: Boolean) {
    Box(Modifier.fillMaxWidth(), contentAlignment = if (fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            val padding = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            if (fromUser) {
                Text(text, padding, style = MaterialTheme.typography.bodyLarge)
            } else {
                AssistantMarkdown(text, padding)
            }
        }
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
