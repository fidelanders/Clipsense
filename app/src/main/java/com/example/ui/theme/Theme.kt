package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val ClipSenseDarkColorScheme = darkColorScheme(
    primary = CyanGlow,
    onPrimary = Color(0xFF041E2B),
    primaryContainer = CyanContainerDark,
    onPrimaryContainer = Color(0xFFC5EBFF),
    secondary = AmberWave,
    onSecondary = Color(0xFF2B1203),
    secondaryContainer = AmberContainerDark,
    onSecondaryContainer = Color(0xFFFFDFC7),
    tertiary = VioletSense,
    onTertiary = Color(0xFF1F1240),
    tertiaryContainer = VioletContainerDark,
    onTertiaryContainer = Color(0xFFE5DCFF),
    background = MidnightBg,
    onBackground = TextOnDark,
    surface = MidnightSurface,
    onSurface = TextOnDark,
    surfaceVariant = MidnightSurfaceVariant,
    onSurfaceVariant = TextMutedOnDark,
    outline = MidnightOutline,
    error = ErrorRose,
    onError = Color(0xFF3B0812)
)

private val ClipSenseLightColorScheme = lightColorScheme(
    primary = CyanDeep,
    onPrimary = Color.White,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = Color(0xFF07314A),
    secondary = AmberDeep,
    onSecondary = Color.White,
    secondaryContainer = AmberContainerLight,
    onSecondaryContainer = Color(0xFF4A1D05),
    tertiary = VioletDeep,
    onTertiary = Color.White,
    tertiaryContainer = VioletContainerLight,
    onTertiaryContainer = Color(0xFF2E1065),
    background = PaperBg,
    onBackground = TextOnLight,
    surface = PaperSurface,
    onSurface = TextOnLight,
    surfaceVariant = PaperSurfaceVariant,
    onSurfaceVariant = TextMutedOnLight,
    outline = PaperOutline,
    error = ErrorRoseDark,
    onError = Color.White
)

private val ClipSenseShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(30.dp)
)

@Composable
fun ClipSenseTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) ClipSenseDarkColorScheme else ClipSenseLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = AppTypography,
        shapes = ClipSenseShapes,
        content = content
    )
}
