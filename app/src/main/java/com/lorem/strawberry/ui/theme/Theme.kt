package com.lorem.strawberry.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// Signature Strawberry coral accent
private val StrawberryCoral = Color(0xFFFF6B63)
private val StrawberryCoralSoft = Color(0xFFFF8A80)
private val StrawberryRed = Color(0xFFE53935)
private val StrawberryDark = Color(0xFFAB000D)
private val StrawberryPink = Color(0xFFFFCDD2)

// OLED Pitch-Black dark palette (Claude / ChatGPT / Gemini aesthetic)
private val OledBlack = Color(0xFF000000)
private val OledSurfaceLow = Color(0xFF0E0E11)
private val OledSurfaceContainer = Color(0xFF17171B)
private val OledSurfaceHigh = Color(0xFF212126)
private val OledOutline = Color(0xFF2E2E35)
private val OledTextPrimary = Color(0xFFF3F3F5)
private val OledTextMuted = Color(0xFF9B9BA5)

private val DarkColorScheme = darkColorScheme(
    primary = StrawberryCoral,
    onPrimary = Color(0xFF140505),
    primaryContainer = Color(0xFF3A1617),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = StrawberryCoralSoft,
    onSecondary = Color.Black,
    secondaryContainer = OledSurfaceHigh,
    onSecondaryContainer = OledTextPrimary,
    tertiary = Color(0xFF81C784),
    background = OledBlack,
    onBackground = OledTextPrimary,
    surface = OledBlack,
    onSurface = OledTextPrimary,
    surfaceVariant = OledSurfaceContainer,
    onSurfaceVariant = OledTextMuted,
    surfaceContainerLowest = OledBlack,
    surfaceContainerLow = OledSurfaceLow,
    surfaceContainer = OledSurfaceContainer,
    surfaceContainerHigh = OledSurfaceHigh,
    outline = OledOutline,
    outlineVariant = Color(0xFF25252B),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF471614),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val LightColorScheme = lightColorScheme(
    primary = StrawberryRed,
    onPrimary = Color.White,
    primaryContainer = StrawberryPink,
    onPrimaryContainer = StrawberryDark,
    secondary = StrawberryCoral,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF2F2F5),
    onSecondaryContainer = Color(0xFF1C1C20),
    tertiary = Color(0xFF2E7D32),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF111114),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111114),
    surfaceVariant = Color(0xFFF3F3F6),
    onSurfaceVariant = Color(0xFF5F5F69),
    surfaceContainer = Color(0xFFF5F5F8),
    surfaceContainerHigh = Color(0xFFEBEBF0),
    outlineVariant = Color(0xFFE0E0E6),
    error = Color(0xFFBA1A1A)
)

@Composable
fun StrawberryTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
