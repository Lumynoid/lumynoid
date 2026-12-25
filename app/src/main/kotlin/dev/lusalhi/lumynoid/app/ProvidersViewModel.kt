package dev.lusalhi.lumynoid.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ConnectOutcome
import dev.lusalhi.lumynoid.core.ConnectionTestResult
import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.ContextLimitSource
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderOverview
import dev.lusalhi.lumynoid.core.ProviderPreset
import dev.lusalhi.lumynoid.core.ProviderPresets
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.ProviderSummary
import dev.lusalhi.lumynoid.core.activeAfterDeleting
import dev.lusalhi.lumynoid.core.connectAndSave
import dev.lusalhi.lumynoid.core.normalizeProviderBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    data object Success : TestState
    data class Failed(val error: LlmError) : TestState
}

sealed interface ModelsState {
    data object Idle : ModelsState
    class Loading : ModelsState
    data class Loaded(val catalog: ModelListResult.Models) : ModelsState

    /** The provider gave no usable list; the user types the model name instead. */
    data class Unavailable(val error: LlmError?) : ModelsState
}

/** The add/edit form. [id] is null while adding a new provider. */
data class ProviderFormState(
    val id: String? = null,
    val presetId: String? = null,
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val name: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val keySaved: Boolean = false,
    val makeActive: Boolean = false,
    val alreadyActive: Boolean = false,
    val models: ModelsState = ModelsState.Idle,
    val test: TestState = TestState.Idle,
    val showMissing: Boolean = false,
    val busy: Boolean = false,
) {
    val baseUrlMissing get() = baseUrl.isBlank()
    val baseUrlInvalid get() = baseUrl.isNotBlank() && normalizeProviderBaseUrl(baseUrl) == null
    val apiKeyMissing get() = apiKey.isBlank() && !keySaved
    val modelMissing get() = model.isBlank()
    val complete get() = !baseUrlMissing && !baseUrlInvalid && !apiKeyMissing && !modelMissing
    val canListModels get() = !baseUrlMissing && !baseUrlInvalid && !apiKeyMissing

    fun toDraft() = ProviderDraft(
        id, presetId, name, baseUrl, apiKey, model, makeActive, kind, catalog = (models as? ModelsState.Loaded)?.catalog,
    )
}

data class CallLimitState(
    val savedLimit: Int,
    val input: String = savedLimit.toString(),
    val saving: Boolean = false,
    val saveFailed: Boolean = false,
) {
    val limit get() = input.trim().toIntOrNull()?.takeIf { it > 0 }
    val canSave get() = limit != null && limit != savedLimit && !saving

    internal fun withSavedLimit(latest: Int): CallLimitState = when {
        saving || latest == savedLimit -> this
        input == savedLimit.toString() -> CallLimitState(latest)
        else -> copy(savedLimit = latest, saveFailed = saveFailed && limit != latest)
    }
}

/**
 * The sheet that sets one model's context limit (AD-30). An empty field means automatic; anything else is a whole number from
 * [ContextLimit.MIN_MANUAL]. It is saved on its own, apart from the form.
 */
data class ContextLimitEdit(
    val providerId: String,
    val modelId: String,
    val input: String,
    val saving: Boolean = false,
    val saveFailed: Boolean = false,
) {
    /** Null for an empty field, which clears the user's limit. */
    val limit: Int? get() = input.trim().toIntOrNull()

    val valid: Boolean get() = input.isBlank() || (limit?.let { it >= ContextLimit.MIN_MANUAL } == true)

    val canSave: Boolean get() = valid && !saving
}

/** The confirm sheet that deletes the provider being edited; [busy] while it runs, [failed] after an error. */
data class ProviderDeleteState(val busy: Boolean = false, val failed: Boolean = false)

