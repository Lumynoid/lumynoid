package dev.lusalhi.lumynoid.app

import android.app.UiModeManager
import android.content.res.Configuration
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ThemeModeTest {
    private val dir: File = Files.createTempDirectory("theme-mode").toFile()
    private val file = File(dir, "theme_mode")

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun systemKeepsThePhoneSetting() {
        val night = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        val day = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_NO
        assertEquals(night, nightModeFor(ThemeMode.SYSTEM, night))
        assertEquals(day, nightModeFor(ThemeMode.SYSTEM, day))
    }

    @Test
    fun lightAndDarkReplaceOnlyTheNightBits() {
        val carNight = Configuration.UI_MODE_TYPE_CAR or Configuration.UI_MODE_NIGHT_YES
        val carDay = Configuration.UI_MODE_TYPE_CAR or Configuration.UI_MODE_NIGHT_NO
        assertEquals(carDay, nightModeFor(ThemeMode.LIGHT, carNight))
        assertEquals(carDay, nightModeFor(ThemeMode.LIGHT, carDay))
        assertEquals(carNight, nightModeFor(ThemeMode.DARK, carDay))
        assertEquals(carNight, nightModeFor(ThemeMode.DARK, carNight))
        // An undefined night state still gets a definite one.
        assertEquals(
            Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES,
            nightModeFor(ThemeMode.DARK, Configuration.UI_MODE_TYPE_NORMAL),
        )
    }

    @Test
    fun applicationNightModeMatchesTheChoice() {
        assertEquals(UiModeManager.MODE_NIGHT_AUTO, ThemeMode.SYSTEM.applicationNightMode())
        assertEquals(UiModeManager.MODE_NIGHT_NO, ThemeMode.LIGHT.applicationNightMode())
        assertEquals(UiModeManager.MODE_NIGHT_YES, ThemeMode.DARK.applicationNightMode())
    }

    @Test
    fun aMissingFileReadsAsSystem() {
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore(file).read())
    }

    @Test
    fun everyModeRoundTrips() {
        val store = ThemeModeStore(file)
        for (mode in ThemeMode.entries) {
            store.write(mode)
            assertEquals(mode, store.read())
            // A second store on the same file stands in for the :preview process: no cached copy.
            assertEquals(mode, ThemeModeStore(file).read())
        }
        assertFalse(File(dir, "theme_mode.tmp").exists())
    }

    @Test
    fun unknownOrCorruptValuesReadAsSystem() {
        for (saved in listOf("", "NIGHT", "dark", "\u0000\u0001", "LIGHTDARK")) {
            file.writeText(saved)
            assertEquals("for '$saved'", ThemeMode.SYSTEM, ThemeModeStore(file).read())
        }
        file.writeText("DARK\n")
        assertEquals(ThemeMode.DARK, ThemeModeStore(file).read())
    }

    @Test
    fun aDirectoryInPlaceOfTheFileReadsAsSystem() {
        file.mkdirs()
        assertEquals(ThemeMode.SYSTEM, ThemeModeStore(file).read())
    }
}
