package io.github.androidimdad.agypocket.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext

// The palette for Android 10 and 11, which have no wallpaper colours: blue-tinted neutrals
// around the app's blue, so the surface steps (container low to highest) stay soft but
// visible, in the same hue as the accents.
private val LightColors = lightColorScheme(
    primary = Color(0xFF3557C7),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE1FF),
    onPrimaryContainer = Color(0xFF00174B),
    secondary = Color(0xFF5A5D72),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDFE1F9),
    onSecondaryContainer = Color(0xFF171B2C),
    tertiary = Color(0xFF7A5263),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E6),
    onTertiaryContainer = Color(0xFF2F1120),
    background = Color(0xFFFAF9FF),
    onBackground = Color(0xFF1A1B21),
    surface = Color(0xFFFAF9FF),
    onSurface = Color(0xFF1A1B21),
    surfaceVariant = Color(0xFFE1E2EE),
    onSurfaceVariant = Color(0xFF45464F),
    outline = Color(0xFF767680),
    outlineVariant = Color(0xFFC6C6D0),
    inverseSurface = Color(0xFF2F3036),
    inverseOnSurface = Color(0xFFF1F0F7),
    inversePrimary = Color(0xFFB5C4FF),
    surfaceDim = Color(0xFFDAD9E0),
    surfaceBright = Color(0xFFFAF9FF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F3FA),
    surfaceContainer = Color(0xFFEEEDF4),
    surfaceContainerHigh = Color(0xFFE8E7EF),
    surfaceContainerHighest = Color(0xFFE2E1E9),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB5C4FF),
    onPrimary = Color(0xFF002A78),
    primaryContainer = Color(0xFF173DAC),
    onPrimaryContainer = Color(0xFFDCE1FF),
    secondary = Color(0xFFC2C5DD),
    onSecondary = Color(0xFF2C2F42),
    secondaryContainer = Color(0xFF424659),
    onSecondaryContainer = Color(0xFFDFE1F9),
    tertiary = Color(0xFFE9B9CB),
    onTertiary = Color(0xFF472634),
    tertiaryContainer = Color(0xFF603B4B),
    onTertiaryContainer = Color(0xFFFFD8E6),
    background = Color(0xFF121318),
    onBackground = Color(0xFFE3E1E9),
    surface = Color(0xFF121318),
    onSurface = Color(0xFFE3E1E9),
    surfaceVariant = Color(0xFF45464F),
    onSurfaceVariant = Color(0xFFC6C6D0),
    outline = Color(0xFF90909A),
    outlineVariant = Color(0xFF45464F),
    inverseSurface = Color(0xFFE3E1E9),
    inverseOnSurface = Color(0xFF2F3036),
    inversePrimary = Color(0xFF3557C7),
    surfaceDim = Color(0xFF121318),
    surfaceBright = Color(0xFF38393F),
    surfaceContainerLowest = Color(0xFF0D0E13),
    surfaceContainerLow = Color(0xFF1A1B21),
    surfaceContainer = Color(0xFF1E1F25),
    surfaceContainerHigh = Color(0xFF292A2F),
    surfaceContainerHighest = Color(0xFF34343A),
)

/** Material 3 theme; uses the wallpaper colours on Android 12+. */
@Composable
fun AgyPocketTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (dark) DarkColors else LightColors
    }
    MaterialTheme(colorScheme = colors, content = content)
}

/** Whether this is a dark scheme: its surface is dark. */
val ColorScheme.isDark: Boolean get() = surface.luminance() < 0.5f

/**
 * Status colours Material 3 has no role for: amber for "waiting for you" and green for
 * "done" or "ready". Fixed hues, picked for contrast on the light and the dark surfaces.
 */
@Immutable
data class StatusColors(val waiting: Color, val done: Color)

private val LightStatus = StatusColors(waiting = Color(0xFFB26A00), done = Color(0xFF2E7D32))
private val DarkStatus = StatusColors(waiting = Color(0xFFFFC046), done = Color(0xFF81C995))

@Composable
@ReadOnlyComposable
fun statusColors(): StatusColors = if (MaterialTheme.colorScheme.isDark) DarkStatus else LightStatus
