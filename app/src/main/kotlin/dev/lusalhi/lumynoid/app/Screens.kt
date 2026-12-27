package dev.lusalhi.lumynoid.app

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.GoalStatus
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProjectGoal
import dev.lusalhi.lumynoid.core.ProjectGoals
import dev.lusalhi.lumynoid.core.ProviderSummary
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.TaskEvent
import kotlinx.coroutines.delay
import java.util.Locale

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
    onOpenConversations: () -> Unit,
    onNewConversation: () -> Unit,
    onApprovalDecision: (String, ApprovalDecision) -> Unit,
    onOpenActionLog: () -> Unit,
    onOpenArtifact: (ArtifactIdentity) -> Unit,
    /** Opens the page of a canvas, by the ID of its event (AD-36). */
    onOpenCanvas: (String) -> Unit = {},
    /** Sends the answer of a form by the ID of its event (AD-37); [formSends] tells what became of it. */
    onSendForm: (formId: String, json: String) -> Unit = { _, _ -> },
    formSends: Map<String, FormSendState> = emptyMap(),
    /** Approval ids whose setup sheet was already offered. The caller keeps them across screens. */
    shownSetupSheetIds: List<String> = emptyList(),
    onSetupSheetShown: (String) -> Unit = {},
    /** The latest output of the open process row in the list; null while no row is open. */
    processLog: ProcessLogTail? = null,
    onStopProcess: (String) -> Unit = {},
    onPreviewProcess: (String) -> Unit = {},
    onWatchProcessLog: (String?) -> Unit = {},
    onRevokeShellGrant: () -> Unit = {},
    /** Starts a new task that carries on from the one that stopped at its call limit (AD-26). */
    onContinue: (String) -> Unit = {},
    /** Opens the system document picker for files to attach to the next message (AD-33). */
    onAttach: () -> Unit = {},
    /** Opens the system photo picker, or the document picker for images only where there is none (AD-33). */
    onAttachPhotos: () -> Unit = {},
    onRemoveAttachment: (StagedAttachment) -> Unit = {},
    /** The newest goal of the open chat (AD-35); null while it has none. */
    goal: ProjectGoal? = null,
    /** The goal the chat's project is busy with, in this chat or another one; null in a plain chat. */
    projectGoal: ProjectGoal? = null,
    goalControls: GoalControls = GoalControls(),
    /** Names of the connected services that are on, for the + menu (AD-38). */
    connectors: List<String> = emptyList(),
    onOpenConnectors: () -> Unit = {},
    /** The notes of the chat's project, for the Undo on the card of an update of them (AD-35); null in a plain chat. */
    memory: MemoryUi? = null,
    /** Picks a saved model for this chat from the next message on. */
    onSelectModel: (providerId: String, modelId: String) -> Unit = { _, _ -> },
    /** Makes this chat follow the app-wide default model again. */
    onUseDefaultModel: () -> Unit = {},
    /** Loads the providers' full model lists while the user searches in the picker. */
    modelListActions: ModelListActions = ModelListActions(),
    /** Shares or saves the open chat as a text file, for a bug report. */
    chatExport: ChatExport = ChatExport(),
) {
    val colors = LumynoidTheme.colors
    var exporting by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    val draftState = key(state.composerKey) { rememberSaveable { mutableStateOf("") } }
    var draft by draftState
    var sending by remember(draftState) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val liveText = state.live?.text.orEmpty()
    val goalActive = goal?.status == GoalStatus.ACTIVE
    val openGoal = goal?.takeIf { it.isOpen }
    var goalMode by key(state.composerKey) { rememberSaveable { mutableStateOf(false) } }
    // A goal that arrived meanwhile, such as one the agent proposed, takes the place of the one being written; the text stays as a message.
    val writingGoal = goalMode && openGoal == null
    LaunchedEffect(state.composerKey, openGoal != null) { if (openGoal != null) goalMode = false }
    var showGoal by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    if (showGoal && openGoal != null) {
        GoalSheet(
            openGoal, state.events,
            onEdit = { text, onResult -> goalControls.onEdit(openGoal.id, text, onResult) },
            onEnd = {
                showGoal = false
                goalControls.onEnd(openGoal.id)
            },
            onDismiss = { showGoal = false },
        )
    }
    val rows = remember(state.events, goalActive) { chatRows(state.events, goalActive) }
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

    var showModelPicker by rememberSaveable { mutableStateOf(false) }
    val activeModel = state.activeModel
    val pickerProviders = modelPickerProviders(state.modelChoices)
    // Losing every saved model (for example, the last provider was deleted) closes the picker for good.
    LaunchedEffect(pickerProviders.isEmpty()) { if (pickerProviders.isEmpty()) showModelPicker = false }
    if (showModelPicker && pickerProviders.isNotEmpty()) {
        ModelPickerSheet(
            providers = pickerProviders,
            defaultModel = state.defaultModel,
            activeModel = activeModel,
            pickedModel = state.pickedModel,
            lists = state.modelLists,
            listActions = modelListActions,
            onDismiss = { showModelPicker = false },
            onUseDefault = {
                showModelPicker = false
                onUseDefaultModel()
            },
            onChoose = { providerId, modelId ->
                showModelPicker = false
                onSelectModel(providerId, modelId)
            },
        )
    }

    if (exporting) ChatExportSheet(chatExport, onDismiss = { exporting = false })

    val strip = processStrip(state.processes)
    var showProcesses by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    if (showProcesses && strip != null) {
        BackgroundProcessSheet(
            processes = state.processes,
            chatId = state.conversationId,
            log = processLog,
            onStop = onStopProcess,
            onPreview = onPreviewProcess,
            onWatchLog = onWatchProcessLog,
            onDismiss = { showProcesses = false },
        )
    }

    LaunchedEffect(focus, focusIndex) {
        if (focusIndex >= 0) {
            focusManager.clearFocus()
            keyboard?.hide()
            listState.scrollToItem(focusIndex)
        }
    }
    val openFormIndex = remember(rows) { openFormIndex(rows) }
    LaunchedEffect(state.conversationId, rows.getOrNull(openFormIndex)?.key, focus) {
        if (focus == null && openFormIndex >= 0) listState.scrollToItem(openFormIndex)
    }
    // A scroll by the user decides what the list follows from then on. Sending and a card that needs an answer go back to the newest row.
    var follow by rememberSaveable(state.conversationId) { mutableStateOf(ChatFollow.NEWEST) }
    LaunchedEffect(listState, state.conversationId) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) {
                follow = ChatFollow.OFF
            } else if (follow == ChatFollow.OFF && !listState.canScrollForward) {
                follow = ChatFollow.END
            }
        }
    }
    val openCard = rows.lastOrNull { it is ChatRow.Approval && it.canDecide(state.approvalDeadlines[it.event.id], now) }?.key
    LaunchedEffect(openCard) { if (openCard != null) follow = ChatFollow.NEWEST }
    var opened by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    // A card is saved a moment before it can be answered, and only then shows its buttons: openCard is a key to follow that growth too.
    LaunchedEffect(state.conversationId, rows, itemCount, liveText.length, focus, openFormIndex, openCard, follow) {
        if (itemCount == 0) return@LaunchedEffect
        val opening = !opened
        opened = true
        // An open form keeps its place, except for a card: the task waits for its answer.
        if (focus != null || (openFormIndex >= 0 && openCard == null)) return@LaunchedEffect
        // A chat opens at its newest row; only what comes after that glides in.
        if (opening) listState.requestScrollToItem(itemCount - 1)
        listState.keepInView(follow)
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
            ChatMenu(onNewConversation, onOpenActionLog, onExport = { exporting = true }, hasConversation = state.conversationId != null)
        }

        Box(Modifier.weight(1f)) {
            if (itemCount == 0) {
                if (state.providerConfigured) {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
                    ) {
                        AppearOnce {
                            Text(
                                stringResource(R.string.chat_greeting),
                                style = MaterialTheme.typography.headlineLarge,
                                color = colors.text,
                            )
                        }
                        AppearOnce(delayMillis = 90) {
                            Text(stringResource(R.string.chat_empty), style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = colors.text2)
                        }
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
                        // An answer that finished streaming replaces the live row in place, so it must not fade in again.
                        val replacesLive = row is ChatRow.Event &&
                            (row.event is TaskEvent.AssistantMessage || row.event is TaskEvent.ToolCallRequested)
                        Column(
                            Modifier.animateItem(
                                fadeInSpec = if (replacesLive) null else tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing),
                                // Rows move together: one by one they would slide over each other whenever the room for the list changes.
                                placementSpec = null,
                                fadeOutSpec = tween(LumynoidMotion.SHORT),
                            ),
                        ) {
                            when (row) {
                                is ChatRow.Event -> EventRow(
                                    row.event, row.canvasTitle, row.form, state.conversationId != null, onOpenWebSearchSettings, onOpenActionLog,
                                    onExport = { exporting = true },
                                )
                                is ChatRow.Canvas -> CanvasCard(row, onOpenCanvas)
                                is ChatRow.Form -> FormCard(row, formSends[row.event.id]) { formId, json ->
                                    follow = ChatFollow.NEWEST
                                    onSendForm(formId, json)
                                }
                                is ChatRow.Goal -> GoalBubble(row)
                                is ChatRow.GoalEnd -> GoalEndCard(row)
                                is ChatRow.TextOnlyFallback -> CenteredNote(R.drawable.ic_lucide_info, stringResource(R.string.chat_text_only_fallback))
                                is ChatRow.ImagesLeftOut -> CenteredNote(R.drawable.ic_lucide_info, stringResource(R.string.chat_images_left_out))
                                is ChatRow.Activity -> ActivityCard(row, state.conversationId, state.runningTaskId, onOpenArtifact, memory)
                                is ChatRow.LimitNotice -> CenteredNote(
                                    R.drawable.ic_lucide_gauge, stringResource(R.string.chat_limit_notice, row.event.limit),
                                )
                                is ChatRow.UserLimitNote -> CenteredNote(
                                    R.drawable.ic_lucide_gauge,
                                    stringResource(
                                        R.string.chat_user_limit_note, row.event.modelId,
                                        Formatters.formatCount(checkNotNull(row.event.userLimit).toLong(), Locale.getDefault()),
                                        Formatters.formatCount(row.event.tokens.toLong(), Locale.getDefault()),
                                    ),
                                )
                                is ChatRow.Summary -> SummaryMarker(row.event)
                                is ChatRow.Usage -> CenteredNote(R.drawable.ic_lucide_gauge, usageText(row.usage))
                                is ChatRow.Continue -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    SmallPill(
                                        stringResource(R.string.chat_continue),
                                        onClick = {
                                            follow = ChatFollow.NEWEST
                                            onContinue(row.taskId)
                                        },
                                    )
                                }
                                is ChatRow.Approval -> ApprovalCard(row, state.approvalDeadlines[row.event.id]) {
                                    onApprovalDecision(row.event.id, it)
                                }
                            }
                        }
                    }
                    state.live?.let {
                        item(key = "live") {
                            Column(
                                Modifier.animateItem(
                                    fadeInSpec = tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing),
                                    placementSpec = null,
                                    // The saved answer takes its place; fading the live copy out would double the text.
                                    fadeOutSpec = null,
                                ),
                            ) { AssistantText(it.text) }
                        }
                    }
                }
            }
        }

        // Shown whenever the chat has processes, so they can be seen and stopped even without a provider.
        ExpandableStrip(strip) { ProcessStripRow(it, onClick = { showProcesses = true }) }
        // Below the process strip when both show. Only while the grant is active (AD-29).
        ExpandableSection(state.shellGrant) { ShellGrantStrip(onRevoke = onRevokeShellGrant) }
        ExpandableStrip(openGoal) {
            GoalBar(
                it, state.events, waiting = goalActive && status == StatusLine.WAITING,
                onOpen = { showGoal = true },
                onPause = { goalControls.onPause(it.id) },
                onResume = { goalControls.onResume(it.id) },
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
            )
        }
        if (!state.providerConfigured) {
            // An empty chat already shows the prompt and its button above.
            if (itemCount > 0) SetupBanner(onOpenProvider, Modifier.padding(16.dp))
        } else {
            // The goal's bar says the same while the goal works.
            StatusRow(if (goalActive) StatusLine.NONE else status)
            state.withdrawnModel?.let { ModelWithdrawnNotice(it) }
            val hasContent = if (writingGoal) goalDraftValid(draft) else draft.isNotBlank() || state.attachments.isNotEmpty()
            val canSend = hasContent && !sending && !state.addingFiles
            Composer(
                draft = draft,
                onDraft = { draft = it },
                // While the goal works, its bar has the one button that stops Lumy (AD-35).
                running = state.runningTaskId != null && !goalActive,
                canSend = canSend,
                attachments = state.attachments,
                addingFiles = state.addingFiles,
                // Files cannot change while a message is being accepted: the runner is moving them.
                onAttach = onAttach.takeIf { state.canAttach },
                onAttachPhotos = onAttachPhotos,
                writingGoal = writingGoal,
                goalWorking = goalActive,
                goalElsewhere = projectGoal?.status == GoalStatus.ACTIVE && projectGoal.conversationId != state.conversationId,
                onGoal = { if (openGoal != null) showGoal = true else goalMode = true },
                onLeaveGoal = { goalMode = false },
                connectors = connectors,
                onConnectors = onOpenConnectors,
                controlsEnabled = !sending,
                onRemoveAttachment = onRemoveAttachment.takeIf { !sending },
                modelLabel = activeModel?.modelId,
                onOpenModelPicker = if (activeModel != null && pickerProviders.isNotEmpty()) {
                    { showModelPicker = true }
                } else {
                    null
                },
                onSend = {
                    val submitted = draft
                    sending = true
                    follow = ChatFollow.NEWEST
                    val onResult: (Boolean) -> Unit = { accepted ->
                        if (accepted) {
                            goalMode = false
                            if (draft == submitted) draft = ""
                        }
                        sending = false
                    }
                    if (writingGoal) goalControls.onStart(submitted, onResult) else onSend(submitted, onResult)
                },
                onStop = onStop,
            )
        }
    }
}

