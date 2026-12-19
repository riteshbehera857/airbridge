package dev.airbridge.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.airbridge.app.R

// Palette: near-black and warm off-white neutrals carry the whole UI. `primary` is ink (the
// text color), so buttons, switches and selection stay monochrome. The only hue is `live`, a
// mint from the launcher icon's green, reserved for things that are happening right now.

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF4F4F2),
    onPrimary = Color(0xFF0A0A0B),
    primaryContainer = Color(0xFF222226),
    onPrimaryContainer = Color(0xFFF4F4F2),
    inversePrimary = Color(0xFF111113),
    secondary = Color(0xFFA3A3A8),
    onSecondary = Color(0xFF0A0A0B),
    secondaryContainer = Color(0xFF222226),
    onSecondaryContainer = Color(0xFFF4F4F2),
    tertiary = Color(0xFF8EE6B8),
    onTertiary = Color(0xFF00210F),
    tertiaryContainer = Color(0xFF16291F),
    onTertiaryContainer = Color(0xFFB4F2D1),
    background = Color(0xFF0A0A0B),
    onBackground = Color(0xFFF4F4F2),
    surface = Color(0xFF0A0A0B),
    onSurface = Color(0xFFF4F4F2),
    surfaceVariant = Color(0xFF222226),
    onSurfaceVariant = Color(0xFFA3A3A8),
    surfaceTint = Color(0xFF0A0A0B),
    inverseSurface = Color(0xFFF4F4F2),
    inverseOnSurface = Color(0xFF0A0A0B),
    surfaceBright = Color(0xFF2C2C31),
    surfaceDim = Color(0xFF0A0A0B),
    surfaceContainerLowest = Color(0xFF050506),
    surfaceContainerLow = Color(0xFF141416),
    surfaceContainer = Color(0xFF1A1A1D),
    surfaceContainerHigh = Color(0xFF222226),
    surfaceContainerHighest = Color(0xFF2C2C31),
    outline = Color(0xFF6B6B71),
    outlineVariant = Color(0xFF26262A),
    scrim = Color(0xFF000000),
    error = Color(0xFFFF8F86),
    onError = Color(0xFF3B0B07),
    errorContainer = Color(0xFF3A1613),
    onErrorContainer = Color(0xFFFFDAD5)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF111113),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE8E8E5),
    onPrimaryContainer = Color(0xFF111113),
    inversePrimary = Color(0xFFF4F4F2),
    secondary = Color(0xFF5E5E64),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8E8E5),
    onSecondaryContainer = Color(0xFF111113),
    tertiary = Color(0xFF0A7A50),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD5F2E3),
    onTertiaryContainer = Color(0xFF00391F),
    background = Color(0xFFF4F4F1),
    onBackground = Color(0xFF111113),
    surface = Color(0xFFF4F4F1),
    onSurface = Color(0xFF111113),
    surfaceVariant = Color(0xFFE8E8E5),
    onSurfaceVariant = Color(0xFF5E5E64),
    surfaceTint = Color(0xFFF4F4F1),
    inverseSurface = Color(0xFF1A1A1D),
    inverseOnSurface = Color(0xFFF4F4F2),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE0E0DC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEEEEEB),
    surfaceContainerHigh = Color(0xFFE8E8E5),
    surfaceContainerHighest = Color(0xFFE0E0DC),
    outline = Color(0xFF8A8A90),
    outlineVariant = Color(0xFFE6E6E2),
    scrim = Color(0xFF000000),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBE3E0),
    onErrorContainer = Color(0xFF5C0F0A)
)

@Immutable
data class AirBridgeColors(
    /** The connected-Mac dot and status, and progress of a transfer in flight. Nothing else. */
    val live: Color
)

private val DarkAirBridgeColors = AirBridgeColors(live = Color(0xFF8EE6B8))

private val LightAirBridgeColors = AirBridgeColors(live = Color(0xFF0A7A50))

val LocalAirBridgeColors = staticCompositionLocalOf { DarkAirBridgeColors }

object AirBridgeTheme {
    val colors: AirBridgeColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAirBridgeColors.current
}

// Manrope (SIL OFL 1.1, see assets/licenses/Manrope-OFL.txt): a geometric grotesque with
// tabular figures, so battery, sizes and speeds line up, and it stays crisp at display sizes.
private val Manrope = FontFamily(
    Font(R.font.manrope_regular, FontWeight.Normal),
    Font(R.font.manrope_medium, FontWeight.Medium),
    Font(R.font.manrope_semibold, FontWeight.SemiBold)
)

private fun manrope(
    size: Int,
    lineHeight: Int,
    weight: FontWeight,
    tracking: Double
) = TextStyle(
    fontFamily = Manrope,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    fontWeight = weight,
    letterSpacing = tracking.sp
)

// Large sizes use Medium with tight tracking; weight only climbs as size drops, so hierarchy
// comes from scale and color rather than from bold everywhere.
private val AirBridgeTypography = Typography(
    displayLarge = manrope(48, 54, FontWeight.Medium, -1.2),
    displayMedium = manrope(40, 46, FontWeight.Medium, -1.0),
    displaySmall = manrope(28, 34, FontWeight.Medium, -0.6),
    headlineLarge = manrope(28, 34, FontWeight.SemiBold, -0.5),
    headlineMedium = manrope(26, 32, FontWeight.SemiBold, -0.4),
    headlineSmall = manrope(24, 30, FontWeight.SemiBold, -0.4),
    titleLarge = manrope(20, 26, FontWeight.SemiBold, -0.2),
    titleMedium = manrope(16, 22, FontWeight.SemiBold, -0.1),
    titleSmall = manrope(15, 20, FontWeight.Medium, 0.0),
    bodyLarge = manrope(16, 24, FontWeight.Normal, 0.0),
    bodyMedium = manrope(14, 20, FontWeight.Normal, 0.05),
    bodySmall = manrope(13, 18, FontWeight.Normal, 0.05),
    labelLarge = manrope(14, 20, FontWeight.SemiBold, 0.05),
    labelMedium = manrope(13, 18, FontWeight.Medium, 0.05),
    labelSmall = manrope(11, 16, FontWeight.Medium, 0.2)
)

// Radius steps by role: 8 chips, 12 code blocks, 16 buttons and fields, 20 groups, 28 sheets.
// Pills are kept for small inline row actions only.
private val AirBridgeShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun AirBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColors else LightColors
    val airBridgeColors = if (darkTheme) DarkAirBridgeColors else LightAirBridgeColors
    CompositionLocalProvider(LocalAirBridgeColors provides airBridgeColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AirBridgeTypography,
            shapes = AirBridgeShapes,
            content = content
        )
    }
}
