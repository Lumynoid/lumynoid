package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.ContextLimitSource
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderPreset
import dev.lusalhi.lumynoid.core.ProviderPresets
import dev.lusalhi.lumynoid.core.ProviderSummary
import dev.lusalhi.lumynoid.llm.RouterState
import java.util.Locale

/** The provider screen: the saved providers, or the add/edit form while one is open. */
@Composable
internal fun ProvidersRoute(
    viewModel: ProvidersViewModel,
    canLeave: Boolean,
    onLeave: () -> Unit,
    onProviderDeleted: () -> Unit,
    firstRun: @Composable (ProviderFormState, OnboardingStep) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val form = state.form
    // Back closes the form first; with no provider saved there is nowhere to go back to.
    BackHandler(enabled = form != null && state.providers.isNotEmpty()) { viewModel.closeForm() }
    BackHandler(enabled = form == null && canLeave, onBack = onLeave)

    if (!state.loaded) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    } else if (form != null && state.isFirstRun) {
        firstRun(form, state.firstRunStep)
    } else {
        // The last form, so the page keeps its fields while it slides away.
        var lastForm by remember { mutableStateOf(form) }
        if (form != null && form != lastForm) lastForm = form
        // The saved provider of that form, so a delete does not strip the page while it fades out.
        var lastSaved by remember { mutableStateOf<ProviderSummary?>(null) }
        state.providers.firstOrNull { it.id == form?.id }?.let { if (it != lastSaved) lastSaved = it }
        AnimatedPages(form != null, depth = { if (it) 1 else 0 }) { editing ->
            val shown = lastForm
            if (editing && shown != null) {
                ProviderFormScreen(
                    form = shown,
                    saved = lastSaved?.takeIf { it.id == shown.id },
                    deleteSheet = DeleteSheet.of(state, shown.id),
                    deleteBlocked = state.savingBackups,
                    onAskDelete = viewModel::askDelete,
                    onConfirmDelete = { viewModel.deleteProvider(onDeleted = onProviderDeleted) },
                    onCancelDelete = viewModel::cancelDelete,
                    limitEdit = state.limitEdit,
                    onOpenLimit = viewModel::openContextLimit,
                    onEditLimit = viewModel::editContextLimit,
                    onSaveLimit = viewModel::saveContextLimit,
                    onCloseLimit = viewModel::closeContextLimit,
                    canCancel = state.providers.isNotEmpty(),
                    onEdit = viewModel::edit,
                    onPreset = viewModel::choosePreset,
                    onLoadModels = viewModel::loadModels,
                    onTest = viewModel::testConnection,
                    onSave = { viewModel.save(onFirstProviderActive = onLeave) },
                    onCancel = viewModel::closeForm,
                )
            } else {
                val router by viewModel.routerState.collectAsStateWithLifecycle()
                LaunchedEffect(state.providers) { viewModel.refreshQuotas(state.providers) }
                ProviderListScreen(
                    state = state,
                    router = router,
                    canLeave = canLeave,
                    onAdd = viewModel::startAdd,
                    onEdit = viewModel::startEdit,
                    onUse = viewModel::use,
                    onChooseBackupModel = viewModel::chooseBackupModel,
                    onDisableBackup = viewModel::disableBackup,
                    onMoveBackup = viewModel::moveBackup,
                    onEditCallLimit = viewModel::editCallLimit,
                    onSaveCallLimit = viewModel::saveCallLimit,
                    onLeave = onLeave,
                )
            }
        }
    }
}

