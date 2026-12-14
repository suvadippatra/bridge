package com.omni.bridge.ui.theme

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.ColorInt
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import com.omni.bridge.data.BridgeSettingsStore

/**
 * Resolves the active Material 3 notification accent color from the user's live
 * [BridgeSettingsStore] theme preferences (Auto/Light/AMOLED Dark, Dynamic Color /
 * Material You system accent on Android 12+, or the selected Material 3 palette).
 */
object NotificationThemeResolver {

    @ColorInt
    fun resolveAccentArgb(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(
            BridgeSettingsStore.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val themeMode = prefs.getString("theme_mode", AppThemeMode.NIGHT.name)
            ?.let { runCatching { AppThemeMode.valueOf(it) }.getOrNull() }
            ?: AppThemeMode.NIGHT
        val dynamicColor = prefs.getBoolean("dynamic_color_enabled", true)
        val palette = prefs.getString("material_theme_palette", MaterialThemePalette.COBALT_BRIDGE.name)
            ?.let { runCatching { MaterialThemePalette.valueOf(it) }.getOrNull() }
            ?: MaterialThemePalette.COBALT_BRIDGE

        val useDark = when (themeMode) {
            AppThemeMode.NIGHT -> true
            AppThemeMode.DAY -> false
            AppThemeMode.AUTO -> {
                val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                uiMode == Configuration.UI_MODE_NIGHT_YES
            }
        }

        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sysRes = if (useDark) {
                android.R.color.system_accent1_200
            } else {
                android.R.color.system_accent1_600
            }
            val dynamicArgb = runCatching { ContextCompat.getColor(context, sysRes) }.getOrNull()
            if (dynamicArgb != null && dynamicArgb != 0) {
                return dynamicArgb
            }
        }

        return resolvePalettePrimaryArgb(palette, useDark)
    }

    @ColorInt
    fun resolvePalettePrimaryArgb(palette: MaterialThemePalette, useDark: Boolean): Int {
        val color = when (palette) {
            MaterialThemePalette.COBALT_BRIDGE -> if (useDark) CyanPrimaryDark else CyanPrimaryLight
            MaterialThemePalette.EMERALD -> if (useDark) EmeraldPrimaryDark else EmeraldPrimaryLight
            MaterialThemePalette.INDIGO -> if (useDark) IndigoPrimaryDark else IndigoPrimaryLight
            MaterialThemePalette.WARM_COPPER -> if (useDark) CopperPrimaryDark else CopperPrimaryLight
            MaterialThemePalette.MONOCHROME -> if (useDark) MonoPrimaryDark else MonoPrimaryLight
        }
        return color.toArgb()
    }

    @ColorInt
    fun resolveSuccessAccentArgb(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(
            BridgeSettingsStore.PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val themeMode = prefs.getString("theme_mode", AppThemeMode.NIGHT.name)
            ?.let { runCatching { AppThemeMode.valueOf(it) }.getOrNull() }
            ?: AppThemeMode.NIGHT
        val useDark = when (themeMode) {
            AppThemeMode.NIGHT -> true
            AppThemeMode.DAY -> false
            AppThemeMode.AUTO -> {
                val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                uiMode == Configuration.UI_MODE_NIGHT_YES
            }
        }
        return (if (useDark) DarkBridgeSemanticColors.statusOnline else LightBridgeSemanticColors.statusOnline).toArgb()
    }
}
