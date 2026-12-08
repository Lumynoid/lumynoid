package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.ProviderPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {
    @Test fun backWalksKeyToChooseToLookToWelcomeThenLeaves() {
        assertEquals(OnboardingStep.CHOOSE, OnboardingStep.KEY.previous())
        assertEquals(OnboardingStep.THEME, OnboardingStep.CHOOSE.previous())
        assertEquals(OnboardingStep.WELCOME, OnboardingStep.THEME.previous())
        assertNull(OnboardingStep.WELCOME.previous())
    }

    @Test fun choosingAlwaysContinuesToTheKeyScreen() {
        assertEquals(OnboardingStep.KEY, stepAfterChoose())
    }

    @Test fun customFieldsShowOnlyWithoutAPreset() {
        assertFalse(showsCustomFields(firstRunForm()))
        assertTrue(showsCustomFields(firstRunForm().copy(presetId = null)))
    }

    @Test fun saveAnywayShowsOnlyAfterAFailedTest() {
        val form = firstRunForm()
        assertTrue(showsSaveAnyway(form.copy(test = TestState.Failed(LlmError.AuthFailed))))
        assertFalse(showsSaveAnyway(form.copy(test = TestState.Idle)))
        assertFalse(showsSaveAnyway(form.copy(test = TestState.Running)))
        assertFalse(showsSaveAnyway(form.copy(test = TestState.Success)))
    }

    @Test fun continueNeedsASelectedPreset() {
        assertTrue(canContinue(firstRunForm()))
        assertFalse(canContinue(firstRunForm().copy(presetId = null)))
    }

    @Test fun aNewChoiceDropsEverythingTypedForTheOldOne() {
        val typed = firstRunForm().copy(
            presetId = null, name = "Mine", baseUrl = "https://example.test/v1", apiKey = "k", model = "m", keySaved = true,
        )
        val cleared = typed.forNewChoice()
        assertEquals("", cleared.name)
        assertEquals("", cleared.baseUrl)
        assertEquals("", cleared.apiKey)
        assertEquals("", cleared.model)
        assertFalse(cleared.keySaved)
    }

    @Test fun backWaitsWhileConnecting() {
        val form = firstRunForm()
        assertFalse(backLocked(form))
        assertTrue(backLocked(form.copy(busy = true)))
        assertTrue(backLocked(form.copy(test = TestState.Running)))
        assertFalse(backLocked(form.copy(test = TestState.Failed(LlmError.AuthFailed))))
    }

    @Test fun everyPresetHasADescription() {
        ProviderPresets.all.forEach { preset ->
            assertNotNull("No onboarding description for preset ${preset.id}", presetDescriptionRes(preset.id))
        }
        assertNull(presetDescriptionRes("unknown"))
    }
}
