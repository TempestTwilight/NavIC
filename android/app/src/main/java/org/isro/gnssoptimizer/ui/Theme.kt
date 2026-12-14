package org.isro.gnssoptimizer.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF121216)
val CardBg = Color(0xFF1E1E24)
val CardBorder = Color(0xFF2D2D38)
val CyanAccent = Color(0xFF00E5FF)
val GreenSignal = Color(0xFF00E676)
val YellowWarning = Color(0xFFFFEA00)
val RedAlert = Color(0xFFFF5252)
val TextPrimary = Color(0xFFF8FAFC)
val TextSecondary = Color(0xFF94A3B8)
val MutedBg = Color(0xFF1E2638)

private val DarkColorScheme = darkColorScheme(
    primary = CyanAccent,
    background = BgDark,
    surface = CardBg,
    onPrimary = Color.Black,
    onBackground = TextPrimary,
    onSurface = TextPrimary
)

@Composable
fun GnssOptimizerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