/** The picked model that disappeared: says which model the next message now uses. */
@Composable
private fun ModelWithdrawnNotice(withdrawn: ModelWithdrawn) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_triangle_alert, contentDescription = null, size = 15.dp, tint = colors.text2)
        Text(
            stringResource(R.string.chat_model_withdrawn_notice, withdrawn.picked.modelId, withdrawn.fallback.modelId),
            style = MaterialTheme.typography.bodySmall,
            color = colors.text2,
        )
    }
}

/** How the model picker gets the full model lists of the providers while the user searches. */
internal data class ModelListActions(
    val onSearch: () -> Unit = {},
    val onRetry: (providerId: String) -> Unit = {},
    val onClosed: () -> Unit = {},
)

/** The model picker inside the composer: Default, the saved models per provider, and a search through every model the providers offer. */
@Composable
private fun ModelPickerSheet(
    providers: List<ProviderSummary>,
    defaultModel: ModelRef?,
    activeModel: ModelRef?,
    pickedModel: ModelRef?,
    lists: Map<String, ModelsState>,
    listActions: ModelListActions,
    onDismiss: () -> Unit,
    onUseDefault: () -> Unit,
    onChoose: (providerId: String, modelId: String) -> Unit,
) {
    val colors = LumynoidTheme.colors
    var query by rememberSaveable { mutableStateOf("") }
    val initialTab = activeModel?.providerId?.takeIf { id -> providers.any { it.id == id } } ?: providers.first().id
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    LaunchedEffect(providers) { if (providers.none { it.id == tab }) tab = providers.first().id }
    val searching = query.isNotBlank()
    LaunchedEffect(searching) { if (searching) listActions.onSearch() }
    DisposableEffect(Unit) { onDispose(listActions.onClosed) }
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp).selectableGroup()) {
            GroupLabel(stringResource(R.string.chat_model_picker_title), Modifier.padding(vertical = 8.dp))
            OnboardingField(
                label = stringResource(R.string.chat_model_search),
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.chat_model_search_hint),
                leading = { LucideIcon(R.drawable.ic_lucide_search, contentDescription = null, size = 18.dp, tint = colors.text2) },
            )
            if (!searching) {
                PickerRow(
                    title = stringResource(R.string.chat_model_default),
                    subtitle = defaultModel?.let { stringResource(R.string.chat_model_default_follows, it.modelId) },
                    selected = pickedModel == null,
                    onClick = { close(onUseDefault) },
                )
                if (providers.size > 1) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp).horizontalScroll(rememberScrollState()).selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        providers.forEach { provider ->
                            val on = provider.id == tab
                            Text(
                                provider.name,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(if (on) colors.fillStrong else Color.Transparent)
                                    .selectable(selected = on, role = Role.Tab) { tab = provider.id }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.labelLarge,
                                color = if (on) colors.text else colors.text2,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            // Only a pick of this chat is checked, so a chat on Default can still be tied to today's default model.
            val modelRow: @Composable (ProviderSummary, CatalogModel) -> Unit = { provider, model ->
                PickerRow(
                    title = model.id,
                    selected = pickedModel == ModelRef(provider.id, model.id),
                    mono = true,
                    note = if (model.supportsTools == false) stringResource(R.string.provider_model_chat_only) else null,
                    onClick = { close { onChoose(provider.id, model.id) } },
                )
            }
            if (searching) {
                val groups = remember(providers, lists, query) { searchModels(providers, lists, query) }
                if (groups.isEmpty()) {
                    Text(
                        stringResource(R.string.chat_model_no_results),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.text3,
                        textAlign = TextAlign.Center,
                    )
                }
                groups.forEach { group ->
                    if (providers.size > 1) GroupLabel(group.provider.name, Modifier.padding(top = 12.dp, bottom = 4.dp))
                    group.matches.forEach { modelRow(group.provider, it) }
                    if (group.hidden > 0) PickerNote(stringResource(R.string.chat_model_more, group.hidden))
                    ModelListStatus(group, onRetry = { listActions.onRetry(group.provider.id) })
                }
            } else {
                providers.filter { it.id == tab }.forEach { provider ->
                    provider.models.forEach { modelRow(provider, CatalogModel(it)) }
                    PickerNote(stringResource(R.string.chat_model_search_all, provider.name))
                }
            }
        }
    }
}