data class ProvidersState(
    val loaded: Boolean = false,
    val providers: List<ProviderSummary> = emptyList(),
    val active: ActiveModel? = null,
    val form: ProviderFormState? = null,
    val callLimit: CallLimitState? = null,
    val backups: List<BackupModel> = emptyList(),
    val savingBackups: Boolean = false,
    val backupSaveFailed: Boolean = false,
    val limitEdit: ContextLimitEdit? = null,
    /** Non-null while the delete sheet of the edited provider is open. */
    val delete: ProviderDeleteState? = null,
    /** After the last provider was deleted, setup starts at "Choose provider" instead of the welcome screen. */
    val firstRunAtChoose: Boolean = false,
) {
    /** The form of the very first provider: nothing is saved yet, so setup is guided. */
    val isFirstRun get() = form != null && form.id == null && providers.isEmpty()

    /** Where first-run setup starts: at "Choose provider" after the last provider was deleted, else at the welcome screen. */
    internal val firstRunStep get() = if (firstRunAtChoose) OnboardingStep.CHOOSE else OnboardingStep.WELCOME

    /** The chat choice once [providerId] is deleted, by the same rule the admin applies. */
    internal fun activeAfterDeleting(providerId: String): ActiveModel? =
        ProviderOverview(providers, active, backups).activeAfterDeleting(providerId)

    /**
     * The state once [providerId] is deleted: it is out of the list and the backups, and the chat choice moves on. The form and
     * its sheets close; with no provider left, first-run setup opens at "Choose provider" in the same update, so the empty list
     * never shows.
     */
    internal fun afterDelete(providerId: String): ProvidersState {
        val remaining = providers.filterNot { it.id == providerId }
        val none = remaining.isEmpty()
        return copy(
            providers = remaining,
            active = activeAfterDeleting(providerId),
            backups = backups.filterNot { it.providerId == providerId },
            form = if (none) firstRunForm() else null,
            firstRunAtChoose = none,
            limitEdit = null,
            delete = null,
        )
    }
}

/** First run starts with OpenRouter. A custom endpoint starts blank and uses the compatible protocol. */
internal fun firstRunForm(preset: ProviderPreset? = ProviderPresets.all.first()) = ProviderFormState(
    presetId = preset?.id,
    kind = preset?.kind ?: ProviderKind.OPENAI_COMPATIBLE,
    name = preset?.name.orEmpty(),
    baseUrl = preset?.baseUrl.orEmpty(),
    makeActive = true,
)

class ProvidersViewModel(application: Application) : AndroidViewModel(application) {

    private val graph = (application as LumynoidApp).graph
    private val admin = graph.providerAdmin
    private val taskSettings = graph.data.taskSettings
    private val overviewLock = Mutex()

    private val _state = MutableStateFlow(ProvidersState())
    val state: StateFlow<ProvidersState> = _state

    internal val routerState = graph.llm.state

    fun editCallLimit(input: String) = _state.update { current ->
        val limit = current.callLimit ?: return@update current
        if (limit.saving) return@update current
        current.copy(callLimit = limit.copy(input = input, saveFailed = false))
    }

    fun saveCallLimit() {
        val current = _state.value.callLimit ?: return
        val limit = current.limit ?: return
        if (!current.canSave) return
        _state.update { it.copy(callLimit = current.copy(saving = true, saveFailed = false)) }
        viewModelScope.launch {
            val saved = taskSettings.saveMaxLlmCalls(limit)
            val latest = taskSettings.maxLlmCalls()
            val updated = if (saved) CallLimitState(latest) else current.copy(saveFailed = true).withSavedLimit(latest)
            _state.update { it.copy(callLimit = updated) }
        }
    }

    /** Re-reads settings when opened. With no saved providers, opens the form for the first one. */
    suspend fun refresh() {
        val limit = taskSettings.maxLlmCalls()
        _state.update { it.copy(callLimit = it.callLimit?.withSavedLimit(limit) ?: CallLimitState(limit)) }
        reloadOverview(closeForm = false)
    }

    internal suspend fun refreshQuotas(providers: List<ProviderSummary>) = coroutineScope {
        for (provider in providers) launch { admin.fetchQuota(provider.id) }
    }

