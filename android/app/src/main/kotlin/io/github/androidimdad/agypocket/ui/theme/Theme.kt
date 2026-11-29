package io.github.androidimdad.agypocket.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF3557C7),
    secondary = Color(0xFF5A5D72),
    tertiary = Color(0xFF7A5263),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB5C4FF),
    secondary = Color(0xFFC2C5DD),
    tertiary = Color(0xFFE9B9CB),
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