/** Under the matches of one provider: that its full list is still loading, or that it could not be loaded. */
@Composable
private fun ModelListStatus(group: ModelSearchGroup, onRetry: () -> Unit) {
    val colors = LumynoidTheme.colors
    val announcement = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
    when (group.list) {
        ModelsState.Idle, is ModelsState.Loaded -> Unit
        is ModelsState.Loading -> Row(
            announcement.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), color = colors.signal, strokeWidth = 2.dp)
            Text(
                stringResource(R.string.chat_model_list_loading, group.provider.name),
                style = MaterialTheme.typography.bodySmall, color = colors.text2,
            )
        }
        is ModelsState.Unavailable -> Column(
            announcement.padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.chat_model_list_failed, group.provider.name),
                style = MaterialTheme.typography.bodySmall, color = colors.text2,
            )
            SmallPill(stringResource(R.string.provider_load_models_again), onRetry)
        }
    }
}

/** A quiet line in the model picker. */
@Composable
private fun PickerNote(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = LumynoidTheme.colors.text3,
    )
}

/** One row of the model picker, with an optional quiet line under its name, a short [note] at its end, and a check when it is in use. */
@Composable
private fun PickerRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    subtitle: String? = null,
    mono: Boolean = false,
    note: String? = null,
) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = if (mono) LumynoidTheme.mono.copy(fontSize = 14.sp) else MaterialTheme.typography.bodyLarge,
                color = if (selected) colors.text else colors.text2,
            )
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
        if (note != null) Text(note, style = MaterialTheme.typography.labelSmall, color = colors.text3)
        if (selected) {
            LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 18.dp, tint = colors.signal)
        }
    }
}

