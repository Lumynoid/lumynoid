package dev.lusalhi.lumynoid.app

import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

@Composable
internal fun WelcomeScreen(onStart: () -> Unit) {
    WelcomeSystemBars()
    LumynoidTheme(dark = true) {
        val colors = LumynoidTheme.colors
        Box(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing), Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 460.dp).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        Modifier.padding(top = 18.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(painterResource(R.drawable.lumynoid_mark), null, Modifier.size(20.dp, 27.dp))
                        Text(
                            stringResource(R.string.app_name), color = colors.text,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 21.sp, lineHeight = 28.sp, letterSpacing = (-0.9).sp,
                            ),
                        )
                    }
                    OrbitalPlayground()
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 26.dp)) {
                        val scale = (maxWidth / 300.dp).coerceAtMost(1f)
                        Column {
                            Text(
                                buildAnnotatedString {
                                    append(stringResource(R.string.onboarding_welcome_headline))
                                    append('\n')
                                    withStyle(SpanStyle(color = colors.signal)) {
                                        append(stringResource(R.string.onboarding_welcome_accent))
                                    }
                                },
                                modifier = Modifier.semantics { heading() },
                                color = colors.text,
                                style = MaterialTheme.typography.headlineLarge.copy(
                                    fontSize = 44.sp * scale, lineHeight = 47.sp * scale, letterSpacing = (-2.3).sp * scale,
                                ),
                            )
                            Spacer(Modifier.height(20.dp))
                            Text(
                                stringResource(R.string.onboarding_welcome_body), color = colors.text2,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = 17.sp, lineHeight = 25.sp, letterSpacing = (-0.22).sp,
                                ),
                            )
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp)) {
                    OnboardingButton(stringResource(R.string.onboarding_welcome_action), onStart)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        stringResource(R.string.onboarding_welcome_caption), Modifier.fillMaxWidth(),
                        color = colors.text2, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** Only the opening scene is always dark. Restore the activity's appearance when the scene leaves. */
@Composable
@Suppress("DEPRECATION") // Before Android 15 the window paints the bars instead of the edge-to-edge content.
private fun WelcomeSystemBars() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val lightStatus = bars.isAppearanceLightStatusBars
        val lightNavigation = bars.isAppearanceLightNavigationBars
        val statusColor = window.statusBarColor
        val navigationColor = window.navigationBarColor
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = LumynoidColors.Dark.bg.toArgb()
            window.navigationBarColor = LumynoidColors.Dark.bg.toArgb()
        }
        onDispose {
            bars.isAppearanceLightStatusBars = lightStatus
            bars.isAppearanceLightNavigationBars = lightNavigation
            if (Build.VERSION.SDK_INT < 35) {
                window.statusBarColor = statusColor
                window.navigationBarColor = navigationColor
            }
        }
    }
}

/** Everything shares one coordinate system, so the bottom of the plume always meets the horizon. */
@Composable
private fun OrbitalPlayground() {
    val colors = LumynoidColors.Dark
    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(390f / 362f).clipToBounds().orbitSky()) {
        val unit = maxWidth / 390f
        LivingFlame(Modifier.offset(unit * 15, unit * 2).size(unit * 360, unit * 280))
        @Composable
        fun tool(@DrawableRes icon: Int, x: Int, y: Int, diameter: Int) {
            Box(
                Modifier.offset(unit * x, unit * y).size(unit * diameter)
                    .background(colors.fill, CircleShape).border(1.dp, colors.borderStrong, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                LucideIcon(icon, contentDescription = null, size = unit * 20, tint = colors.text)
            }
        }
        tool(R.drawable.ic_lucide_code_xml, 40, 111, 48)
        tool(R.drawable.ic_lucide_globe, 308, 40, 44)
        tool(R.drawable.ic_lucide_clock, 302, 198, 40)
    }
}

private fun Modifier.orbitSky() = drawWithCache {
    val colors = LumynoidColors.Dark
    val pink = colors.signal
    fun path(data: String) = PathParser().parsePathString(data).toPath()
    val stars = path("M272 82h8m-4-4v8M83 76h6m-3-3v6M38 209h8m-4-4v8M329 183h6m-3-3v6")
    val horizon = "M-20 305Q195 209 410 305"
    val arc = path(horizon)
    val planet = path("$horizon V362H-20Z")
    val grid = path(
        "M-20 318Q195 210 410 318 M-20 336Q195 213 410 336 M-20 362Q195 218 410 362 " +
            "M195 257V320 M168 258Q134 277 130 321 M222 258Q256 277 260 321 " +
            "M142 260Q78 277 62 326 M248 260Q312 277 328 326 M112 264Q32 289 0 331 M278 264Q358 289 390 331",
    )
    val dotted = Stroke(1.6f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(1f, 7f)))
    val fade = Brush.verticalGradient(listOf(colors.bg.copy(alpha = 0f), colors.bg), startY = 266f, endY = 314f)
    val center = Offset(195f, 152f)
    onDrawBehind {
        scale(size.width / 390f, pivot = Offset.Zero) {
            drawCircle(pink, 146f, center, alpha = 0.023f)
            drawCircle(pink, 118f, center, alpha = 0.036f)
            drawCircle(pink, 93f, center, alpha = 0.05f)
            drawCircle(pink, 153f, center, alpha = 0.4f, style = dotted)
            rotate(-22f, Offset(196f, 146f)) {
                drawOval(pink, Offset(-22f, 70f), Size(436f, 152f), alpha = 0.51f, style = Stroke(1f))
                drawOval(pink, Offset(-22f, 56f), Size(436f, 184f), alpha = 0.21f, style = Stroke(0.75f))
            }
            drawCircle(pink, 3f, Offset(18f, 264f))
            drawCircle(pink, 3f, Offset(294f, 38f))
            drawCircle(pink, 2f, Offset(105f, 228f))
            drawPath(stars, colors.text, alpha = 0.85f, style = Stroke(1.4f, cap = StrokeCap.Round))
            drawPoints(StarLocations, androidx.compose.ui.graphics.PointMode.Points, colors.text, 2.5f, StrokeCap.Round, alpha = 0.7f)
            drawPath(planet, colors.bg)
            drawPath(arc, pink, alpha = 0.045f, style = Stroke(12f))
            drawPath(arc, pink, alpha = 0.12f, style = Stroke(5f))
            drawPath(arc, pink, alpha = 0.94f, style = Stroke(1.3f))
            drawPath(grid, pink, alpha = 0.28f, style = Stroke(0.9f))
            drawRect(fade, Offset(0f, 266f), Size(390f, 96f))
        }
    }
}

private val StarLocations = listOf(
    Offset(28f, 64f), Offset(79f, 38f), Offset(242f, 53f), Offset(292f, 123f), Offset(350f, 146f),
    Offset(100f, 192f), Offset(60f, 250f), Offset(363f, 257f), Offset(225f, 209f), Offset(109f, 91f),
)
