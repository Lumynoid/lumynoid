package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ProviderSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderDeleteTest {
    private fun summary(id: String, name: String, vararg models: String) =
        ProviderSummary(id, name, null, "https://$id.test/v1", models.toList())

    private val one = summary("p1", "One", "m1")
    private val two = summary("p2", "Two", "m2a", "m2b")
    private val three = summary("p3", "Three", "m3")

    /** The edit form of [id] with its delete sheet open. */
    private fun asking(
        id: String,
        providers: List<ProviderSummary>,
        active: ActiveModel?,
        backups: List<BackupModel> = emptyList(),
        delete: ProviderDeleteState = ProviderDeleteState(),
    ) = ProvidersState(
        loaded = true,
        providers = providers,
        active = active,
        backups = backups,
        form = ProviderFormState(id = id, keySaved = true),
        delete = delete,
    )

    @Test fun theSheetStaysClosedUntilAsked() {
        val state = asking("p1", listOf(one, two), ActiveModel("p1", "m1")).copy(delete = null)
        assertNull(DeleteSheet.of(state, "p1"))
    }

    @Test fun deletingTheChatProviderNamesTheFirstOtherBackup() {
        val state = asking(
            "p1", listOf(one, two, three), ActiveModel("p1", "m1"),
            backups = listOf(BackupModel("p1", "m1"), BackupModel("p3", "m3"), BackupModel("p2", "m2a")),
        )
        val sheet = checkNotNull(DeleteSheet.of(state, "p1"))
        assertEquals("One", sheet.name)
        assertEquals("Three", sheet.next?.providerName)
        assertEquals("m3", sheet.next?.modelId)
        assertFalse(sheet.last)
    }

    @Test fun withoutBackupsItNamesTheNewestOtherProviderAndItsNewestModel() {
        val sheet = checkNotNull(DeleteSheet.of(asking("p3", listOf(one, two, three), ActiveModel("p3", "m3")), "p3"))
        assertEquals("Two", sheet.next?.providerName)
        assertEquals("m2b", sheet.next?.modelId)
    }

    @Test fun deletingAProviderChatDoesNotUseNamesNoChoice() {
        val sheet = checkNotNull(DeleteSheet.of(asking("p2", listOf(one, two), ActiveModel("p1", "m1")), "p2"))
        assertEquals("Two", sheet.name)
        assertNull(sheet.next)
        assertFalse(sheet.last)
    }

    @Test fun theLastProviderSaysSetupComesNext() {
        val sheet = checkNotNull(DeleteSheet.of(asking("p1", listOf(one), ActiveModel("p1", "m1")), "p1"))
        assertTrue(sheet.last)
        assertNull(sheet.next)
    }

    @Test fun aFailedDeleteKeepsTheSheetOpenWithItsError() {
        val busy = checkNotNull(DeleteSheet.of(asking("p2", listOf(one, two), ActiveModel("p1", "m1"), delete = ProviderDeleteState(busy = true)), "p2"))
        assertTrue(busy.busy)
        assertFalse(busy.failed)
        val failed = checkNotNull(DeleteSheet.of(asking("p2", listOf(one, two), ActiveModel("p1", "m1"), delete = ProviderDeleteState(failed = true)), "p2"))
        assertTrue(failed.failed)
        assertFalse(failed.busy)
    }

    @Test fun afterDeletingTheLastProviderSetupOpensAtChooseProviderInTheSameUpdate() {
        val state = asking("p1", listOf(one), ActiveModel("p1", "m1"), delete = ProviderDeleteState(busy = true))
            .copy(limitEdit = ContextLimitEdit("p1", "m1", ""))
        val after = state.afterDelete("p1")
        assertTrue(after.isFirstRun)
        assertEquals(firstRunForm(), after.form)
        assertEquals(OnboardingStep.CHOOSE, after.firstRunStep)
        assertNull(after.active)
        assertNull(after.delete)
        assertNull(after.limitEdit)
    }

    @Test fun afterDeletingWithProvidersLeftTheFormClosesOnTheRemainingList() {
        val state = asking(
            "p1", listOf(one, two), ActiveModel("p1", "m1"),
            backups = listOf(BackupModel("p1", "m1"), BackupModel("p2", "m2a")), delete = ProviderDeleteState(busy = true),
        )
        val after = state.afterDelete("p1")
        assertEquals(listOf(BackupModel("p2", "m2a")), after.backups)
        assertNull(after.form)
        assertNull(after.delete)
        assertFalse(after.isFirstRun)
        assertEquals(listOf(two), after.providers)
        assertEquals(ActiveModel("p2", "m2a"), after.active)
        assertEquals(OnboardingStep.WELCOME, after.firstRunStep)
    }

    @Test fun aFreshAppStartsSetupAtWelcome() {
        assertEquals(OnboardingStep.WELCOME, ProvidersState().firstRunStep)
    }
}
