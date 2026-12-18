package dev.airbridge.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0B6E4F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFA6F2D2),
    onPrimaryContainer = Color(0xFF002117),
    secondary = Color(0xFF4B6358),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDE8DA),
    onSecondaryContainer = Color(0xFF072017),
    tertiary = Color(0xFF3D6373),
    onTertiary = Color.White,
    surface = Color(0xFFF7FBF7),
    onSurface = Color(0xFF191C1A),
    surfaceVariant = Color(0xFFDCE5DE),
    onSurfaceVariant = Color(0xFF404944),
    outline = Color(0xFF707973),
    error = Color(0xFFBA1A1A)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8BD6B7),
    onPrimary = Color(0xFF003825),
    primaryContainer = Color(0xFF005137),
    onPrimaryContainer = Color(0xFFA6F2D2),
    secondary = Color(0xFFB1CCBF),
    onSecondary = Color(0xFF1D352B),
    secondaryContainer = Color(0xFF344C41),
    onSecondaryContainer = Color(0xFFCDE8DA),
    tertiary = Color(0xFFA5CCDF),
    onTertiary = Color(0xFF073543),
    surface = Color(0xFF111412),
    onSurface = Color(0xFFE1E3DF),
    surfaceVariant = Color(0xFF404944),
    onSurfaceVariant = Color(0xFFC0C9C2),
    outline = Color(0xFF8A938D),
    error = Color(0xFFFFB4AB)
)

@Composable
fun AirBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content
    )
}
