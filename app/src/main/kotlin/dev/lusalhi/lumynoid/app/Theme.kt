package dev.lusalhi.lumynoid.app

import android.content.res.Configuration
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The Wonder "Lumynoid - Monochrome + Pink" Foundations tokens, one instance per mode.
 * Roles that Material 3 has no slot for (text-3, signal-text, fill-strong) are read from here.
 */
@Immutable
internal class LumynoidColors(
    val bg: Color,
    val fill: Color,
    val fillStrong: Color,
    val border: Color,
    val borderStrong: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    val signal: Color,
    val onSignal: Color,
    val signalSoft: Color,
    val signalText: Color,
    val error: Color,
    val errorSoft: Color,
    val inverse: Color,
    val onInverse: Color,
) {
    companion object {
        val Light = LumynoidColors(
            bg = Color(0xFFFFFFFF),
            fill = Color(0xFFF4F4F4),
            fillStrong = Color(0xFFE9E9E9),
            border = Color(0xFFE4E4E4),
            borderStrong = Color(0xFFCFCFCF),
            text = Color(0xFF0A0A0A),
            text2 = Color(0xFF4F4F4F),
            text3 = Color(0xFF6E6E6E),
            signal = Color(0xFFD61F69),
            onSignal = Color(0xFFFFFFFF),
            signalSoft = Color(0xFFFDF0F5),
            signalText = Color(0xFF9B1248),
            error = Color(0xFFB42318),
            errorSoft = Color(0xFFFEF3F2),
            inverse = Color(0xFF0A0A0A),
            onInverse = Color(0xFFFFFFFF),
        )
        val Dark = LumynoidColors(
            bg = Color(0xFF0A0A0A),
            fill = Color(0xFF171717),
            fillStrong = Color(0xFF242424),
            border = Color(0xFF262626),
            borderStrong = Color(0xFF3B3B3B),
            text = Color(0xFFFAFAFA),
            text2 = Color(0xFFABABAB),
            text3 = Color(0xFF8C8C8C),
            signal = Color(0xFFFF5C9A),
            onSignal = Color(0xFF2A0012),
            signalSoft = Color(0xFF2A0E19),
            signalText = Color(0xFFFF9CC2),
            error = Color(0xFFF97066),
            errorSoft = Color(0xFF2A1210),
            inverse = Color(0xFFFAFAFA),
            onInverse = Color(0xFF0A0A0A),
        )
    }
}

/** The Material 3 scheme for one mode. Pure, so a unit test can check every mapped role without Compose. */
internal fun lumynoidColorScheme(dark: Boolean): ColorScheme {
    val c = if (dark) LumynoidColors.Dark else LumynoidColors.Light
    val other = if (dark) LumynoidColors.Light else LumynoidColors.Dark
    // On-error follows the mode's on-signal / on-inverse pair: white on light red, near-black on dark red.
    val onError = if (dark) c.onInverse else c.onSignal
    val scheme = if (dark) darkColorScheme() else lightColorScheme()
    return scheme.copy(
        primary = c.signal,
        onPrimary = c.onSignal,
        primaryContainer = c.signalSoft,
        onPrimaryContainer = c.signalText,
        inversePrimary = other.signal,
        secondary = c.text,
        onSecondary = c.onInverse,
        secondaryContainer = c.signal,
        onSecondaryContainer = c.onSignal,
        // Tertiary is not part of the design; keep it neutral so no stock purple can show.
        tertiary = c.text2,
        onTertiary = c.bg,
        tertiaryContainer = c.fillStrong,
        onTertiaryContainer = c.text,
        background = c.bg,
        onBackground = c.text,
        surface = c.bg,
        onSurface = c.text,
        surfaceVariant = c.fill,
        onSurfaceVariant = c.text2,
        surfaceTint = c.signal,
        inverseSurface = c.inverse,
        inverseOnSurface = c.onInverse,
        error = c.error,
        onError = onError,
        errorContainer = c.errorSoft,
        onErrorContainer = c.error,
        outline = c.borderStrong,
        outlineVariant = c.border,
        scrim = Color.Black,
        surfaceBright = c.bg,
        surfaceDim = c.fill,
        surfaceContainerLowest = c.bg,
        surfaceContainerLow = c.fill,
        surfaceContainer = c.fill,
        surfaceContainerHigh = c.fill,
        surfaceContainerHighest = c.fillStrong,
    )
}

