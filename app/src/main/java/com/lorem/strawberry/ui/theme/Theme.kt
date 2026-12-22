package com.lorem.strawberry.ui.theme

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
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

@Composable
fun StrawberryTheme(
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
    }

    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
