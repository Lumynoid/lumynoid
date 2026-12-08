package dev.lusalhi.lumynoid.app

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** The app-wide theme choice. SYSTEM follows the phone's dark-theme setting, live. */
internal enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** The option's name, as Settings and the first-run look step show it. */
@StringRes
internal fun ThemeMode.labelRes(): Int = when (this) {
    ThemeMode.SYSTEM -> R.string.theme_mode_system
    ThemeMode.LIGHT -> R.string.theme_mode_light
    ThemeMode.DARK -> R.string.theme_mode_dark
}

@DrawableRes
internal fun ThemeMode.iconRes(): Int = when (this) {
    ThemeMode.SYSTEM -> R.drawable.ic_lucide_smartphone
    ThemeMode.LIGHT -> R.drawable.ic_lucide_sun
    ThemeMode.DARK -> R.drawable.ic_lucide_moon
}

/** The uiMode an activity runs with: the phone's own for SYSTEM, otherwise the phone's with the night bits replaced. */
internal fun nightModeFor(mode: ThemeMode, systemUiMode: Int): Int {
    val others = systemUiMode and Configuration.UI_MODE_NIGHT_MASK.inv()
    return when (mode) {
        ThemeMode.SYSTEM -> systemUiMode
        ThemeMode.LIGHT -> others or Configuration.UI_MODE_NIGHT_NO
        ThemeMode.DARK -> others or Configuration.UI_MODE_NIGHT_YES
    }
}

/** The [UiModeManager.setApplicationNightMode] value for a mode (API 31+). */
internal fun ThemeMode.applicationNightMode(): Int = when (this) {
    ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
    ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
    ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
}

/**
 * The saved choice: one small file, read from disk on every call so the `:preview` process never sees a stale value
 * (SharedPreferences would cache it per process). A missing, unreadable or unknown value reads as SYSTEM.
 */
internal class ThemeModeStore(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, FILE_NAME))

    fun read(): ThemeMode {
        val saved = try {
            file.readText().trim()
        } catch (_: Exception) {
            return ThemeMode.SYSTEM
        }
        return ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.SYSTEM
    }

    /** Written to a temporary file and renamed over the old one, so a reader never sees half a value. */
    fun write(mode: ThemeMode) {
        val dir = checkNotNull(file.parentFile)
        dir.mkdirs()
        val temporary = File(dir, "${file.name}.tmp")
        temporary.writeText(mode.name)
        if (!temporary.renameTo(file)) {
            temporary.delete()
            file.writeText(mode.name)
        }
    }

    private companion object {
        const val FILE_NAME = "theme_mode"
    }
}

/**
 * The main process's view of the choice, so Settings and the first-run look step always show the same value. On API 31+ the system
 * keeps the app's night mode itself: it covers every process and the starting window, and relaunches activities
 * whose night mode changes. Before API 31 the activities carry it in their own configuration ([themeOverrideFor]).
 */
internal class ThemeModeSetting(private val context: Context) {
    private val store = ThemeModeStore(context)
    private val current = MutableStateFlow(store.read())
    val mode: StateFlow<ThemeMode> = current.asStateFlow()

    /**
     * Saves [mode] first, so a relaunched activity and the `:preview` process read the new value, then applies it.
     * Returns true when the caller must recreate its activity itself (before API 31, and only on a change).
     */
    fun choose(mode: ThemeMode): Boolean {
        if (mode == current.value && mode == store.read()) return false
        store.write(mode)
        current.value = mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pushApplicationNightMode(context, mode)
            return false
        }
        return true
    }
}

/**
 * API 31+: hands the saved choice to the system once per app start. The system offers no way to read it back, so
 * the value is always sent; an unchanged one is a no-op, a different one (an interrupted save) is corrected.
 */
internal fun syncApplicationNightMode(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) pushApplicationNightMode(context, ThemeModeStore(context).read())
}

private fun pushApplicationNightMode(context: Context, mode: ThemeMode) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    context.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(mode.applicationNightMode())
}

/**
 * Before API 31: the override an activity applies in `attachBaseContext` so its Compose screens, system bars and
 * framework pickers (all resolved through `values-night`) follow the choice. Null for SYSTEM and on API 31+.
 */
internal fun themeOverrideFor(base: Context): Configuration? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return null
    val mode = ThemeModeStore(base).read()
    if (mode == ThemeMode.SYSTEM) return null
    return Configuration().apply { uiMode = nightModeFor(mode, base.resources.configuration.uiMode) }
}
