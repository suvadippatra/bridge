package com.omni.bridge.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

enum class AppThemeMode(val label: String) {
    AUTO("Auto"),
    DAY("Light"),
    NIGHT("AMOLED Dark")
}

enum class MaterialThemePalette(
    val label: String,
    val seedColor: Color
) {
    COBALT_BRIDGE("Cobalt", Color(0xFF006493)),
    EMERALD("Emerald", Color(0xFF006B5E)),
    INDIGO("Indigo", Color(0xFF4355B9)),
    WARM_COPPER("Copper", Color(0xFF8B4A2B)),
    MONOCHROME("Mono", Color(0xFF454E57))
}

private val CobaltDarkColorScheme = darkColorScheme(
    primary = CyanPrimaryDark,
    onPrimary = OnCyanPrimaryDark,
    primaryContainer = CyanContainerDark,
    onPrimaryContainer = OnCyanContainerDark,
    secondary = SlateSecondaryDark,
    onSecondary = OnSlateSecondaryDark,
    secondaryContainer = SlateContainerDark,
    onSecondaryContainer = OnSlateContainerDark,
    tertiary = MintTertiaryDark,
    onTertiary = OnMintTertiaryDark,
    tertiaryContainer = MintContainerDark,
    onTertiaryContainer = OnMintContainerDark,
    background = SurfaceDark,
    onBackground = OnSurfaceDark,
    surface = SurfaceDark,
    onSurface = OnSurfaceDark,
    surfaceVariant = SurfaceContainerHighDark,
    onSurfaceVariant = OnSurfaceVariantDark,
    surfaceContainerLowest = SurfaceDark,
    surfaceContainerLow = SurfaceContainerLowDark,
    surfaceContainer = SurfaceContainerDark,
    surfaceContainerHigh = SurfaceContainerHighDark,
    surfaceContainerHighest = SurfaceContainerHighestDark,
    outline = OutlineDark,
    outlineVariant = OutlineVariantDark
)

private val CobaltLightColorScheme = lightColorScheme(
    primary = CyanPrimaryLight,
    onPrimary = OnCyanPrimaryLight,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = OnCyanContainerLight,
    secondary = SlateSecondaryLight,
    onSecondary = OnSlateSecondaryLight,
    secondaryContainer = SlateContainerLight,
    onSecondaryContainer = OnSlateContainerLight,
    tertiary = MintTertiaryLight,
    onTertiary = OnMintTertiaryLight,
    tertiaryContainer = MintContainerLight,
    onTertiaryContainer = OnMintContainerLight,
    background = SurfaceLight,
    onBackground = OnSurfaceLight,
    surface = SurfaceLight,
    onSurface = OnSurfaceLight,
    surfaceVariant = SurfaceContainerHighLight,
    onSurfaceVariant = OnSurfaceVariantLight,
    surfaceContainerLowest = SurfaceLight,
    surfaceContainerLow = SurfaceContainerLowLight,
    surfaceContainer = SurfaceContainerLight,
    surfaceContainerHigh = SurfaceContainerHighLight,
    surfaceContainerHighest = SurfaceContainerHighestLight,
    outline = OutlineLight,
    outlineVariant = OutlineVariantLight
)

private val EmeraldDarkColorScheme = CobaltDarkColorScheme.copy(
    primary = EmeraldPrimaryDark,
    onPrimary = OnEmeraldPrimaryDark,
    primaryContainer = EmeraldContainerDark,
    onPrimaryContainer = OnEmeraldContainerDark,
    secondary = EmeraldSecondaryDark,
    onSecondary = OnEmeraldSecondaryDark,
    secondaryContainer = EmeraldSecondaryContainerDark,
    onSecondaryContainer = OnEmeraldSecondaryContainerDark,
    tertiary = EmeraldTertiaryDark,
    onTertiary = OnEmeraldTertiaryDark,
    tertiaryContainer = EmeraldTertiaryContainerDark,
    onTertiaryContainer = OnEmeraldTertiaryContainerDark
)

private val EmeraldLightColorScheme = CobaltLightColorScheme.copy(
    primary = EmeraldPrimaryLight,
    onPrimary = OnEmeraldPrimaryLight,
    primaryContainer = EmeraldContainerLight,
    onPrimaryContainer = OnEmeraldContainerLight,
    secondary = EmeraldSecondaryLight,
    secondaryContainer = EmeraldSecondaryContainerLight,
    onSecondaryContainer = OnEmeraldSecondaryContainerLight,
    tertiary = EmeraldTertiaryLight,
    tertiaryContainer = EmeraldTertiaryContainerLight,
    onTertiaryContainer = OnEmeraldTertiaryContainerLight
)

private val IndigoDarkColorScheme = CobaltDarkColorScheme.copy(
    primary = IndigoPrimaryDark,
    onPrimary = OnIndigoPrimaryDark,
    primaryContainer = IndigoContainerDark,
    onPrimaryContainer = OnIndigoContainerDark,
    secondary = IndigoSecondaryDark,
    onSecondary = OnIndigoSecondaryDark,
    secondaryContainer = IndigoSecondaryContainerDark,
    onSecondaryContainer = OnIndigoSecondaryContainerDark,
    tertiary = IndigoTertiaryDark,
    onTertiary = OnIndigoTertiaryDark,
    tertiaryContainer = IndigoTertiaryContainerDark,
    onTertiaryContainer = OnIndigoTertiaryContainerDark
)

