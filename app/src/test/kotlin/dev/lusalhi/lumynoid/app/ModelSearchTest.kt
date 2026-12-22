package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.ConnectionTestResult
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderOverview
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.ProviderSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ModelSearchTest {
    private class Offered(override val entries: List<CatalogModel>) : ModelListResult.Models

    private fun provider(id: String, vararg models: String) = ProviderSummary(id, id.uppercase(), null, "https://$id.test/v1", models.toList())
    private fun loaded(vararg models: CatalogModel) = ModelsState.Loaded(Offered(models.toList()))
    private fun List<ModelSearchGroup>.ids() = associate { group -> group.provider.id to group.matches.map { it.id } }

    private val router = provider("router", "acme/sonnet-1", "acme/mini")
    private val direct = provider("direct", "MINI-direct")
    private val providers = listOf(router, direct, provider("empty"))

    @Test
    fun withoutListsOnlySavedModelsAreSearchedInAnyCase() {
        val expected = mapOf("router" to listOf("acme/mini"), "direct" to listOf("MINI-direct"))
        assertEquals(expected, searchModels(providers, emptyMap(), "mini").ids())
        assertEquals(expected, searchModels(providers, emptyMap(), "  MiNi ").ids())
        assertTrue(searchModels(providers, emptyMap(), "no such model").isEmpty())
        // The provider's own name is not searched.
        assertTrue(searchModels(providers, emptyMap(), "router").isEmpty())
    }

    @Test
    fun aLoadedListAddsItsModelsAfterTheSavedOnesWithoutRepeatingThem() {
        val lists = mapOf("router" to loaded(CatalogModel("other/mini-2"), CatalogModel("acme/mini", supportsTools = false), CatalogModel("other/large")))
        val group = searchModels(providers, lists, "mini").first()
        assertEquals(listOf(CatalogModel("acme/mini", supportsTools = false), CatalogModel("other/mini-2")), group.matches)
        assertEquals(0, group.hidden)
    }

    @Test
    fun everyWordOfTheSearchMustBeInTheModelId() {
        val lists = mapOf("router" to loaded(CatalogModel("acme/sonnet-2"), CatalogModel("other/sonnet-2")))
        assertEquals(mapOf("router" to listOf("acme/sonnet-1", "acme/sonnet-2")), searchModels(providers, lists, "sonnet  ACME").ids())
    }

    @Test
    fun aLongListOfMatchesIsCutAndSaysHowManyMoreThereAre() {
        val lists = mapOf("direct" to loaded(*Array(MAX_MODEL_MATCHES + 5) { CatalogModel("mini-$it") }))
        val group = searchModels(listOf(direct), lists, "mini").single()
        assertEquals(MAX_MODEL_MATCHES, group.matches.size)
        assertEquals("MINI-direct", group.matches.first().id)
        assertEquals(6, group.hidden)
    }

    @Test
    fun aProviderStaysWhileItsListLoadsOrFailedAndGoesWhenTheListHasNoMatch() {
        val failed = ModelsState.Unavailable(LlmError.Network)
        val groups = searchModels(providers, mapOf("router" to ModelsState.Loading(), "direct" to failed), "nothing")
        assertEquals(mapOf("router" to emptyList<String>(), "direct" to emptyList()), groups.ids())
        assertEquals(failed, groups.last().list)
        assertTrue(searchModels(providers, mapOf("router" to loaded(CatalogModel("a")), "direct" to loaded()), "nothing").isEmpty())
    }

    @Test
    fun aListThatCannotBeReadCountsAsUnavailable() = runTest {
        val offered = Offered(listOf(CatalogModel("m")))
        assertEquals(ModelsState.Loaded(offered), fullModelList(FakeAdmin { offered }, "router"))
        assertEquals(
            ModelsState.Unavailable(LlmError.AuthFailed),
            fullModelList(FakeAdmin { ModelListResult.Unavailable(LlmError.AuthFailed) }, "router"),
        )
        assertEquals(ModelsState.Unavailable(null), fullModelList(FakeAdmin { throw IOException("storage") }, "router"))
    }

    @Test
    fun onlyAModelTheLoadedListOffersIsSaved() = runTest {
        val admin = FakeAdmin { error("unused") }
        assertTrue(addOfferedModel(admin, "router", "m", loaded(CatalogModel("m"))))
        assertEquals(listOf("router" to "m"), admin.added)

        assertFalse(addOfferedModel(admin, "router", "gone", loaded(CatalogModel("m"))))
        assertFalse(addOfferedModel(admin, "router", "m", ModelsState.Loading()))
        assertFalse(addOfferedModel(admin, "router", "m", null))
        assertEquals(1, admin.added.size)
        admin.failure = IOException("storage")
        assertFalse(addOfferedModel(admin, "router", "m", loaded(CatalogModel("m"))))
    }

    private class FakeAdmin(private val list: () -> ModelListResult) : ProviderAdminPort {
        val added = mutableListOf<Pair<String, String>>()
        var failure: Exception? = null

        override suspend fun listModels(providerId: String): ModelListResult = list()
        override suspend fun addModel(providerId: String, modelId: String, catalog: ModelListResult.Models): Boolean {
            failure?.let { throw it }
            return added.add(providerId to modelId)
        }

        override suspend fun overview(): ProviderOverview = error("unused")
        override suspend fun save(draft: ProviderDraft): ProviderSaveResult = error("unused")
        override suspend fun listModels(draft: ProviderDraft): ModelListResult = error("unused")
        override suspend fun fetchQuota(providerId: String) = error("unused")
        override suspend fun testConnection(draft: ProviderDraft): ConnectionTestResult = error("unused")
        override suspend fun select(providerId: String, modelId: String) = error("unused")
        override suspend fun setBackups(backups: List<BackupModel>) = error("unused")
        override suspend fun delete(providerId: String) = error("unused")
        override suspend fun setContextLimit(providerId: String, modelId: String, limit: Int?): Boolean = error("unused")
    }
}
