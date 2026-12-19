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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF006B58),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA6F2DC),
    onPrimaryContainer = Color(0xFF002019),
    secondary = Color(0xFF46635B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFC8E8DE),
    onSecondaryContainer = Color(0xFF052019),
    tertiary = Color(0xFF3E5F8A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD6E4FF),
    onTertiaryContainer = Color(0xFF001C3A),
    background = Color(0xFFF5F8F7),
    onBackground = Color(0xFF161D1B),
    surface = Color(0xFFF5F8F7),
    onSurface = Color(0xFF161D1B),
    surfaceVariant = Color(0xFFDBE5E1),
    onSurfaceVariant = Color(0xFF414B48),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEFF4F2),
    surfaceContainer = Color(0xFFE9EFED),
    surfaceContainerHigh = Color(0xFFE3EAE7),
    surfaceContainerHighest = Color(0xFFDDE5E1),
    outline = Color(0xFF717B77),
    outlineVariant = Color(0xFFC0CAC6),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7ADBC1),
    onPrimary = Color(0xFF00382D),
    primaryContainer = Color(0xFF005142),
    onPrimaryContainer = Color(0xFFA6F2DC),
    secondary = Color(0xFFB0CCC3),
    onSecondary = Color(0xFF1C352E),
    secondaryContainer = Color(0xFF324B44),
    onSecondaryContainer = Color(0xFFC8E8DE),
    tertiary = Color(0xFFA7C8F8),
    onTertiary = Color(0xFF083059),
    tertiaryContainer = Color(0xFF244771),
    onTertiaryContainer = Color(0xFFD6E4FF),
    background = Color(0xFF0E1211),
    onBackground = Color(0xFFE0E5E3),
    surface = Color(0xFF0E1211),
    onSurface = Color(0xFFE0E5E3),
    surfaceVariant = Color(0xFF3F4945),
    onSurfaceVariant = Color(0xFFBFC9C5),
    surfaceContainerLowest = Color(0xFF090D0C),
    surfaceContainerLow = Color(0xFF151B19),
    surfaceContainer = Color(0xFF19201E),
    surfaceContainerHigh = Color(0xFF222B28),
    surfaceContainerHighest = Color(0xFF2C3633),
    outline = Color(0xFF89938F),
    outlineVariant = Color(0xFF3F4945),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

@Immutable
data class AirBridgeSemanticColors(
    val lanContainer: Color,
    val lanContent: Color,
    val relayContainer: Color,
    val relayContent: Color,
    val bluetoothContainer: Color,
    val bluetoothContent: Color,
    val successContainer: Color,
    val successContent: Color,
    val warningContainer: Color,
    val warningContent: Color
)

private val LightSemanticColors = AirBridgeSemanticColors(
    lanContainer = Color(0xFFD4F4E7),
    lanContent = Color(0xFF005142),
    relayContainer = Color(0xFFE8E2FF),
    relayContent = Color(0xFF4527A0),
    bluetoothContainer = Color(0xFFDCEBFF),
    bluetoothContent = Color(0xFF0B4F9C),
    successContainer = Color(0xFFD7F3DF),
    successContent = Color(0xFF146C2E),
    warningContainer = Color(0xFFFFEDC2),
    warningContent = Color(0xFF8A5000)
)

private val DarkSemanticColors = AirBridgeSemanticColors(
    lanContainer = Color(0xFF0B4639),
    lanContent = Color(0xFF9DF2D7),
    relayContainer = Color(0xFF33235F),
    relayContent = Color(0xFFD5C7FF),
    bluetoothContainer = Color(0xFF12365E),
    bluetoothContent = Color(0xFFA9D0FF),
    successContainer = Color(0xFF124222),
    successContent = Color(0xFF8EE2A2),
    warningContainer = Color(0xFF4F3400),
    warningContent = Color(0xFFFFD07B)
)

val LocalAirBridgeColors = staticCompositionLocalOf { LightSemanticColors }

object AirBridgeTheme {
    val colors: AirBridgeSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAirBridgeColors.current
}

private val AirBridgeTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 28.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.25).sp
    ),
    headlineSmall = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.2.sp
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp
    )
)

private val AirBridgeShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun AirBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColors else LightColors
    val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors
    CompositionLocalProvider(LocalAirBridgeColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AirBridgeTypography,
            shapes = AirBridgeShapes,
            content = content
        )
    }
}
