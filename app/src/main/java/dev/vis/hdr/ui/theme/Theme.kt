package dev.vis.hdr.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import dev.vis.hdr.data.Accent
import dev.vis.hdr.data.Settings
import dev.vis.hdr.data.ThemeMode

/** True-black variant for OLED panels. */
private fun ColorScheme.toOled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF121212),
    surfaceContainerHigh = Color(0xFF1C1C1C),
    surfaceContainerHighest = Color(0xFF262626),
    surfaceVariant = Color(0xFF1E1E1E),
    surfaceDim = Color.Black,
    surfaceBright = Color(0xFF2A2A2A),
)

/** The "HDR" gradient used for the hero art, the icon and the convert button glow. */
val HdrGradient = Brush.linearGradient(listOf(Color(0xFFFFD23F), Color(0xFFFF7A2F), Color(0xFFFF3D7F), Color(0xFF8A4DFF)))
val HdrColors = listOf(Color(0xFFFFD23F), Color(0xFFFF7A2F), Color(0xFFFF3D7F), Color(0xFF8A4DFF))

@Composable
fun HdrTheme(settings: Settings, content: @Composable () -> Unit) {
    val dark = when (settings.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    val base = when {
        settings.accent == Accent.WALLPAPER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        else -> SchemeGen.scheme(settings.accent.seed.toInt(), dark)
    }
    val scheme = if (dark && settings.oled) base.toOled() else base

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            (view.context as? Activity)?.window?.let { w ->
                val c = WindowCompat.getInsetsController(w, view)
                c.isAppearanceLightStatusBars = !dark
                c.isAppearanceLightNavigationBars = !dark
            }
        }
    }

    MaterialExpressiveTheme(
        colorScheme = scheme,
        typography = AppType.typography,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