/** The one-line strip while all commands of the chat run without a card: an icon, what is on, and Revoke. */
@Composable
internal fun ShellGrantStrip(onRevoke: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_terminal, contentDescription = null, size = 16.dp, tint = colors.text2)
        Text(
            stringResource(R.string.grant_strip_label),
            style = MaterialTheme.typography.bodySmall,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SmallPill(stringResource(R.string.grant_strip_revoke), onClick = onRevoke)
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
    AnimatedContent(
        targetState = status,
        modifier = Modifier.fillMaxWidth(),
        transitionSpec = {
            (fadeIn(tween(LumynoidMotion.MEDIUM, delayMillis = 60)) +
                slideInVertically(tween(LumynoidMotion.MEDIUM, easing = LumynoidMotion.EnterEasing)) { it / 2 }) togetherWith
                fadeOut(tween(LumynoidMotion.SHORT)) using
                SizeTransform(clip = false) { _, _ -> LumynoidMotion.standard() }
        },
        label = "status-line",
    ) { line ->
        when (line) {
            // As wide as the others, so the line that leaves does not drift to the middle of a shrinking row.
            StatusLine.NONE -> Spacer(Modifier.fillMaxWidth())
            StatusLine.WAITING -> Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PulsingDot(7.dp, colors.signal)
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
}

private val ATTACHMENT_CHIPS_MAX_HEIGHT = 108.dp

@Composable
private fun Composer(
    draft: String,
    onDraft: (String) -> Unit,
    running: Boolean,
    canSend: Boolean,
    attachments: List<StagedAttachment>,
    addingFiles: Boolean,
    /** Null leaves Photos and Files out of the menu: without the Linux runtime the agent cannot read a file. */
    onAttach: (() -> Unit)?,
    onAttachPhotos: () -> Unit,
    /** The text will be sent as a goal (AD-35). */
    writingGoal: Boolean,
    /** The chat's goal works now, so a message is something to add to it. */
    goalWorking: Boolean,
    /** Another chat of the project works on a goal, so this one cannot start its own. */
    goalElsewhere: Boolean,
    onGoal: () -> Unit,
    onLeaveGoal: () -> Unit,
    connectors: List<String>,
    onConnectors: () -> Unit,
    controlsEnabled: Boolean,
    onRemoveAttachment: ((StagedAttachment) -> Unit)?,
    /** The model the next message uses; null hides the picker trigger. */
    modelLabel: String?,
    onOpenModelPicker: (() -> Unit)?,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val dark = LumynoidTheme.isDark
    val shape = LumynoidShapes.composer
    val hint = stringResource(
        when {
            writingGoal -> R.string.goal_input_hint
            goalWorking -> R.string.goal_input_hint_working
            else -> R.string.chat_input_hint
        },
    )
    val focus = remember { FocusRequester() }
    // Only a tap in the menu brings up the keyboard, not a composer that comes back with a goal in it.
    var goalChosen by remember { mutableStateOf(false) }
    LaunchedEffect(writingGoal) { if (writingGoal && goalChosen) focus.requestFocus() }
    val stopLabel = stringResource(R.string.chat_stop)
    val bodyStyle = MaterialTheme.typography.bodyLarge
    val addLabel = stringResource(R.string.chat_add)
    Column {
        ExpandableStrip(attachments.ifEmpty { null }) { files ->
            // About three rows, then it scrolls: ten long names must not push the field and Send off a short screen.
            AttachmentChips(
                files.map { it.name },
                Modifier
                    .padding(start = 16.dp, top = 6.dp, end = 16.dp)
                    .heightIn(max = ATTACHMENT_CHIPS_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState()),
                onRemove = onRemoveAttachment?.let { remove -> { index: Int -> remove(files[index]) } },
            )
        }
        ExpandableSection(addingFiles) {
            Text(
                stringResource(R.string.chat_attach_adding),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text2,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp, end = 16.dp),
            )
        }
        ExpandableSection(writingGoal && ProjectGoals.isOverLimit(draft.trim())) {
            Text(
                stringResource(R.string.goal_too_long, ProjectGoals.MAX_TEXT_CODE_POINTS),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp, end = 16.dp),
            )
        }
        // The hint lives in the field's decoration, so TalkBack reads it with the field. The button keeps its own focus.
        BasicTextField(
            value = draft,
            onValueChange = onDraft,
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, end = 12.dp, bottom = 12.dp).focusRequester(focus),
            textStyle = bodyStyle.copy(color = colors.text),
            cursorBrush = SolidColor(colors.signal),
            maxLines = 5,
            keyboardOptions = SentenceKeyboard,
            decorationBox = { inner ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (dark) Modifier
                            else Modifier.shadow(6.dp, shape, ambientColor = Color(0x14000000), spotColor = Color(0x14000000)),
                        )
                        .background(if (dark) colors.fill else colors.bg, shape)
                        .border(1.dp, if (writingGoal) colors.signal else colors.borderStrong, shape)
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (writingGoal) GoalChip(controlsEnabled, onLeaveGoal, Modifier.padding(vertical = 2.dp))
                    Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
                        if (draft.isEmpty()) Text(hint, style = bodyStyle, color = colors.text3)
                        inner()
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                    var addMenu by remember { mutableStateOf(false) }
                    Box {
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(
                                    enabled = controlsEnabled, role = Role.Button, onClickLabel = addLabel,
                                    onClick = { addMenu = true },
                                ),
                            contentAlignment = Alignment.Center,
                        ) { LucideIcon(R.drawable.ic_lucide_plus, addLabel, size = 20.dp, tint = colors.text2) }
                        LumynoidMenu(expanded = addMenu, onDismiss = { addMenu = false }) {
                            if (onAttach != null) {
                                LumynoidMenuItem(
                                    stringResource(R.string.chat_attach_photos),
                                    onClick = {
                                        addMenu = false
                                        onAttachPhotos()
                                    },
                                    icon = R.drawable.ic_lucide_image,
                                )
                                LumynoidMenuItem(
                                    stringResource(R.string.chat_attach_files),
                                    onClick = {
                                        addMenu = false
                                        onAttach()
                                    },
                                    icon = R.drawable.ic_lucide_files,
                                )
                            }
                            LumynoidMenuItem(
                                stringResource(R.string.goal_title),
                                onClick = {
                                    addMenu = false
                                    goalChosen = true
                                    onGoal()
                                },
                                icon = R.drawable.ic_lucide_target,
                                enabled = !goalElsewhere,
                                disabledReason = stringResource(R.string.goal_menu_elsewhere),
                                detail = stringResource(R.string.goal_menu_detail),
                            )
                            LumynoidMenuItem(
                                stringResource(R.string.connectors_title),
                                onClick = {
                                    addMenu = false
                                    onConnectors()
                                },
                                icon = R.drawable.ic_lucide_plug,
                                detail = connectorNames(connectors),
                            )
                        }
                    }
                    if (modelLabel != null && onOpenModelPicker != null) {
                        ModelTrigger(modelLabel, enabled = controlsEnabled, onClick = onOpenModelPicker)
                    }
                    Spacer(Modifier.weight(1f))
                    val sendContainer by animateColorAsState(
                        if (canSend) colors.signal else colors.fillStrong, LumynoidMotion.standard(), label = "send-container",
                    )
                    val sendTint by animateColorAsState(
                        if (canSend) colors.onSignal else colors.text3, LumynoidMotion.standard(), label = "send-tint",
                    )
                    AnimatedContent(
                        targetState = running,
                        transitionSpec = {
                            (fadeIn(tween(LumynoidMotion.SHORT)) + scaleIn(LumynoidMotion.snappy(), initialScale = 0.6f)) togetherWith
                                (fadeOut(tween(LumynoidMotion.SHORT)) + scaleOut(tween(LumynoidMotion.SHORT), targetScale = 0.6f))
                        },
                        contentAlignment = Alignment.Center,
                        label = "composer-button",
                    ) { isRunning ->
                        if (isRunning) {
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
                                containerColor = sendContainer,
                            ) {
                                LucideIcon(
                                    R.drawable.ic_lucide_arrow_up,
                                    stringResource(R.string.chat_send),
                                    size = 18.dp,
                                    tint = sendTint,
                                )
                            }
                        }
                    }
                    }
                }
            },
        )
    }
}

