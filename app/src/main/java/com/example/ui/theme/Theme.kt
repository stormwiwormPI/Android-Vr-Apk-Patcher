package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val CalmLightColorScheme = lightColorScheme(
    primary = CalmSlateBlue,
    onPrimary = PureWhiteSurface,
    primaryContainer = CalmSlateBlueContainer,
    onPrimaryContainer = OnCalmSlateBlueContainer,
    secondary = CalmTeal,
    onSecondary = PureWhiteSurface,
    secondaryContainer = CalmTealContainer,
    onSecondaryContainer = OnCalmTealContainer,
    tertiary = CalmSage,
    onTertiary = PureWhiteSurface,
    tertiaryContainer = CalmSageContainer,
    onTertiaryContainer = OnCalmSageContainer,
    error = CalmCrimson,
    errorContainer = CalmCrimsonContainer,
    onErrorContainer = OnCalmCrimsonContainer,
    background = AlabasterCanvas,
    onBackground = InkPrimary,
    surface = PureWhiteSurface,
    onSurface = InkPrimary,
    surfaceVariant = SoftMistSurface,
    onSurfaceVariant = InkSecondary,
    surfaceContainerHigh = SoftMistHigh,
    outline = CalmBorderLight,
    outlineVariant = CalmDividerLight,
)

private val CalmDarkColorScheme = darkColorScheme(
    primary = SoftSkyBlue,
    onPrimary = OnSoftSkyBlue,
    primaryContainer = SoftSkyBlueContainer,
    onPrimaryContainer = OnSoftSkyBlueContainer,
    secondary = SoftAmberDark,
    onSecondary = OnSoftSkyBlue,
    secondaryContainer = SoftAmberDarkContainer,
    onSecondaryContainer = OnSoftAmberDarkContainer,
    tertiary = SoftSageDark,
    onTertiary = OnSoftSkyBlue,
    tertiaryContainer = SoftSageDarkContainer,
    onTertiaryContainer = OnSoftSageDarkContainer,
    error = CalmCrimson,
    errorContainer = CalmCrimsonContainer,
    onErrorContainer = OnCalmCrimsonContainer,
    background = CharcoalCanvas,
    onBackground = SoftTextDark,
    surface = CharcoalSurface,
    onSurface = SoftTextDark,
    surfaceVariant = CharcoalSurfaceVariant,
    onSurfaceVariant = MutedTextDark,
    surfaceContainerHigh = CharcoalSurfaceHigh,
    outline = CalmBorderDark,
    outlineVariant = CalmDividerDark,
)

private val CalmShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun XrPatcherTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) CalmDarkColorScheme else CalmLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = XrTypography,
        shapes = CalmShapes,
        content = content,
    )
}
