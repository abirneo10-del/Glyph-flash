package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val BeatFlashDarkColorScheme = darkColorScheme(
    primary = ElectricAmber,
    onPrimary = ObsidianBg,
    primaryContainer = ElectricAmberContainer,
    onPrimaryContainer = ElectricAmberBright,
    secondary = BassCyan,
    onSecondary = ObsidianBg,
    secondaryContainer = BassCyanContainer,
    onSecondaryContainer = BassCyan,
    tertiary = PulseCoral,
    onTertiary = ObsidianBg,
    tertiaryContainer = PulseCoralContainer,
    onTertiaryContainer = PulseCoral,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = SlateOutline,
    outlineVariant = SlateOutline,
)

@Composable
fun BeatFlashTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = BeatFlashDarkColorScheme,
        typography = BeatFlashTypography,
        content = content,
    )
}