/** The composer's model trigger: the model the next message uses, with a chevron that opens the picker. */
@Composable
private fun ModelTrigger(modelId: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    val label = stringResource(R.string.chat_model_picker_title) + ": " + modelId
    Row(
        Modifier
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LucideIcon(R.drawable.ic_lucide_message_square, contentDescription = null, size = 16.dp, tint = colors.text2)
        Text(
            modelId,
            style = MaterialTheme.typography.bodySmall,
            color = colors.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 170.dp),
        )
        LucideIcon(R.drawable.ic_lucide_chevron_down, contentDescription = null, size = 14.dp, tint = colors.text2)
    }
}

@Composable
private fun ComposerButton(
    enabled: Boolean,
    onClick: () -> Unit,
    containerColor: Color,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(36.dp)
            .pressScale(interaction, pressedScale = 0.88f)
            .clip(CircleShape)
            .background(containerColor)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** A status dot that breathes while something waits on the user. */
@Composable
private fun PulsingDot(size: Dp, color: Color) {
    val pulse = rememberInfiniteTransition(label = "pulse")
    val scale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(tween(900, easing = LumynoidMotion.StandardEasing), RepeatMode.Reverse),
        label = "pulse-scale",
    )
    val alpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(tween(900, easing = LumynoidMotion.StandardEasing), RepeatMode.Reverse),
        label = "pulse-alpha",
    )
    Box(
        Modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
            .background(color, CircleShape),
    )
}

