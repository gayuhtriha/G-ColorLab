package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val OpticalDarkroomColorScheme = darkColorScheme(
    primary = RangefinderVermilion,
    onPrimary = Color.White,
    primaryContainer = VermilionSoftContainer,
    onPrimaryContainer = OpticalSilverPrimary,
    secondary = EngravedBrass,
    onSecondary = ObsidianBackground,
    secondaryContainer = BrassSoftContainer,
    onSecondaryContainer = EngravedBrass,
    tertiary = OpticalEmeraldCyan,
    onTertiary = ObsidianBackground,
    tertiaryContainer = CyanSoftContainer,
    onTertiaryContainer = OpticalEmeraldCyan,
    background = ObsidianBackground,
    onBackground = OpticalSilverPrimary,
    surface = AnodizedSurface,
    onSurface = OpticalSilverPrimary,
    surfaceVariant = MachinedCharcoal,
    onSurfaceVariant = MutedLensSilver,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = AnodizedSurface,
    surfaceContainer = MachinedCharcoal,
    surfaceContainerHigh = ElevatedTitanium,
    surfaceContainerHighest = HairlineBorder,
    outline = HairlineBorder,
    outlineVariant = SubtleScaleGray,
    error = ErrorCoral,
    onError = ObsidianBackground
)

val OpticalShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun GColorLabTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = OpticalDarkroomColorScheme,
        typography = Typography,
        shapes = OpticalShapes,
        content = content
    )
}