@Composable
private fun ProviderListScreen(
    state: ProvidersState,
    router: RouterState,
    canLeave: Boolean,
    onAdd: () -> Unit,
    onEdit: (ProviderSummary) -> Unit,
    onUse: (ProviderSummary) -> Unit,
    onChooseBackupModel: (String, String) -> Unit,
    onDisableBackup: (String) -> Unit,
    onMoveBackup: (String, Boolean) -> Unit,
    onEditCallLimit: (String) -> Unit,
    onSaveCallLimit: () -> Unit,
    onLeave: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val byId = remember(state.providers) { state.providers.associateBy { it.id } }
    val active = state.active?.let { a -> byId[a.providerId]?.let { it to a.modelId } }
    val backupIds = remember(state.backups) { state.backups.mapTo(HashSet()) { it.providerId } }
    val unused = state.providers.filter { it.id != active?.first?.id && it.id !in backupIds }
    var actionsFor by remember { mutableStateOf<String?>(null) }
    var choosingModelFor by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        LumynoidScreenHeader(
            title = stringResource(R.string.provider_title),
            backDescription = stringResource(R.string.provider_back),
            onBack = if (canLeave) onLeave else null,
            actions = { SmallPill(stringResource(R.string.provider_add), onAdd, icon = R.drawable.ic_lucide_plus) },
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(stringResource(R.string.provider_intro), style = MaterialTheme.typography.bodyMedium, color = colors.text2)

            if (active != null) {
                GroupLabel(stringResource(R.string.provider_group_active), Modifier.padding(top = 24.dp, bottom = 10.dp))
                ActiveProviderCard(
                    provider = active.first,
                    modelId = active.second,
                    router = router,
                    onClick = { onEdit(active.first) },
                    onActions = { actionsFor = active.first.id },
                )
            }

            GroupLabel(stringResource(R.string.provider_group_backups), Modifier.padding(top = 28.dp, bottom = 4.dp))
            Text(stringResource(R.string.provider_backups_help), style = MaterialTheme.typography.bodySmall, color = colors.text2)
            if (state.backupSaveFailed) {
                Text(
                    stringResource(R.string.provider_backups_save_failed),
                    Modifier.padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
            // The router never falls back to the provider used for chat, so a saved entry for it is not listed here.
            val fallbacks = state.backups.filter { it.providerId in byId && it.providerId != state.active?.providerId }
            if (fallbacks.isEmpty()) {
                Text(
                    stringResource(R.string.provider_backups_off),
                    Modifier.padding(top = 12.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.text3,
                )
            }
            fallbacks.forEach { backup ->
                val provider = byId.getValue(backup.providerId)
                key("backup-" + provider.id) {
                    ProviderRow(provider, backup.modelId, router, onClick = { onEdit(provider) }, onActions = { actionsFor = provider.id })
                }
            }

            if (unused.isNotEmpty()) {
                GroupLabel(stringResource(R.string.provider_group_unused), Modifier.padding(top = 28.dp, bottom = 4.dp))
                unused.forEach { provider ->
                    key("unused-" + provider.id) {
                        ProviderRow(
                            provider, provider.models.lastOrNull(), router,
                            onClick = { onEdit(provider) }, onActions = { actionsFor = provider.id },
                        )
                    }
                }
            }

            InfoLine(
                R.drawable.ic_lucide_info,
                stringResource(R.string.provider_list_footer),
                Modifier.padding(top = 20.dp),
            )

            state.callLimit?.let { CallLimitSetting(it, onEditCallLimit, onSaveCallLimit) }
            Spacer(Modifier.height(24.dp))
        }
    }

    actionsFor?.let { id -> byId[id] }?.let { provider ->
        ProviderActionsSheet(
            provider = provider,
            isActive = state.active?.providerId == provider.id,
            backups = state.backups,
            saving = state.savingBackups,
            onDismiss = { actionsFor = null },
            onEdit = { actionsFor = null; onEdit(provider) },
            onUse = { actionsFor = null; onUse(provider) },
            onChooseModel = { actionsFor = null; choosingModelFor = provider.id },
            onMove = { earlier -> actionsFor = null; onMoveBackup(provider.id, earlier) },
            onDisable = { actionsFor = null; onDisableBackup(provider.id) },
        )
    }
    choosingModelFor?.let { id -> byId[id] }?.let { provider ->
        val current = state.backups.firstOrNull { it.providerId == provider.id }?.modelId
        BackupModelSheet(
            provider = provider,
            current = current,
            enabled = !state.savingBackups,
            onDismiss = { choosingModelFor = null },
            onChoose = { model -> choosingModelFor = null; onChooseBackupModel(provider.id, model) },
        )
    }
}

/** The provider used for chat: a signal-bordered card with its model, the first reported quota and its status. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ActiveProviderCard(
    provider: ProviderSummary,
    modelId: String,
    router: RouterState,
    onClick: () -> Unit,
    onActions: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val quota = activeQuota(router.quota[provider.id])
    Column(
        Modifier
            .fillMaxWidth()
            .clip(LumynoidShapes.card)
            .border(1.dp, colors.signal, LumynoidShapes.card)
            .combinedClickable(
                onLongClickLabel = stringResource(R.string.provider_more_actions, provider.name),
                onClick = onClick,
                onLongClick = onActions,
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(colors.signal),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    provider.initial(),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSignal,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(provider.name, style = MaterialTheme.typography.titleLarge, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(modelId, style = LumynoidTheme.mono, color = colors.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (quota != null) QuotaRow(quota)
        ProviderStatus(provider.id, modelId, router, MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal, color = colors.text3))
    }
}

/** A backup or unused provider: a bordered initial tile, name, mono model, status and a chevron. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProviderRow(
    provider: ProviderSummary,
    modelId: String?,
    router: RouterState,
    onClick: () -> Unit,
    onActions: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onLongClickLabel = stringResource(R.string.provider_more_actions, provider.name),
                    onClick = onClick,
                    onLongClick = onActions,
                )
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).border(1.dp, colors.borderStrong, RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    provider.initial(),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    provider.name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    modelId ?: provider.baseUrl,
                    style = LumynoidTheme.mono, color = colors.text3, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                ProviderStatus(provider.id, modelId, router, MaterialTheme.typography.bodySmall.copy(color = colors.text2))
            }
            LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 18.dp, tint = colors.text3)
        }
        HorizontalDivider(color = colors.border)
    }
}

private fun ProviderSummary.initial(): String = name.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }

/**
 * The long-press sheet of a provider: Edit, Use for chat, and its backup choices. Backup edits wait while one saves;
 * Use for chat needs a saved model, as [ProvidersViewModel.use] does.
 */
@Composable
private fun ProviderActionsSheet(
    provider: ProviderSummary,
    isActive: Boolean,
    backups: List<BackupModel>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onUse: () -> Unit,
    onChooseModel: () -> Unit,
    onMove: (earlier: Boolean) -> Unit,
    onDisable: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val index = backups.indexOfFirst { it.providerId == provider.id }
    val hasModels = provider.models.isNotEmpty()
    LumynoidBottomSheet(onDismiss) {
        Column(Modifier.padding(bottom = 16.dp)) {
            GroupLabel(provider.name, Modifier.padding(vertical = 8.dp))
            SheetAction(R.drawable.ic_lucide_pencil, stringResource(R.string.provider_edit), null, colors.text, true, onEdit)
            if (!isActive) {
                SheetAction(R.drawable.ic_lucide_message_square, stringResource(R.string.provider_use), null, colors.text, hasModels, onUse)
            }
            if (index == -1) {
                SheetAction(
                    R.drawable.ic_lucide_plus, stringResource(R.string.provider_backup_enable), null, colors.text,
                    hasModels && !saving, onChooseModel,
                )
            } else {
                SheetAction(
                    R.drawable.ic_lucide_shuffle, stringResource(R.string.provider_backup_change_model), backups[index].modelId,
                    colors.text, hasModels && !saving, onChooseModel,
                )
                if (backups.size > 1) {
                    SheetAction(
                        R.drawable.ic_lucide_chevron_up, stringResource(R.string.provider_backup_move_earlier), null, colors.text,
                        !saving && index > 0,
                    ) { onMove(true) }
                    SheetAction(
                        R.drawable.ic_lucide_chevron_down, stringResource(R.string.provider_backup_move_later), null, colors.text,
                        !saving && index < backups.lastIndex,
                    ) { onMove(false) }
                }
                SheetAction(R.drawable.ic_lucide_x, stringResource(R.string.provider_backup_disable), null, colors.text, !saving, onDisable)
            }
        }
    }
}

/** The saved models of a provider, to use as its backup. The current backup model is checked and cannot be chosen again. */
@Composable
private fun BackupModelSheet(
    provider: ProviderSummary,
    current: String?,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onChoose: (String) -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss) {
        val close = LocalCloseSheet.current
        Column(Modifier.padding(bottom = 16.dp)) {
            GroupLabel(
                stringResource(if (current == null) R.string.provider_backup_enable else R.string.provider_backup_change_model),
                Modifier.padding(vertical = 8.dp),
            )
            provider.models.forEach { modelId ->
                val selected = modelId == current
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled && !selected, role = Role.Button) { close { onChoose(modelId) } }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        modelId, Modifier.weight(1f),
                        style = LumynoidTheme.mono.copy(fontSize = 14.sp),
                        color = if (enabled || selected) colors.text else colors.text3,
                    )
                    if (selected) {
                        LucideIcon(
                            R.drawable.ic_lucide_check, contentDescription = stringResource(R.string.schedule_selected),
                            size = 18.dp, tint = colors.signal,
                        )
                    }
                }
            }
        }
    }
}