    /** Re-reads the saved providers into the state; [closeForm] also drops the form that was just saved. */
    private suspend fun reloadOverview(closeForm: Boolean): ProviderOverview = overviewLock.withLock {
        val overview = admin.overview()
        _state.update { current ->
            val form = when {
                closeForm -> null
                else -> current.form ?: if (overview.providers.isEmpty()) firstRunForm() else null
            }
            // Only a refresh marks the list as loaded; a save or connect keeps the flag as it was.
            current.copy(
                loaded = current.loaded || !closeForm,
                providers = overview.providers,
                active = overview.active,
                form = form,
                backups = overview.backups,
            )
        }
        overview
    }

    fun startAdd() = _state.update {
        it.copy(form = ProviderFormState(makeActive = it.active == null))
    }

    fun startEdit(provider: ProviderSummary) = _state.update {
        val isActive = it.active?.providerId == provider.id
        val model = if (isActive) it.active.modelId else provider.models.lastOrNull().orEmpty()
        it.copy(
            form = ProviderFormState(
                id = provider.id,
                presetId = provider.presetId,
                kind = provider.kind,
                name = provider.name,
                baseUrl = provider.baseUrl,
                model = model,
                keySaved = true,
                makeActive = isActive,
                alreadyActive = isActive,
            ),
        )
    }

    fun closeForm() = _state.update { it.copy(form = null, limitEdit = null, delete = null) }

    /** Opens the delete sheet for the saved provider being edited, unless the form is busy, a test runs or backups are saving. */
    fun askDelete() = _state.update { current ->
        val form = current.form
        if (form?.id == null || form.busy || form.test == TestState.Running || current.savingBackups) current
        else current.copy(delete = ProviderDeleteState())
    }

    fun cancelDelete() = _state.update { if (it.delete?.busy == true) it else it.copy(delete = null) }

    /**
     * Removes the provider being edited. On success it leaves the list and the form closes; with no provider left, first-run
     * setup opens at "Choose provider" in the same update, so no empty list shows. A failure keeps the sheet open.
     * [onDeleted] runs once the delete succeeded.
     */
    fun deleteProvider(onDeleted: () -> Unit) {
        val current = _state.value
        val id = current.form?.id ?: return
        if (current.delete == null || current.delete.busy || current.savingBackups) return
        _state.update { it.copy(delete = ProviderDeleteState(busy = true)) }
        viewModelScope.launch {
            try {
                admin.delete(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(delete = ProviderDeleteState(failed = true)) }
                return@launch
            }
            overviewLock.withLock { _state.update { it.afterDelete(id) } }
            onDeleted()
        }
    }

    /** Opens the sheet for [modelId] of the provider being edited, with the user's limit in the field or nothing for automatic. */
    fun openContextLimit(providerId: String, modelId: String) = _state.update { current ->
        val limit = current.providers.firstOrNull { it.id == providerId }?.contextLimits?.get(modelId)
            ?.takeIf { it.source == ContextLimitSource.MANUAL }
        current.copy(limitEdit = ContextLimitEdit(providerId, modelId, limit?.tokens?.toString().orEmpty()))
    }

    fun editContextLimit(input: String) = _state.update { current ->
        val edit = current.limitEdit ?: return@update current
        if (edit.saving) current else current.copy(limitEdit = edit.copy(input = input, saveFailed = false))
    }

    fun closeContextLimit() = _state.update { current ->
        if (current.limitEdit?.saving == true) current else current.copy(limitEdit = null)
    }

