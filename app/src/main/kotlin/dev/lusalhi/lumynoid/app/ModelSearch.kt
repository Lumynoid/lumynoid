package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.ProviderSummary
import kotlinx.coroutines.CancellationException

/** The most matches of one provider the picker shows; its sheet lays out every row at once. */
internal const val MAX_MODEL_MATCHES = 20

/** What a search in the model picker shows for one provider. */
internal data class ModelSearchGroup(
    val provider: ProviderSummary,
    /** The saved models that match, then the ones only the provider's own list has. */
    val matches: List<CatalogModel>,
    /** How many more match than [matches] shows. */
    val hidden: Int,
    /** Where the provider's own list stands. */
    val list: ModelsState,
)

/**
 * Searches the saved models of every provider and the full lists in [lists], by provider ID. A model matches when its ID contains
 * every word of [query], in any case; provider names are not searched. A provider without a match is left out, unless its list is
 * still loading or could not be loaded.
 */
internal fun searchModels(
    providers: List<ProviderSummary>,
    lists: Map<String, ModelsState>,
    query: String,
): List<ModelSearchGroup> {
    val words = query.trim().split(WHITESPACE)
    return modelPickerProviders(providers).mapNotNull { provider ->
        val list = lists[provider.id] ?: ModelsState.Idle
        val offered = (list as? ModelsState.Loaded)?.catalog?.entries.orEmpty().associateBy { it.id }
        val saved = provider.models.map { offered[it] ?: CatalogModel(it) }
        val matches = (saved + (offered - provider.models.toSet()).values)
            .filter { model -> words.all { model.id.contains(it, ignoreCase = true) } }
        val unsettled = list is ModelsState.Loading || list is ModelsState.Unavailable
        if (matches.isEmpty() && !unsettled) return@mapNotNull null
        ModelSearchGroup(provider, matches.take(MAX_MODEL_MATCHES), (matches.size - MAX_MODEL_MATCHES).coerceAtLeast(0), list)
    }
}

/** Asks a saved provider for its full model list; a failed read counts as no list. */
internal suspend fun fullModelList(admin: ProviderAdminPort, providerId: String): ModelsState = try {
    when (val result = admin.listModels(providerId)) {
        is ModelListResult.Models -> ModelsState.Loaded(result)
        is ModelListResult.Unavailable -> ModelsState.Unavailable(result.error)
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    ModelsState.Unavailable(null)
}

/** Saves [modelId] when [list], the provider's full list, offers it. Returns false when it does not or nothing could be saved. */
internal suspend fun addOfferedModel(admin: ProviderAdminPort, providerId: String, modelId: String, list: ModelsState?): Boolean {
    val catalog = (list as? ModelsState.Loaded)?.catalog ?: return false
    if (catalog.entries.none { it.id == modelId }) return false
    return try {
        admin.addModel(providerId, modelId, catalog)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

private val WHITESPACE = Regex("\\s+")
