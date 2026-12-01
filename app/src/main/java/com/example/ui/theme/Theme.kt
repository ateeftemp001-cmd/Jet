package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val SlashPadColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = MidnightSky,
    secondary = RingGold,
    onSecondary = MidnightSky,
    tertiary = JetCrimson,
    onTertiary = TextPrimary,
    background = MidnightSky,
    onBackground = TextPrimary,
    surface = CockpitSurface,
    onSurface = TextPrimary,
    surfaceVariant = CockpitElevated,
    onSurfaceVariant = TextSecondary,
    outline = OutlineSubtle
)

@Composable
fun SlashPadTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = SlashPadColorScheme,
        typography = Typography,
        content = content
    )
}