private val IndigoLightColorScheme = CobaltLightColorScheme.copy(
    primary = IndigoPrimaryLight,
    onPrimary = OnIndigoPrimaryLight,
    primaryContainer = IndigoContainerLight,
    onPrimaryContainer = OnIndigoContainerLight,
    secondary = IndigoSecondaryLight,
    secondaryContainer = IndigoSecondaryContainerLight,
    onSecondaryContainer = OnIndigoSecondaryContainerLight,
    tertiary = IndigoTertiaryLight,
    tertiaryContainer = IndigoTertiaryContainerLight,
    onTertiaryContainer = OnIndigoTertiaryContainerLight
)

private val CopperDarkColorScheme = CobaltDarkColorScheme.copy(
    primary = CopperPrimaryDark,
    onPrimary = OnCopperPrimaryDark,
    primaryContainer = CopperContainerDark,
    onPrimaryContainer = OnCopperContainerDark,
    secondary = CopperSecondaryDark,
    onSecondary = OnCopperSecondaryDark,
    secondaryContainer = CopperSecondaryContainerDark,
    onSecondaryContainer = OnCopperSecondaryContainerDark,
    tertiary = CopperTertiaryDark,
    onTertiary = OnCopperTertiaryDark,
    tertiaryContainer = CopperTertiaryContainerDark,
    onTertiaryContainer = OnCopperTertiaryContainerDark
)

private val CopperLightColorScheme = CobaltLightColorScheme.copy(
    primary = CopperPrimaryLight,
    onPrimary = OnCopperPrimaryLight,
    primaryContainer = CopperContainerLight,
    onPrimaryContainer = OnCopperContainerLight,
    secondary = CopperSecondaryLight,
    secondaryContainer = CopperSecondaryContainerLight,
    onSecondaryContainer = OnCopperSecondaryContainerLight,
    tertiary = CopperTertiaryLight,
    tertiaryContainer = CopperTertiaryContainerLight,
    onTertiaryContainer = OnCopperTertiaryContainerLight
)

private val MonoDarkColorScheme = CobaltDarkColorScheme.copy(
    primary = MonoPrimaryDark,
    onPrimary = OnMonoPrimaryDark,
    primaryContainer = MonoContainerDark,
    onPrimaryContainer = OnMonoContainerDark,
    secondary = MonoSecondaryDark,
    onSecondary = OnMonoSecondaryDark,
    secondaryContainer = MonoSecondaryContainerDark,
    onSecondaryContainer = OnMonoSecondaryContainerDark,
    tertiary = MonoTertiaryDark,
    onTertiary = OnMonoTertiaryDark,
    tertiaryContainer = MonoTertiaryContainerDark,
    onTertiaryContainer = OnMonoTertiaryContainerDark
)

private val MonoLightColorScheme = CobaltLightColorScheme.copy(
    primary = MonoPrimaryLight,
    onPrimary = OnMonoPrimaryLight,
    primaryContainer = MonoContainerLight,
    onPrimaryContainer = OnMonoContainerLight,
    secondary = MonoSecondaryLight,
    secondaryContainer = MonoSecondaryContainerLight,
    onSecondaryContainer = OnMonoSecondaryContainerLight,
    tertiary = MonoTertiaryLight,
    tertiaryContainer = MonoTertiaryContainerLight,
    onTertiaryContainer = OnMonoTertiaryContainerLight
)

private fun paletteColorScheme(palette: MaterialThemePalette, useDark: Boolean): ColorScheme {
    return when (palette) {
        MaterialThemePalette.COBALT_BRIDGE -> if (useDark) CobaltDarkColorScheme else CobaltLightColorScheme
        MaterialThemePalette.EMERALD -> if (useDark) EmeraldDarkColorScheme else EmeraldLightColorScheme
        MaterialThemePalette.INDIGO -> if (useDark) IndigoDarkColorScheme else IndigoLightColorScheme
        MaterialThemePalette.WARM_COPPER -> if (useDark) CopperDarkColorScheme else CopperLightColorScheme
        MaterialThemePalette.MONOCHROME -> if (useDark) MonoDarkColorScheme else MonoLightColorScheme
    }
}

val LocalBridgeSemanticColors = staticCompositionLocalOf { DarkBridgeSemanticColors }

val PillShape = RoundedCornerShape(999.dp)

val BridgeShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun resolveUseDarkTheme(themeMode: AppThemeMode): Boolean {
    return when (themeMode) {
        AppThemeMode.AUTO -> isSystemInDarkTheme()
        AppThemeMode.DAY -> false
        AppThemeMode.NIGHT -> true
    }
}

@Composable
fun BridgeTheme(
    themeMode: AppThemeMode = AppThemeMode.NIGHT,
    fontPreset: AppFontPreset = AppFontPreset.PREMIUM,
    dynamicColor: Boolean = true,
    materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE,
    content: @Composable () -> Unit
) {
    val useDark = resolveUseDarkTheme(themeMode)

    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        else -> paletteColorScheme(materialPalette, useDark)
    }

    val semanticColors = if (useDark) DarkBridgeSemanticColors else LightBridgeSemanticColors

    CompositionLocalProvider(LocalBridgeSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typographyForPreset(fontPreset),
            shapes = BridgeShapes,
            content = content
        )
    }
}
