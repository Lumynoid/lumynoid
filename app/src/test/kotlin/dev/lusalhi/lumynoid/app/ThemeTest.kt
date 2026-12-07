package dev.lusalhi.lumynoid.app

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeTest {
    @Test
    fun lightSchemeUsesTheLightFoundationsTokens() {
        val scheme = lumynoidColorScheme(dark = false)
        assertEquals(Color(0xFFD61F69), scheme.primary)
        assertEquals(Color(0xFFFFFFFF), scheme.onPrimary)
        assertEquals(Color(0xFFFFFFFF), scheme.background)
        assertEquals(Color(0xFF0A0A0A), scheme.onSurface)
        assertEquals(Color(0xFFB42318), scheme.error)
        assertEquals(Color(0xFFCFCFCF), scheme.outline)
        assertEquals(Color(0xFFD61F69), scheme.secondaryContainer)
        assertEquals(Color(0xFFFFFFFF), scheme.onSecondaryContainer)
    }

    @Test
    fun darkSchemeUsesTheDarkFoundationsTokens() {
        val scheme = lumynoidColorScheme(dark = true)
        assertEquals(Color(0xFFFF5C9A), scheme.primary)
        assertEquals(Color(0xFF2A0012), scheme.onPrimary)
        assertEquals(Color(0xFF0A0A0A), scheme.background)
        assertEquals(Color(0xFFFAFAFA), scheme.onSurface)
        assertEquals(Color(0xFFF97066), scheme.error)
        assertEquals(Color(0xFF3B3B3B), scheme.outline)
        assertEquals(Color(0xFFFF5C9A), scheme.secondaryContainer)
        assertEquals(Color(0xFF2A0012), scheme.onSecondaryContainer)
    }

    @Test
    fun containersAndInverseRolesFollowTheMapping() {
        val light = lumynoidColorScheme(dark = false)
        val dark = lumynoidColorScheme(dark = true)
        assertEquals(Color(0xFFFDF0F5), light.primaryContainer)
        assertEquals(Color(0xFF9B1248), light.onPrimaryContainer)
        assertEquals(Color(0xFF2A0E19), dark.primaryContainer)
        assertEquals(Color(0xFFFF9CC2), dark.onPrimaryContainer)
        assertEquals(dark.primary, light.inversePrimary)
        assertEquals(light.primary, dark.inversePrimary)
        assertEquals(Color(0xFFFFFFFF), light.onError)
        assertEquals(Color(0xFF0A0A0A), dark.onError)
        assertEquals(Color(0xFFE9E9E9), light.surfaceContainerHighest)
        assertEquals(Color(0xFF171717), dark.surfaceVariant)
    }
}
