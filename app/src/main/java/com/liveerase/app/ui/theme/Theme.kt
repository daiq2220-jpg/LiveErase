package com.liveerase.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0E1015)
val SurfaceDark = Color(0xFF161B24)
val SurfaceElevated = Color(0xFF1E2532)
val AccentCyan = Color(0xFF38BDF8)
val AccentIndigo = Color(0xFF818CF8)
val LiveEmerald = Color(0xFF10B981)
val MaskOverlayRed = Color(0x88F43F5E)
val MaskStrokeRed = Color(0xFFF43F5E)
val TextPrimary = Color(0xFFF8FAFC)
val TextSecondary = Color(0xFF94A3B8)

private val DarkColors = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF082F49),
    secondary = AccentIndigo,
    onSecondary = Color.White,
    tertiary = LiveEmerald,
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary
)

@Composable
fun LiveEraseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}