/** The chat's overflow menu: a new chat, and the action log and the export of this one. Everything else lives in Settings and Skills. */
@Composable
private fun ChatMenu(
    onNewConversation: () -> Unit,
    onOpenActionLog: () -> Unit,
    onExport: () -> Unit,
    hasConversation: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        LumynoidIconButton(
            R.drawable.ic_lucide_ellipsis_vertical, stringResource(R.string.chat_more), { expanded = true }, iconSize = 20.dp,
        )
        LumynoidMenu(expanded = expanded, onDismiss = { expanded = false }) {
            LumynoidMenuItem(
                stringResource(R.string.chat_menu_new),
                onClick = {
                    expanded = false
                    onNewConversation()
                },
                icon = R.drawable.ic_lucide_plus,
            )
            LumynoidMenuItem(
                stringResource(R.string.action_log_title),
                onClick = {
                    expanded = false
                    onOpenActionLog()
                },
                icon = R.drawable.ic_lucide_clock,
                enabled = hasConversation,
            )
            LumynoidMenuItem(
                stringResource(R.string.chat_export),
                onClick = {
                    expanded = false
                    onExport()
                },
                icon = R.drawable.ic_lucide_share_2,
                enabled = hasConversation,
            )
        }
    }
}

@Composable
private fun EventRow(
    event: TaskEvent,
    canvasTitle: String?,
    form: TaskEvent.FormShown?,
    hasConversation: Boolean,
    onOpenWebSearchSettings: () -> Unit,
    onOpenActionLog: () -> Unit,
    onExport: () -> Unit,
) {
    when (event) {
        // The Continue text is the app's own, so it is a small note and never a bubble the user seems to have written.
        is TaskEvent.UserMessage ->
            when (event.origin) {
                is Origin.Continue -> CenteredNote(R.drawable.ic_lucide_info, stringResource(R.string.chat_continued_note))
                // The chat's rows show the goal itself instead (AD-35).
                is Origin.Goal -> Unit
                is Origin.Canvas -> CanvasAnswerBubble(event, canvasTitle)
                is Origin.Form -> FormAnswerBubble(event, form)
                Origin.User, is Origin.Scheduled -> UserBubble(event.text, event.attachments.map { it.name })
            }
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
            else FailureBlock(event.reason, hasConversation, onOpenWebSearchSettings, onOpenActionLog, onExport)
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
    hasConversation: Boolean,
    onOpenWebSearchSettings: () -> Unit,
    onOpenActionLog: () -> Unit,
    onExport: () -> Unit,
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
            SmallPill(stringResource(R.string.chat_see_action_log), onOpenActionLog, enabled = hasConversation)
            SmallPill(stringResource(R.string.chat_export), onExport, enabled = hasConversation)
        }
    }
}

