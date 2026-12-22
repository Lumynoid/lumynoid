package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeAdmin(
    private val test: ConnectionTestResult,
    private val save: ProviderSaveResult = ProviderSaveResult.SAVED,
) : ProviderAdminPort {
    val tested = mutableListOf<ProviderDraft>()
    val saved = mutableListOf<ProviderDraft>()

    override suspend fun overview(): ProviderOverview = error("not used")
    override suspend fun save(draft: ProviderDraft): ProviderSaveResult { saved += draft; return save }
    override suspend fun listModels(draft: ProviderDraft): ModelListResult = error("not used")
    override suspend fun listModels(providerId: String): ModelListResult = error("not used")
    override suspend fun addModel(providerId: String, modelId: String, catalog: ModelListResult.Models): Boolean = error("not used")
    override suspend fun fetchQuota(providerId: String) = error("not used")
    override suspend fun testConnection(draft: ProviderDraft): ConnectionTestResult { tested += draft; return test }
    override suspend fun select(providerId: String, modelId: String) = error("not used")
    override suspend fun setBackups(backups: List<BackupModel>) = error("not used")
    override suspend fun setContextLimit(providerId: String, modelId: String, limit: Int?): Boolean = error("not used")
    override suspend fun delete(providerId: String) = error("not used")
}

class ProviderSetupTest {
    private val draft = ProviderDraft(null, "openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "key", "some/model", makeActive = true)

    @Test
    fun successSavesTheTestedDraft() = runTest {
        val admin = FakeAdmin(ConnectionTestResult.Success)
        assertEquals(ConnectOutcome.Started, connectAndSave(admin, draft))
        assertEquals(listOf(draft), admin.tested)
        assertEquals(listOf(draft), admin.saved)
    }

    @Test
    fun failureNeverSavesAndCarriesTheReason() = runTest {
        val admin = FakeAdmin(ConnectionTestResult.Failure(LlmError.AuthFailed))
        assertEquals(ConnectOutcome.TestFailed(LlmError.AuthFailed), connectAndSave(admin, draft))
        assertTrue(admin.saved.isEmpty())
    }

    @Test
    fun incompleteNeverSaves() = runTest {
        val admin = FakeAdmin(ConnectionTestResult.Incomplete)
        assertEquals(ConnectOutcome.Incomplete, connectAndSave(admin, draft))
        assertTrue(admin.saved.isEmpty())
    }

    @Test
    fun aSaveThatComesBackIncompleteIsNotReportedAsStarted() = runTest {
        val admin = FakeAdmin(ConnectionTestResult.Success, ProviderSaveResult.INCOMPLETE)
        assertEquals(ConnectOutcome.Incomplete, connectAndSave(admin, draft))
    }

    private fun summary(id: String, vararg models: String) = ProviderSummary(id, id, null, "https://$id.test/v1", models.toList())

    private val three = listOf(summary("a", "a1", "a2"), summary("b", "b1", "b2"), summary("c", "c1", "c2"))

    @Test
    fun deletingAnotherProviderLeavesTheChatChoiceAlone() {
        val overview = ProviderOverview(three, ActiveModel("a", "a1"), listOf(BackupModel("b", "b1")))
        assertEquals(ActiveModel("a", "a1"), overview.activeAfterDeleting("b"))
        assertNull(ProviderOverview(three, null).activeAfterDeleting("b"))
    }

    @Test
    fun deletingTheChatProviderPicksTheFirstBackupOfAnotherProvider() {
        val overview = ProviderOverview(
            three, ActiveModel("a", "a1"),
            listOf(BackupModel("a", "a2"), BackupModel("c", "c1"), BackupModel("b", "b2")),
        )
        assertEquals(ActiveModel("c", "c1"), overview.activeAfterDeleting("a"))
    }

    @Test
    fun withoutBackupsItPicksTheNewestOtherProviderAndItsNewestModel() {
        val overview = ProviderOverview(three, ActiveModel("c", "c1"))
        assertEquals(ActiveModel("b", "b2"), overview.activeAfterDeleting("c"))
        // A newer provider without saved models is passed over for the newest one that has one.
        val withEmptyNewest = ProviderOverview(three + summary("d"), ActiveModel("c", "c1"))
        assertEquals(ActiveModel("b", "b2"), withEmptyNewest.activeAfterDeleting("c"))
    }

    @Test
    fun withNoOtherProviderThereIsNoChoice() {
        assertNull(ProviderOverview(listOf(summary("a", "a1")), ActiveModel("a", "a1")).activeAfterDeleting("a"))
        val onlyBackupIsItself = ProviderOverview(listOf(summary("a", "a1")), ActiveModel("a", "a1"), listOf(BackupModel("a", "a1")))
        assertNull(onlyBackupIsItself.activeAfterDeleting("a"))
    }
}
