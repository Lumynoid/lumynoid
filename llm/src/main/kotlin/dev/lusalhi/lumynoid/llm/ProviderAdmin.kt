package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ConnectionTestResult
import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ProviderOverview
import dev.lusalhi.lumynoid.core.ProviderPresets
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.ProviderSummary
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.UuidV7
import dev.lusalhi.lumynoid.core.activeAfterDeleting
import dev.lusalhi.lumynoid.core.normalizeProviderBaseUrl
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/**
 * Saves providers, lists their models and tests connections for the UI (AD-23). Keys go to the secret
 * store and only a [SecretRef] is kept with the configuration (AD-15). A blank key on an
 * already-saved provider means "keep the stored key".
 */
class ProviderAdmin(
    private val adapters: ProviderAdapters,
    private val configs: ProviderConfigStore,
    private val secrets: SecretPort,
    private val router: LlmRouter,
    private val ids: IdGenerator = UuidV7,
) : ProviderAdminPort {

    // Saved-provider refreshes are ordered under the same lock as connection edits.
    private val latestCatalogs = mutableMapOf<String, CatalogStamp>()
    private val latestQuotaChecks = mutableMapOf<String, Any>()

    private class QuotaRequest(val key: String?, val revision: Any?) {
        val stamp = Any()
    }

    private class CatalogStamp(val revision: Any?)
    private class CatalogRequest(val key: String, val stamp: CatalogStamp)

    private class LoadedCatalog(
        override val entries: List<CatalogModel>,
        val providerId: String?,
        val stamp: CatalogStamp,
        val endpoint: String,
        val kind: ProviderKind,
        val keyDigest: ByteArray,
    ) : ModelListResult.Models

    override suspend fun overview(): ProviderOverview = router.configurationLock.withLock { snapshot() }

    /** [overview] without the lock, for callers that already hold it. */
    private suspend fun snapshot(): ProviderOverview {
        val providers = configs.providers()
        return ProviderOverview(
            providers = providers.map { p ->
                val models = configs.models(p.id)
                ProviderSummary(
                    p.id, p.name, p.presetId, p.baseUrl, models.map { it.modelId }, p.kind,
                    contextLimits = models.associate { it.modelId to it.contextWindow },
                )
            },
            active = configs.active(),
            backups = providers.orderedBackups().map { BackupModel(it.id, checkNotNull(it.backupModelId)) },
        )
    }

    override suspend fun delete(providerId: String) = router.configurationLock.withLock {
        val provider = configs.provider(providerId) ?: return@withLock
        val next = snapshot().activeAfterDeleting(providerId)
        // Key first: if the row delete then fails, the provider stays listed and a retry finishes the job.
        secrets.delete(provider.apiKey)
        configs.deleteProvider(providerId, next)
        router.invalidateConnection(providerId)
        latestCatalogs.remove(providerId)
        latestQuotaChecks.remove(providerId)
    }

    override suspend fun fetchQuota(providerId: String) {
        val request = router.configurationLock.withLock {
            val provider = configs.provider(providerId) ?: return
            if (provider.kind != ProviderKind.OPENAI_COMPATIBLE || !isOpenRouterEndpoint(provider.baseUrl)) return
            QuotaRequest(secrets.get(provider.apiKey)?.takeIf { it.isNotBlank() }, router.connectionRevision(providerId))
                .also { latestQuotaChecks[providerId] = it.stamp }
        }
        val result = if (request.key == null) QuotaCheck.Failed(LlmError.AuthFailed)
        else adapters.openRouterQuota.fetch(request.key)

        router.configurationLock.withLock {
            if (latestQuotaChecks[providerId] !== request.stamp) return
            latestQuotaChecks.remove(providerId)
            if (result != null && request.revision === router.connectionRevision(providerId)) {
                router.recordQuotaCheck(providerId, result)
            }
        }
    }

    override suspend fun save(draft: ProviderDraft): ProviderSaveResult = router.configurationLock.withLock {
        if (!isComplete(draft)) return@withLock ProviderSaveResult.INCOMPLETE
        val existing = draft.id?.let { configs.provider(it) }
        val oldKey = existing?.let { secrets.get(it.apiKey) }
        val newKey = draft.apiKey.trim().takeIf { it.isNotEmpty() }
        if (newKey == null && oldKey.isNullOrBlank()) return@withLock ProviderSaveResult.INCOMPLETE

        val id = existing?.id ?: ids.next()
        val ref = existing?.apiKey ?: SecretRef("provider_key_$id")
        val url = withScheme(draft.baseUrl)
        val key = newKey ?: checkNotNull(oldKey)
        val endpoint = url.trimEnd('/')
        val connectionChanged = existing != null && (!existing.matchesEndpoint(endpoint, draft.kind) || oldKey != key)
        val model = draft.model.trim()
        val catalog = draft.catalog.ifCurrent(existing?.id, endpoint, draft.kind, key)
        val config = ProviderConfig(
            id, nameFor(draft, existing, url, id), draft.presetId, url, ref, draft.kind,
            backupRank = existing?.backupRank,
            backupModelId = existing?.backupModelId,
        )
        val active = configs.active()
        if (newKey != null && newKey != oldKey) secrets.put(ref, newKey)
        if (connectionChanged) {
            router.invalidateConnection(id)
            configs.clearModelMetadata(id)
        }
        configs.save(config)
        if (!connectionChanged && existing != config) router.invalidate(id)
        if (connectionChanged && catalog != null) refreshModels(id, catalog.entries)
        configs.saveModel(catalog.profileOf(id, model))
        // Preserve the active choice when editing any other provider, unless explicitly setting it active.
        if (draft.makeActive || active == null || active.providerId == id) setActive(active, ActiveModel(id, model))
        ProviderSaveResult.SAVED
    }

    override suspend fun listModels(draft: ProviderDraft): ModelListResult {
        if (draft.baseUrl.isBlank()) return ModelListResult.Unavailable(null)
        val endpoint = normalizeProviderBaseUrl(draft.baseUrl)?.trimEnd('/')
            ?: return ModelListResult.Unavailable(null)
        val providerId = draft.id
        val sent = router.configurationLock.withLock {
            val key = keyFor(draft) ?: return ModelListResult.Unavailable(null)
            val stamp = CatalogStamp(router.connectionRevision(providerId))
            if (providerId != null) latestCatalogs[providerId] = stamp
            CatalogRequest(key, stamp)
        }
        val result = adapters.forKind(draft.kind).models(endpoint, sent.key)
        if (result !is ModelListResult.Models || result.entries.none { it.hasMetadata }) return result

        return router.configurationLock.withLock {
            if (!isCurrentCatalog(providerId, sent.stamp)) return@withLock ModelListResult.Unavailable(null)
            val saved = providerId?.let { configs.provider(it) }
            // A catalog for an edited draft can supply metadata on save, but cannot update the old connection.
            if (saved != null && saved.matchesEndpoint(endpoint, draft.kind) && secrets.get(saved.apiKey) == sent.key) {
                refreshModels(saved.id, result.entries)
            }
            LoadedCatalog(result.entries, providerId, sent.stamp, endpoint, draft.kind, keyDigest(sent.key))
        }
    }

    override suspend fun listModels(providerId: String): ModelListResult {
        val saved = router.configurationLock.withLock { configs.provider(providerId) } ?: return ModelListResult.Unavailable(null)
        return listModels(ProviderDraft(saved.id, saved.presetId, saved.name, saved.baseUrl, apiKey = "", model = "", kind = saved.kind))
    }

    override suspend fun addModel(providerId: String, modelId: String, catalog: ModelListResult.Models): Boolean =
        router.configurationLock.withLock {
            val provider = configs.provider(providerId) ?: return@withLock false
            // Saving again would move it to the end of the saved models, and the last one is what "Use for chat" takes.
            if (configs.model(providerId, modelId) == null) {
                val current = secrets.get(provider.apiKey)
                    ?.let { key -> catalog.ifCurrent(providerId, provider.baseUrl.trimEnd('/'), provider.kind, key) }
                configs.saveModel(current.profileOf(providerId, modelId))
            }
            true
        }

    /** This catalog when it was loaded over exactly this connection and nothing replaced it since; null otherwise. */
    private fun ModelListResult.Models?.ifCurrent(
        providerId: String?,
        endpoint: String,
        kind: ProviderKind,
        key: String,
    ): LoadedCatalog? = (this as? LoadedCatalog)?.takeIf {
        it.providerId == providerId && isCurrentCatalog(providerId, it.stamp) &&
            it.endpoint == endpoint && it.kind == kind && MessageDigest.isEqual(it.keyDigest, keyDigest(key))
    }

    /** The row to save for [modelId], with what this catalog says about it, if anything. */
    private fun LoadedCatalog?.profileOf(providerId: String, modelId: String): ModelProfile {
        val entry = this?.entries?.firstOrNull { it.id == modelId }
        return ModelProfile(
            providerId, modelId, entry?.supportsTools, entry?.contextLimit,
            supportsImages = entry?.supportsImages, maxOutputTokens = entry?.maxOutputTokens,
        )
    }

    private fun isCurrentCatalog(providerId: String?, stamp: CatalogStamp): Boolean =
        stamp.revision === router.connectionRevision(providerId) &&
            (providerId == null || latestCatalogs[providerId] === stamp)

    private fun ProviderConfig.matchesEndpoint(endpoint: String, kind: ProviderKind) =
        this.kind == kind && baseUrl.trimEnd('/') == endpoint

    private suspend fun refreshModels(providerId: String, entries: List<CatalogModel>) {
        val savedIds = configs.models(providerId).mapTo(HashSet()) { it.modelId }
        for (entry in entries) {
            if (entry.hasMetadata && entry.id in savedIds) {
                configs.updateModelMetadata(
                    ModelProfile(
                        providerId, entry.id, entry.supportsTools, entry.contextLimit,
                        supportsImages = entry.supportsImages, maxOutputTokens = entry.maxOutputTokens,
                    ),
                )
            }
        }
    }

    private val CatalogModel.hasMetadata
        get() = supportsTools != null || contextLimit != null || supportsImages != null || maxOutputTokens != null

    private fun keyDigest(key: String) = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())

    override suspend fun testConnection(draft: ProviderDraft): ConnectionTestResult {
        val model = draft.model.trim()
        if (!isComplete(draft)) return ConnectionTestResult.Incomplete
        val key = keyFor(draft) ?: return ConnectionTestResult.Incomplete
        // A real one-word chat request: unlike `/models`, it needs a valid key and a model that exists.
        // The first useful chunk settles it, and `first` cancels the rest of the stream.
        val request = LlmRequest(listOf(LlmMessage(Role.USER, "Reply with one word.")))
        val outcome = adapters.forKind(draft.kind).stream(withScheme(draft.baseUrl), model, key, request)
            .first { it is LlmChunk.TextDelta || it is LlmChunk.Done || it is LlmChunk.Failed }
        return when (outcome) {
            is LlmChunk.Failed -> ConnectionTestResult.Failure(outcome.error)
            else -> ConnectionTestResult.Success
        }
    }

    override suspend fun select(providerId: String, modelId: String) = router.configurationLock.withLock {
        setActive(configs.active(), ActiveModel(providerId, modelId))
    }

    private suspend fun setActive(previous: ActiveModel?, selected: ActiveModel) {
        if (previous == selected) return
        configs.setActive(selected)
        router.invalidate(selected.providerId)
    }

    override suspend fun setBackups(backups: List<BackupModel>) = router.configurationLock.withLock {
        val selected = backups.associateBy { it.providerId }
        require(selected.size == backups.size) { "Backup providers must be unique" }
        for (backup in backups) {
            require(configs.models(backup.providerId).any { it.modelId == backup.modelId }) {
                "Backup model must belong to the provider's saved models"
            }
        }
        val providers = configs.providers()
        configs.setBackups(backups)
        for (provider in providers) {
            val previousModel = provider.backupModelId.takeIf { provider.backupRank != null }
            if (previousModel != selected[provider.id]?.modelId) router.invalidate(provider.id)
        }
    }

    override suspend fun setContextLimit(providerId: String, modelId: String, limit: Int?): Boolean =
        router.configurationLock.withLock {
            if (limit != null && limit < ContextLimit.MIN_MANUAL) return@withLock false
            if (configs.model(providerId, modelId) == null) return@withLock false
            configs.setManualContextLimit(providerId, modelId, limit)
            true
        }

    private fun isComplete(draft: ProviderDraft): Boolean =
        normalizeProviderBaseUrl(draft.baseUrl) != null && draft.model.isNotBlank()

    private suspend fun keyFor(draft: ProviderDraft): String? =
        draft.apiKey.trim().ifEmpty {
            draft.id?.let { configs.provider(it) }?.let { secrets.get(it.apiKey) }
        }?.takeIf { it.isNotBlank() }

    private fun nameFor(draft: ProviderDraft, existing: ProviderConfig?, url: String, id: String): String {
        val name = draft.name.trim()
        if (name.isNotEmpty() && name != url.legacyProviderName() && name != existing?.baseUrl?.legacyProviderName()) {
            return name
        }
        return ProviderPresets.byId(draft.presetId)?.name ?: providerReference(id)
    }

    private fun withScheme(raw: String): String = checkNotNull(normalizeProviderBaseUrl(raw))
}