    /** Saves at once, apart from the form: the sheet closes and the list shows the new limit and where it comes from. */
    fun saveContextLimit() {
        val edit = _state.value.limitEdit?.takeIf { it.canSave } ?: return
        _state.update { it.copy(limitEdit = edit.copy(saving = true, saveFailed = false)) }
        viewModelScope.launch {
            val saved = try {
                admin.setContextLimit(edit.providerId, edit.modelId, edit.limit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (saved) {
                reloadOverview(closeForm = false)
                _state.update { it.copy(limitEdit = null) }
            } else {
                _state.update { it.copy(limitEdit = edit.copy(saving = false, saveFailed = true)) }
            }
        }
    }

    /** A user edit: it makes an earlier test result stale. */
    fun edit(transform: (ProviderFormState) -> ProviderFormState) = patch { previous ->
        val updated = transform(previous)
        updated.copy(
            test = TestState.Idle,
            models = if (updated.hasSameCatalogSettings(previous)) updated.models else ModelsState.Idle,
        )
    }

    private fun ProviderFormState.hasSameCatalogSettings(other: ProviderFormState) =
        id == other.id && kind == other.kind && baseUrl == other.baseUrl && apiKey == other.apiKey

    private fun patch(transform: (ProviderFormState) -> ProviderFormState) =
        _state.update { s -> s.copy(form = s.form?.let(transform)) }

    fun choosePreset(preset: ProviderPreset?) = edit { f ->
        val previous = ProviderPresets.byId(f.presetId)
        val nameWasAutomatic = f.name.isBlank() || f.name == previous?.name
        val urlWasAutomatic = f.baseUrl.isBlank() || f.baseUrl == previous?.baseUrl
        f.copy(
            presetId = preset?.id,
            kind = preset?.kind ?: ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = if (urlWasAutomatic) preset?.baseUrl.orEmpty() else f.baseUrl,
            name = if (nameWasAutomatic) preset?.name.orEmpty() else f.name,
            models = ModelsState.Idle,
        )
    }

    fun loadModels() {
        val form = _state.value.form ?: return
        if (!form.canListModels) {
            patch { it.copy(showMissing = true) }
            return
        }
        val sent = form.toDraft()
        val loading = ModelsState.Loading()
        patch { it.copy(models = loading) }
        viewModelScope.launch {
            val result = admin.listModels(sent)
            _state.update { s ->
                val current = s.form ?: return@update s
                // A new request or form, or an edit to the connection, supersedes this result.
                if (current.models !== loading) return@update s
                val models = when (result) {
                    is ModelListResult.Models -> ModelsState.Loaded(result)
                    is ModelListResult.Unavailable -> ModelsState.Unavailable(result.error)
                }
                s.copy(form = current.copy(models = models))
            }
            // Loading the list refreshes the limits of the saved models; the limit list reads them from the saved providers.
            reloadOverview(closeForm = false)
        }
    }

    fun testConnection() {
        val form = _state.value.form ?: return
        if (!form.complete) {
            patch { it.copy(showMissing = true) }
            return
        }
        val sent = form.toDraft()
        patch { it.copy(test = TestState.Running) }
        viewModelScope.launch {
            val result = admin.testConnection(sent)
            _state.update { s ->
                val current = s.form ?: return@update s
                // A result belongs to the settings that were sent: never show "Connected" for edited ones.
                val fresh = isFresh(current, sent)
                s.copy(
                    form = when {
                        !fresh -> if (current.test == TestState.Running) current.copy(test = TestState.Idle) else current
                        else -> when (result) {
                            ConnectionTestResult.Success -> current.copy(test = TestState.Success)
                            is ConnectionTestResult.Failure -> current.copy(test = TestState.Failed(result.error))
                            // The stored key is gone: let the key field ask for a new one.
                            ConnectionTestResult.Incomplete ->
                                current.copy(test = TestState.Idle, showMissing = true, keySaved = false)
                        }
                    },
                )
            }
        }
    }

    /** A result belongs to the settings that were sent; a name or "use for chat" edit does not change what was tested. */
    private fun isFresh(current: ProviderFormState, sent: ProviderDraft) =
        current.toDraft().copy(makeActive = sent.makeActive, name = sent.name, catalog = sent.catalog) == sent

    /**
     * First run: tests the connection and saves only when it works, then [onStarted] runs. With a key but no model yet,
     * it loads the model list instead and sends nothing.
     */
    fun connect(onStarted: () -> Unit) {
        val form = _state.value.form ?: return
        if (form.busy || form.test == TestState.Running) return
        if (!form.complete) {
            patch { it.copy(showMissing = true) }
            if (form.modelMissing && form.canListModels && form.models == ModelsState.Idle) loadModels()
            return
        }
        val sent = form.toDraft()
        patch { it.copy(test = TestState.Running, busy = true) }
        viewModelScope.launch {
            when (val outcome = connectAndSave(admin, sent)) {
                ConnectOutcome.Started -> {
                    // The tested settings are saved. If the user edited the form while the test ran, keep it open
                    // with those edits, tied to the saved provider so a later Save updates it instead of adding another.
                    val edited = _state.value.form?.let { it.toDraft().copy(catalog = sent.catalog) != sent } == true
                    val overview = reloadOverview(closeForm = !edited)
                    if (edited) {
                        patch {
                            val id = it.id ?: overview.providers.singleOrNull()?.id
                            it.copy(
                                test = TestState.Idle,
                                busy = false,
                                id = id,
                                models = if (id == it.id) it.models else ModelsState.Idle,
                            )
                        }
                    } else if (overview.active != null) {
                        onStarted()
                    }
                }
                is ConnectOutcome.TestFailed -> patch { current ->
                    // A failure for settings the user has since edited is stale: drop it.
                    when {
                        isFresh(current, sent) -> current.copy(test = TestState.Failed(outcome.error), busy = false)
                        current.test == TestState.Running -> current.copy(test = TestState.Idle, busy = false)
                        else -> current.copy(busy = false)
                    }
                }
                // The stored key is gone or a field is blank: let the form ask again.
                ConnectOutcome.Incomplete -> patch {
                    it.copy(test = TestState.Idle, showMissing = true, keySaved = false, busy = false)
                }
            }
        }
    }

    /** Saves the form. [onFirstProviderActive] runs when this save gave the app its first usable provider. */
    fun save(onFirstProviderActive: () -> Unit) {
        val before = _state.value
        val form = before.form ?: return
        if (!form.complete) {
            patch { it.copy(showMissing = true) }
            return
        }
        patch { it.copy(busy = true) }
        viewModelScope.launch {
            when (admin.save(form.toDraft())) {
                ProviderSaveResult.SAVED -> {
                    val overview = reloadOverview(closeForm = true)
                    if (before.active == null && overview.active != null) onFirstProviderActive()
                }
                // A saved provider whose key went missing also lands here: the key field must ask again.
                ProviderSaveResult.INCOMPLETE -> patch { it.copy(showMissing = true, busy = false, keySaved = false) }
            }
        }
    }

    /** "Use for chat" on a card: the provider's most recently saved model becomes the app-wide choice. */
    fun use(provider: ProviderSummary) {
        val model = provider.models.lastOrNull() ?: return
        viewModelScope.launch {
            admin.select(provider.id, model)
            val overview = admin.overview()
            _state.update { it.copy(active = overview.active) }
        }
    }

    /** Choosing a saved model for a disabled provider adds it to the end of the chain. */
    fun chooseBackupModel(providerId: String, modelId: String) = updateBackups { backups ->
        val choice = BackupModel(providerId, modelId)
        val index = backups.indexOfFirst { it.providerId == providerId }
        if (index == -1) backups + choice else backups.toMutableList().apply { this[index] = choice }
    }

    fun disableBackup(providerId: String) = updateBackups { backups ->
        backups.filterNot { it.providerId == providerId }
    }

    fun moveBackup(providerId: String, earlier: Boolean) = updateBackups { backups ->
        val index = backups.indexOfFirst { it.providerId == providerId }
        val destination = if (earlier) index - 1 else index + 1
        if (index in backups.indices && destination in backups.indices) {
            backups.toMutableList().apply { add(destination, removeAt(index)) }
        } else {
            backups
        }
    }

    private fun updateBackups(edit: (List<BackupModel>) -> List<BackupModel>) {
        if (_state.value.savingBackups) return
        _state.update { it.copy(savingBackups = true, backupSaveFailed = false) }
        viewModelScope.launch {
            overviewLock.withLock {
                val current = _state.value.backups
                val backups = edit(current)
                if (backups == current) {
                    _state.update { it.copy(savingBackups = false) }
                    return@withLock
                }
                try {
                    admin.setBackups(backups)
                    _state.update { it.copy(backups = backups, savingBackups = false) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _state.update { it.copy(savingBackups = false, backupSaveFailed = true) }
                }
            }
        }
    }
}