private val Geist = FontFamily(
    Font(R.font.geist_regular, FontWeight.Normal),
    Font(R.font.geist_italic, FontWeight.Normal, FontStyle.Italic),
    Font(R.font.geist_medium, FontWeight.Medium),
    Font(R.font.geist_semibold, FontWeight.SemiBold),
    Font(R.font.geist_bold, FontWeight.Bold),
)

private val GeistMono = FontFamily(
    Font(R.font.geistmono_regular, FontWeight.Normal),
    Font(R.font.geistmono_medium, FontWeight.Medium),
)

private fun TextStyle.geist(size: Int, line: Int, weight: FontWeight, tracking: Float = 0f) = copy(
    fontFamily = Geist,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    letterSpacing = tracking.sp,
)

/** Geist on every slot, then the design's type scale on the roles it maps. */
private val lumynoidTypography: Typography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.copy(fontFamily = Geist),
        displayMedium = base.displayMedium.copy(fontFamily = Geist),
        displaySmall = base.displaySmall.copy(fontFamily = Geist),
        headlineLarge = base.headlineLarge.geist(30, 36, FontWeight.SemiBold, -0.3f),
        headlineMedium = base.headlineMedium.geist(28, 34, FontWeight.SemiBold, -0.28f),
        headlineSmall = base.headlineSmall.copy(fontFamily = Geist),
        titleLarge = base.titleLarge.geist(17, 22, FontWeight.SemiBold),
        titleMedium = base.titleMedium.geist(15, 20, FontWeight.Medium),
        titleSmall = base.titleSmall.copy(fontFamily = Geist),
        bodyLarge = base.bodyLarge.geist(16, 24, FontWeight.Normal),
        bodyMedium = base.bodyMedium.geist(14, 20, FontWeight.Normal),
        bodySmall = base.bodySmall.geist(13, 18, FontWeight.Normal),
        labelLarge = base.labelLarge.geist(15, 20, FontWeight.Medium),
        labelMedium = base.labelMedium.geist(13, 18, FontWeight.Medium),
        labelSmall = base.labelSmall.geist(12, 16, FontWeight.Medium),
    )
}

/** Corner radii from the design: card 14, composer 22, field 12, command field 10. */
internal object LumynoidShapes {
    val card = RoundedCornerShape(14.dp)
    val composer = RoundedCornerShape(22.dp)
    val field = RoundedCornerShape(12.dp)
    val commandField = RoundedCornerShape(10.dp)
}

private val lumynoidShapes = Shapes(
    extraSmall = LumynoidShapes.commandField,
    small = LumynoidShapes.field,
    medium = LumynoidShapes.card,
    large = LumynoidShapes.composer,
    extraLarge = LumynoidShapes.composer,
)

private val LumynoidMonoStyle = TextStyle(
    fontFamily = GeistMono,
    fontSize = 13.sp,
    lineHeight = 18.sp,
    fontWeight = FontWeight.Normal,
)

internal val LocalLumynoidColors = staticCompositionLocalOf { LumynoidColors.Light }

internal val LocalLumynoidDark = staticCompositionLocalOf { false }

/** Access to the design tokens that Material 3 has no role for, plus the mono "data" style. */
internal object LumynoidTheme {
    val colors: LumynoidColors
        @Composable
        @ReadOnlyComposable
        get() = LocalLumynoidColors.current

    /** Whether the dark tokens are in use. Read this rather than the system flag, so the user's theme choice wins. */
    val isDark: Boolean
        @Composable
        @ReadOnlyComposable
        get() = LocalLumynoidDark.current

    /** Geist Mono 13/18 regular, for paths, commands and other data. */
    val mono: TextStyle get() = LumynoidMonoStyle

    /** The Geist Mono family, for call sites that keep their own text style. */
    val monoFamily: FontFamily get() = GeistMono
}

/**
 * Fixed light and dark themes; wallpaper colours are never used. The mode comes from the activity's resolved
 * configuration, which carries the user's [ThemeMode] choice (System follows the phone).
 */
@Composable
internal fun LumynoidTheme(
    dark: Boolean = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES,
    content: @Composable () -> Unit,
) {
    val tokens = if (dark) LumynoidColors.Dark else LumynoidColors.Light
    CompositionLocalProvider(LocalLumynoidColors provides tokens, LocalLumynoidDark provides dark) {
        MaterialTheme(
            colorScheme = lumynoidColorScheme(dark),
            typography = lumynoidTypography,
            shapes = lumynoidShapes,
            content = content,
        )
    }
}
