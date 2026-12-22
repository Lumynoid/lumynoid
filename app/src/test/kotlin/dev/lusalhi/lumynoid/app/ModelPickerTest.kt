package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ConnectionTestResult
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.ProviderAdminPort
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderOverview
import dev.lusalhi.lumynoid.core.ProviderSaveResult
import dev.lusalhi.lumynoid.core.ProviderSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerTest {
    private fun summary(id: String, name: String, vararg models: String) =
        ProviderSummary(id, name, null, "https://$id.test/v1", models.toList())

    private val one = summary("p1", "One", "m1")
    private val two = summary("p2", "Two", "m2a", "m2b")
    private val empty = summary("p3", "Empty")
    private val default = ModelRef("p1", "m1")
    private val picked = ModelRef("p2", "m2b")

    private class FakeAdmin(var overview: ProviderOverview, private val fail: Boolean = false) : ProviderAdminPort {
        override suspend fun overview(): ProviderOverview {
            if (fail) throw IllegalStateException("read failed")
            return overview
        }

        override suspend fun select(providerId: String, modelId: String) = error("unused")
        override suspend fun save(draft: ProviderDraft): ProviderSaveResult = error("unused")
        override suspend fun listModels(draft: ProviderDraft): ModelListResult = error("unused")
        override suspend fun fetchQuota(providerId: String) = error("unused")
        override suspend fun testConnection(draft: ProviderDraft): ConnectionTestResult = error("unused")
        override suspend fun setBackups(backups: List<BackupModel>) = error("unused")
        override suspend fun delete(providerId: String) = error("unused")
        override suspend fun setContextLimit(providerId: String, modelId: String, limit: Int?): Boolean = error("unused")
    }

    @Test
    fun pickerListsOnlyProvidersWithASavedModel() {
        assertEquals(listOf(one, two), modelPickerProviders(listOf(one, empty, two)))
        assertTrue(modelPickerProviders(emptyList()).isEmpty())
    }

    @Test
    fun searchFindsModelsOfEveryProviderInAnyCaseAndLeavesOutTheRest() {
        val claude = summary("p4", "Claude", "opus-large", "Mini-1")
        val other = summary("p5", "Other", "gpt-MINI", "gpt-mini-2", "gpt-large")
        val providers = listOf(claude, one, other)
        val expected = listOf(claude.copy(models = listOf("Mini-1")), other.copy(models = listOf("gpt-MINI", "gpt-mini-2")))
        assertEquals(expected, searchModels(providers, "mini"))
        assertEquals(expected, searchModels(providers, "  MiNi "))
        assertTrue(searchModels(providers, "no such model").isEmpty())
        // The provider's own name is not searched.
        assertTrue(searchModels(providers, "claude").isEmpty())
    }

    @Test
    fun aChatWithoutAPickFollowsTheDefaultModel() {
        val state = resolveChatModel(listOf(one, two), default, null)
        assertEquals(default, state.activeModel)
        assertEquals(default, state.defaultModel)
        assertNull(state.pickedModel)
        assertNull(state.withdrawnModel)
    }

    @Test
    fun aChatPickOverridesTheDefaultWhileItIsStillSaved() {
        val state = resolveChatModel(listOf(one, two), default, picked)
        assertEquals(picked, state.activeModel)
        assertEquals(picked, state.pickedModel)
        assertEquals(default, state.defaultModel)
        assertNull(state.withdrawnModel)
    }

    @Test
    fun aDeletedModelFallsBackToTheDefaultAndReportsIt() {
        val state = resolveChatModel(listOf(one, summary("p2", "Two", "m2a")), default, picked)
        assertEquals(default, state.activeModel)
        assertEquals(picked, state.pickedModel)
        assertEquals(ModelWithdrawn(picked, default), state.withdrawnModel)
    }

    @Test
    fun aDeletedProviderFallsBackToTheDefaultAndReportsIt() {
        val state = resolveChatModel(listOf(one), default, picked)
        assertEquals(default, state.activeModel)
        assertEquals(ModelWithdrawn(picked, default), state.withdrawnModel)
    }

    @Test
    fun aPickedModelThatIsGoneWithoutADefaultLeavesNoActiveModel() {
        val state = resolveChatModel(listOf(summary("p2", "Two", "m2a")), default, picked)
        assertNull(state.activeModel)
        assertNull(state.withdrawnModel)
    }

    @Test
    fun aPickedSavedModelStillExists() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one, two), ActiveModel("p1", "m1")))
        assertTrue(savedModelExists(admin, "p2", "m2b"))
    }

    @Test
    fun aModelDeletedWhileThePickerWasOpenIsNotPicked() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one, summary("p2", "Two", "m2b")), ActiveModel("p1", "m1")))
        assertFalse(savedModelExists(admin, "p2", "m2a"))
    }

    @Test
    fun aProviderDeletedWhileThePickerWasOpenIsNotPicked() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one), ActiveModel("p1", "m1")))
        assertFalse(savedModelExists(admin, "p2", "m2a"))
    }

    @Test
    fun aFailedReadReportsNoSavedModel() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one), ActiveModel("p1", "m1")), fail = true)
        assertFalse(savedModelExists(admin, "p1", "m1"))
    }
}
