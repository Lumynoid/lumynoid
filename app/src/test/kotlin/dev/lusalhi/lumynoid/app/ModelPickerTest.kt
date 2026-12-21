package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ConnectionTestResult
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

class ModelPickerTest {
    private fun summary(id: String, name: String, vararg models: String) =
        ProviderSummary(id, name, null, "https://$id.test/v1", models.toList())

    private val one = summary("p1", "One", "m1")
    private val two = summary("p2", "Two", "m2a", "m2b")
    private val empty = summary("p3", "Empty")

    private class FakeAdmin(
        var overview: ProviderOverview,
        private val failOverview: Boolean = false,
        private val failSelect: Boolean = false,
    ) : ProviderAdminPort {
        val selected = mutableListOf<Pair<String, String>>()

        override suspend fun overview(): ProviderOverview {
            if (failOverview) throw IllegalStateException("read failed")
            return overview
        }

        override suspend fun select(providerId: String, modelId: String) {
            if (failSelect) throw IllegalStateException("write failed")
            selected += providerId to modelId
            overview = overview.copy(active = ActiveModel(providerId, modelId))
        }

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
    fun pickingSelectsASavedModelAndUpdatesTheChoice() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one, two), ActiveModel("p1", "m1")))
        assertTrue(pickSavedModel(admin, "p2", "m2b"))
        assertEquals(listOf("p2" to "m2b"), admin.selected)
        assertEquals(ActiveModel("p2", "m2b"), admin.overview().active)
    }

    @Test
    fun aModelDeletedWhileThePickerWasOpenIsNotSelected() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one, summary("p2", "Two", "m2b")), ActiveModel("p1", "m1")))
        assertFalse(pickSavedModel(admin, "p2", "m2a"))
        assertTrue(admin.selected.isEmpty())
        assertEquals(ActiveModel("p1", "m1"), admin.overview().active)
    }

    @Test
    fun aProviderDeletedWhileThePickerWasOpenIsNotSelected() = runTest {
        val admin = FakeAdmin(ProviderOverview(listOf(one), ActiveModel("p1", "m1")))
        assertFalse(pickSavedModel(admin, "p2", "m2a"))
        assertTrue(admin.selected.isEmpty())
        assertEquals(ActiveModel("p1", "m1"), admin.overview().active)
    }

    @Test
    fun aFailedReadOrWriteReportsNoChange() = runTest {
        val unreadable = FakeAdmin(ProviderOverview(listOf(one), ActiveModel("p1", "m1")), failOverview = true)
        assertFalse(pickSavedModel(unreadable, "p1", "m1"))
        val unwritable = FakeAdmin(ProviderOverview(listOf(one), ActiveModel("p1", "m1")), failSelect = true)
        assertFalse(pickSavedModel(unwritable, "p1", "m1"))
        assertEquals(ActiveModel("p1", "m1"), unwritable.overview().active)
    }

}