/** The per-task call limit: an undesigned section under the providers, in the shared field style. */
@Composable
private fun CallLimitSetting(state: CallLimitState, onEdit: (String) -> Unit, onSave: () -> Unit) {
    val colors = LumynoidTheme.colors
    Column(Modifier.padding(top = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GroupLabel(stringResource(R.string.settings_task_limit))
        val error = when {
            state.limit == null -> stringResource(R.string.provider_call_limit_invalid)
            state.saveFailed -> stringResource(R.string.provider_call_limit_save_failed)
            else -> null
        }
        OnboardingField(
            label = stringResource(R.string.provider_call_limit),
            value = state.input,
            onValueChange = onEdit,
            mono = true,
            errorText = error,
            enabled = !state.saving,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            shape = LumynoidShapes.card,
        )
        if (error == null) {
            Text(stringResource(R.string.provider_call_limit_help), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        }
        SmallPill(stringResource(R.string.provider_save_call_limit), onSave, enabled = state.canSave)
    }
}

@Composable
private fun ProviderFormScreen(
    form: ProviderFormState,
    /** The saved provider being edited, null while adding one. */
    saved: ProviderSummary?,
    /** The delete sheet to show over the form, null while it is closed. */
    deleteSheet: DeleteSheet?,
    /** True while backups are saving: the provider list is changing, so deleting waits. */
    deleteBlocked: Boolean,
    onAskDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    limitEdit: ContextLimitEdit?,
    onOpenLimit: (String, String) -> Unit,
    onEditLimit: (String) -> Unit,
    onSaveLimit: () -> Unit,
    onCloseLimit: () -> Unit,
    canCancel: Boolean,
    onEdit: ((ProviderFormState) -> ProviderFormState) -> Unit,
    onPreset: (ProviderPreset?) -> Unit,
    onLoadModels: () -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var keyVisible by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        LumynoidScreenHeader(
            title = if (form.id == null) {
                stringResource(R.string.provider_add_title)
            } else {
                form.name.ifBlank { stringResource(R.string.provider_edit_title) }
            },
            backDescription = stringResource(R.string.provider_cancel),
            onBack = if (canCancel) onCancel else null,
            actions = {
                // Only a saved provider can be deleted: not the Add form, not first-run.
                if (saved != null) {
                    LumynoidIconButton(
                        icon = R.drawable.ic_lucide_trash_2,
                        contentDescription = stringResource(R.string.provider_delete),
                        onClick = onAskDelete,
                        enabled = !form.busy && form.test != TestState.Running && !deleteBlocked,
                        tint = colors.error,
                    )
                }
            },
        )
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (form.id == null) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProviderPresets.all.forEach { preset ->
                        PresetChip(preset.name, selected = form.presetId == preset.id) { onPreset(preset) }
                    }
                    PresetChip(stringResource(R.string.provider_custom), selected = form.presetId == null) { onPreset(null) }
                }
            }
            OnboardingField(
                label = stringResource(R.string.provider_name),
                value = form.name,
                onValueChange = { v -> onEdit { it.copy(name = v) } },
                shape = LumynoidShapes.card,
            )
            OnboardingField(
                label = stringResource(R.string.provider_base_url),
                value = form.baseUrl,
                onValueChange = { v -> onEdit { it.copy(baseUrl = v) } },
                placeholder = stringResource(R.string.provider_base_url_hint),
                mono = true,
                errorText = when {
                    form.showMissing && form.baseUrlMissing -> stringResource(R.string.provider_missing_base_url)
                    form.showMissing && form.baseUrlInvalid -> stringResource(R.string.provider_invalid_base_url)
                    else -> null
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                shape = LumynoidShapes.card,
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OnboardingField(
                    label = stringResource(R.string.provider_api_key),
                    value = form.apiKey,
                    onValueChange = { v -> onEdit { it.copy(apiKey = v) } },
                    mono = true,
                    errorText = if (form.showMissing && form.apiKeyMissing) stringResource(R.string.provider_missing_api_key) else null,
                    visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    shape = LumynoidShapes.card,
                    trailing = {
                        LumynoidIconButton(
                            icon = if (keyVisible) R.drawable.ic_lucide_eye_off else R.drawable.ic_lucide_eye,
                            contentDescription = stringResource(if (keyVisible) R.string.onboarding_key_hide else R.string.onboarding_key_show),
                            onClick = { keyVisible = !keyVisible },
                            iconSize = 18.dp,
                        )
                    },
                )
                if (form.keySaved && !(form.showMissing && form.apiKeyMissing)) {
                    Text(stringResource(R.string.provider_api_key_saved), style = MaterialTheme.typography.bodySmall, color = colors.text3)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OnboardingField(
                    label = stringResource(R.string.provider_model),
                    value = form.model,
                    onValueChange = { v -> onEdit { it.copy(model = v) } },
                    placeholder = stringResource(
                        if (form.kind == ProviderKind.ANTHROPIC) R.string.provider_model_hint_anthropic else R.string.provider_model_hint,
                    ),
                    mono = true,
                    errorText = if (form.showMissing && form.modelMissing) stringResource(R.string.provider_missing_model) else null,
                    shape = LumynoidShapes.card,
                    leading = { LucideIcon(R.drawable.ic_lucide_search, contentDescription = null, size = 18.dp, tint = colors.text2) },
                )
                ModelChoices(form, onLoadModels) { id -> onEdit { it.copy(model = id) } }
            }
            Row(
                Modifier.fillMaxWidth().toggleable(
                    value = form.makeActive,
                    enabled = !form.alreadyActive,
                    role = Role.Switch,
                    onValueChange = { v -> onEdit { it.copy(makeActive = v) } },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.provider_use_for_chat), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (form.alreadyActive) colors.text3 else colors.text,
                )
                // The row carries the toggle semantics; the pill only draws it.
                Box(Modifier.clearAndSetSemantics {}) {
                    LumynoidSwitch(
                        checked = form.makeActive,
                        onCheckedChange = { v -> onEdit { it.copy(makeActive = v) } },
                        enabled = !form.alreadyActive,
                    )
                }
            }
            if (saved != null && saved.models.isNotEmpty()) ContextLimitList(saved, onOpenLimit)
            TestResult(form.test)
            Spacer(Modifier.height(4.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SecondaryButton(
                stringResource(R.string.provider_test), onTest, Modifier.weight(1f).height(52.dp),
                enabled = form.test != TestState.Running && !form.busy,
            )
            PrimaryButton(stringResource(R.string.provider_save), onSave, Modifier.weight(1f).height(52.dp), enabled = !form.busy)
        }
    }
    limitEdit?.let { ContextLimitSheet(it, onEditLimit, onSaveLimit, onCloseLimit) }
    deleteSheet?.let { sheet ->
        ConfirmSheet(
            title = stringResource(R.string.provider_delete_title, sheet.name),
            body = listOfNotNull(
                stringResource(R.string.provider_delete_body),
                when {
                    sheet.last -> stringResource(R.string.provider_delete_last)
                    sheet.next != null ->
                        stringResource(R.string.provider_delete_next, sheet.next.providerName, sheet.next.modelId)
                    else -> null
                },
            ).joinToString(" "),
            confirm = stringResource(R.string.provider_delete),
            canConfirm = true,
            error = if (sheet.failed) stringResource(R.string.provider_delete_failed) else null,
            busy = sheet.busy,
            confirmCloses = false,
            onConfirm = onConfirmDelete,
            onDismiss = onCancelDelete,
        )
    }
}

/** What the delete sheet of a provider says: [next] is the chat choice afterwards, null when chat does not change or [last]. */
internal class DeleteSheet(
    val name: String,
    val next: NextChoice?,
    val last: Boolean,
    val busy: Boolean,
    val failed: Boolean,
) {
    class NextChoice(val providerName: String, val modelId: String)

    companion object {
        /** Null while the sheet is closed. The next choice comes from the same rule the admin applies when it deletes. */
        fun of(state: ProvidersState, providerId: String?): DeleteSheet? {
            val delete = state.delete ?: return null
            val provider = state.providers.firstOrNull { it.id == providerId } ?: return null
            val choice = if (state.active?.providerId == provider.id) state.activeAfterDeleting(provider.id) else null
            val next = choice?.let { c ->
                state.providers.firstOrNull { it.id == c.providerId }?.let { NextChoice(it.name, c.modelId) }
            }
            return DeleteSheet(provider.name, next, last = state.providers.size == 1, delete.busy, delete.failed)
        }
    }
}

/**
 * The saved models of a provider with the context limit each is fitted to and where it comes from (AD-30). A tap opens the sheet
 * to set one. These save on their own, apart from the form.
 */
@Composable
private fun ContextLimitList(provider: ProviderSummary, onOpen: (String, String) -> Unit) {
    val colors = LumynoidTheme.colors
    val locale = Locale.getDefault()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupLabel(stringResource(R.string.provider_context_limit))
        Text(stringResource(R.string.provider_context_limit_help), style = MaterialTheme.typography.bodySmall, color = colors.text3)
        Column(Modifier.fillMaxWidth().clip(LumynoidShapes.card).border(1.dp, colors.border, LumynoidShapes.card)) {
            provider.models.forEachIndexed { index, modelId ->
                if (index > 0) HorizontalDivider(color = colors.border)
                val limit = provider.contextLimits[modelId] ?: ContextLimit.of(null, null, null)
                val tokens = Formatters.formatCount(limit.tokens.toLong(), locale)
                val allows = limit.catalogTokens?.takeIf { it > limit.tokens && limit.source != ContextLimitSource.MANUAL }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onOpen(provider.id, modelId) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        modelId, Modifier.weight(1f),
                        style = LumynoidTheme.mono.copy(fontSize = 14.sp), color = colors.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Column(horizontalAlignment = Alignment.End) {
                        Text(tokens, style = LumynoidTheme.mono.copy(fontSize = 14.sp), color = colors.text)
                        Text(
                            stringResource(limit.source.labelRes()),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                            color = colors.text3,
                        )
                        if (allows != null) {
                            Text(
                                stringResource(R.string.provider_context_limit_allows, Formatters.formatCount(allows.toLong(), locale)),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                                color = colors.text3,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun ContextLimitSource.labelRes(): Int = when (this) {
    ContextLimitSource.MANUAL -> R.string.provider_context_limit_manual
    ContextLimitSource.LEARNED -> R.string.provider_context_limit_learned
    ContextLimitSource.CATALOG -> R.string.provider_context_limit_catalog
    ContextLimitSource.DEFAULT -> R.string.provider_context_limit_default
}

/** One number field for one model's limit; saving it empty goes back to automatic. */
@Composable
private fun ContextLimitSheet(
    edit: ContextLimitEdit,
    onEdit: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    LumynoidBottomSheet(onDismiss, canDismiss = !edit.saving) {
        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            GroupLabel(stringResource(R.string.provider_context_limit), Modifier.padding(top = 8.dp))
            Text(edit.modelId, style = LumynoidTheme.mono.copy(fontSize = 14.sp), color = colors.text)
            val error = when {
                !edit.valid -> stringResource(R.string.provider_context_limit_invalid, Formatters.formatCount(ContextLimit.MIN_MANUAL.toLong(), Locale.getDefault()))
                edit.saveFailed -> stringResource(R.string.provider_context_limit_save_failed)
                else -> null
            }
            OnboardingField(
                label = stringResource(R.string.provider_context_limit_field),
                value = edit.input,
                onValueChange = onEdit,
                placeholder = stringResource(R.string.provider_context_limit_automatic),
                mono = true,
                errorText = error,
                enabled = !edit.saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = LumynoidShapes.card,
            )
            if (error == null) {
                Text(stringResource(R.string.provider_context_limit_sheet_help), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
            PrimaryButton(
                stringResource(R.string.provider_save_context_limit), onSave, Modifier.fillMaxWidth().height(52.dp),
                enabled = edit.canSave,
            )
        }
    }
}

@Composable
private fun PresetChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    Text(
        text,
        Modifier
            .clip(CircleShape)
            .background(if (selected) colors.signal else colors.bg)
            .then(if (selected) Modifier else Modifier.border(1.dp, colors.borderStrong, CircleShape))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp),
        color = if (selected) colors.onSignal else colors.text,
    )
}

/**
 * Fetched model ids narrowed by what is typed, in a bordered list: the typed one is checked, each shows whether it can
 * use tools. Typing a name by hand always works.
 */
@Composable
private fun ModelChoices(form: ProviderFormState, onLoad: () -> Unit, onPick: (String) -> Unit) {
    val colors = LumynoidTheme.colors
    when (val models = form.models) {
        ModelsState.Idle -> SmallPill(stringResource(R.string.provider_load_models), onLoad)
        is ModelsState.Loading -> CircularProgressIndicator(Modifier.size(22.dp), color = colors.signal, strokeWidth = 2.dp)
        is ModelsState.Unavailable -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.provider_models_unavailable), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            SmallPill(stringResource(R.string.provider_load_models_again), onLoad)
        }
        is ModelsState.Loaded -> {
            val query = form.model.trim()
            val entries = models.catalog.entries
            val matches = entries.asSequence().filter { it.id.contains(query, ignoreCase = true) }.take(MAX_SUGGESTIONS).toList()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (matches.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().clip(LumynoidShapes.card).border(1.dp, colors.border, LumynoidShapes.card)) {
                        matches.forEachIndexed { index, entry ->
                            if (index > 0) HorizontalDivider(color = colors.border)
                            ModelRow(entry, selected = entry.id == query) { onPick(entry.id) }
                        }
                    }
                }
                Text(stringResource(R.string.provider_models_loaded, entries.size), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
    }
}

@Composable
private fun ModelRow(entry: CatalogModel, selected: Boolean, onClick: () -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) colors.fill else colors.bg)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (selected) LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 16.dp, tint = colors.signal)
        }
        Text(
            entry.id, Modifier.weight(1f),
            style = LumynoidTheme.mono.copy(fontSize = 14.sp), color = colors.text,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        when (entry.supportsTools) {
            true -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                LucideIcon(R.drawable.ic_lucide_wrench, contentDescription = null, size = 12.dp, tint = colors.text2)
                Text(stringResource(R.string.onboarding_tools_chip), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal), color = colors.text2)
            }
            false -> Text(stringResource(R.string.provider_model_chat_only), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal), color = colors.text3)
            null -> Unit
        }
    }
}