@Composable
private fun UserBubble(text: String, attachmentNames: List<String> = emptyList()) {
    val colors = LumynoidTheme.colors
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(shape = RoundedCornerShape(18.dp), color = colors.fill, contentColor = colors.text, modifier = Modifier.widthIn(max = 280.dp)) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // A message of files only has no text, and then the bubble is just its chips.
                if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyLarge)
                if (attachmentNames.isNotEmpty()) AttachmentChips(attachmentNames)
            }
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
    ProviderSwitchReason.CONTEXT_LIMIT -> R.string.chat_switch_context_limit
}

/** Offers the saved crash report. Shown above every screen, so a crash during first-run setup can be shared too. */
@Composable
fun CrashBanner(onShare: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .background(colors.errorSoft, LumynoidShapes.card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LucideIcon(R.drawable.ic_lucide_triangle_alert, contentDescription = null, size = 18.dp, tint = colors.error)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.crash_banner_title),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = colors.text,
                )
                Text(stringResource(R.string.crash_banner_body), style = MaterialTheme.typography.bodySmall, color = colors.text2)
            }
        }
        Row(Modifier.padding(start = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallPill(stringResource(R.string.crash_share), onShare)
            SmallPill(stringResource(R.string.crash_dismiss), onDismiss)
        }
    }
}

