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
    @Test fun setupWalksTheSameStepsInBothDirectionsWithoutSkippingTheWarning() {
        val route = listOf(
            OnboardingStep.WELCOME, OnboardingStep.THEME, OnboardingStep.SECURITY, OnboardingStep.PERMISSIONS,
            OnboardingStep.SEARCH, OnboardingStep.CHOOSE, OnboardingStep.KEY,
        )
        assertEquals(route, generateSequence(OnboardingStep.WELCOME) { it.next() }.toList())
        assertEquals(route.reversed(), generateSequence(OnboardingStep.KEY) { it.previous() }.toList())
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
        val preset = ProviderPresets.all.last()
        val next = typed.forNewChoice(preset)
        assertEquals(preset.baseUrl, next.baseUrl)
        assertEquals(preset.kind, next.kind)
        assertEquals("", next.apiKey)
        assertEquals("", next.model)
        assertFalse(next.keySaved)
        assertTrue(next.makeActive)
        val custom = next.copy(apiKey = "private", model = "m").forNewChoice(null)
        assertTrue(showsCustomFields(custom))
        assertEquals("", custom.name)
        assertEquals("", custom.baseUrl)
        assertEquals("", custom.apiKey)
        assertEquals("", custom.model)
    }

    @Test fun returningToTheSameProviderKeepsTheTypedFormAndTestResult() {
        val typed = firstRunForm().copy(apiKey = "private", model = "m", test = TestState.Failed(LlmError.AuthFailed))
        assertEquals(typed, typed.forNewChoice(ProviderPresets.byId(typed.presetId)))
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