/** The connection test: a fill box while it runs or after it worked, an error box with an x when it failed. */
@Composable
private fun TestResult(test: TestState) {
    val colors = LumynoidTheme.colors
    if (test == TestState.Idle) return
    val failed = test is TestState.Failed
    Row(
        Modifier
            .fillMaxWidth()
            .clip(LumynoidShapes.card)
            .background(if (failed) colors.errorSoft else colors.fill)
            .padding(14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (test) {
            TestState.Idle -> Unit
            TestState.Running -> {
                CircularProgressIndicator(Modifier.size(18.dp), color = colors.signal, strokeWidth = 2.dp)
                Text(stringResource(R.string.provider_testing), style = MaterialTheme.typography.bodyMedium, color = colors.text)
            }
            TestState.Success -> {
                LucideIcon(R.drawable.ic_lucide_check, contentDescription = null, size = 18.dp, tint = colors.signal)
                Text(stringResource(R.string.provider_test_ok), style = MaterialTheme.typography.bodyMedium, color = colors.text)
            }
            is TestState.Failed -> {
                LucideIcon(R.drawable.ic_lucide_x, contentDescription = null, size = 18.dp, tint = colors.error)
                Text(
                    stringResource(R.string.provider_test_failed, stringResource(test.error.reasonRes())),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.text,
                )
            }
        }
    }
}

internal fun LlmError.reasonRes(): Int = when (this) {
    LlmError.AuthFailed -> R.string.provider_reason_auth
    is LlmError.RateLimited -> R.string.provider_reason_rate_limited
    LlmError.QuotaExhausted -> R.string.provider_reason_quota
    LlmError.Network -> R.string.provider_reason_network
    LlmError.ContextLimitExceeded, is LlmError.ContextOverflow -> R.string.error_context_limit_exceeded
    LlmError.Server, LlmError.ToolsUnsupported, LlmError.ToolChoiceUnsupported, LlmError.MalformedToolCall,
    LlmError.ImagesUnsupported, is LlmError.ImagesRejected,
    is LlmError.RouteExhausted, LlmError.BudgetExhausted -> R.string.provider_reason_server
}

internal const val MAX_SUGGESTIONS = 6