/** Says that Android closed the app to free memory and stopped [processCount] background processes (AD-29). */
@Composable
fun MemoryKillBanner(processCount: Int, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .background(colors.errorSoft, LumynoidShapes.card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LucideIcon(R.drawable.ic_lucide_triangle_alert, contentDescription = null, size = 18.dp, tint = colors.error)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.memory_kill_banner_title),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = colors.text,
                )
                Text(
                    pluralStringResource(R.plurals.memory_kill_banner_body, processCount, processCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text2,
                )
            }
        }
        Row(Modifier.padding(start = 28.dp)) {
            SmallPill(stringResource(R.string.memory_kill_dismiss), onDismiss)
        }
    }
}

/** Shown in place of an empty list or chat while no provider is set up: what to do, and the button that does it. */
@Composable
fun SetupPrompt(@StringRes message: Int, onOpenProvider: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            stringResource(message),
            style = MaterialTheme.typography.bodyMedium,
            color = LumynoidTheme.colors.text2,
            textAlign = TextAlign.Center,
        )
        PrimaryButton(stringResource(R.string.chat_open_provider), onOpenProvider)
    }
}

/** A bordered reminder card for screens that already show content; tapping it opens the provider setup. */
@Composable
fun SetupBanner(onOpenProvider: () -> Unit, modifier: Modifier = Modifier) {
    BannerCard(
        icon = R.drawable.ic_lucide_triangle_alert,
        title = stringResource(R.string.chat_needs_provider),
        body = stringResource(R.string.chat_open_provider),
        onClick = onOpenProvider,
        modifier = modifier,
    )
}
