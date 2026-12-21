package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioEngineState
import com.omni.bridge.BridgeModuleKeys
import com.omni.bridge.HeadphoneHandoffState
import com.omni.bridge.HeadphoneRoutingMode
import com.omni.bridge.HotspotBand
import com.omni.bridge.PowerSavingModules
import com.omni.bridge.TopologyMode
import com.omni.bridge.clipboard.StandaloneFtpServerState
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.data.DeviceFormFactor
import com.omni.bridge.data.NotificationCustomizationConfig
import com.omni.bridge.transport.NetworkTelemetryDashboardState
import com.omni.bridge.ui.components.TelemetryChartDashboardCard
import com.omni.bridge.ui.theme.AppFontPreset
import com.omni.bridge.ui.theme.AppThemeMode
import com.omni.bridge.ui.theme.MaterialThemePalette

/**
 * Reusable Popup Menu Selector Row for 3-4 option settings (Role, Transport, Headphones, Theme, Font).
 * Keeps the single-page Settings list compact and scannable.
 */
@Composable
fun <T> SettingsPopupMenuRow(
    title: String,
    selectedValue: T,
    selectedLabel: String,
    options: List<Pair<T, String>>,
    onOptionSelected: (T) -> Unit,
    rowTestTag: String,
    optionTagPrefix: String = ""
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable { menuExpanded = true }
            .padding(vertical = 4.dp)
            .testTag(rowTestTag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box {
            FilledTonalButton(
                onClick = { menuExpanded = true },
                shape = RoundedCornerShape(999.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = selectedLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false }
            ) {
                options.forEach { (option, label) ->
                    val isSelected = option == selectedValue
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = label,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        },
                        leadingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else null,
                        onClick = {
                            onOptionSelected(option)
                            menuExpanded = false
                        },
                        modifier = if (optionTagPrefix.isNotBlank()) {
                            Modifier.testTag("${optionTagPrefix}_${option.toString().lowercase()}")
                        } else {
                            Modifier
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun HeadphoneRoutingCategoryCard(
    handoffState: HeadphoneHandoffState,
    backpackSpeakerFirewallEnabled: Boolean,
    onRoutingModeChange: (HeadphoneRoutingMode) -> Unit,
    onSelectHeadphone: (String, String?) -> Unit,
    onRefreshHeadphones: () -> Unit,
    onBackpackFirewallChange: (Boolean) -> Unit
) {
    val currentLabel = when (handoffState.routingMode) {
        HeadphoneRoutingMode.MULTIPOINT -> "Multipoint"
        HeadphoneRoutingMode.SINGLE_POINT_BYPASS -> "Single-Point"
        HeadphoneRoutingMode.DISABLED -> "Disabled"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("headphone_mode_card"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "HEADPHONE & CALL ROUTING",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                IconButton(
                    onClick = onRefreshHeadphones,
                    modifier = Modifier.testTag("refresh_headphones_button")
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh headsets", modifier = Modifier.size(18.dp))
                }
            }

            SettingsPopupMenuRow(
                title = "Headphone Mode",
                selectedValue = handoffState.routingMode,
                selectedLabel = currentLabel,
                options = listOf(
                    HeadphoneRoutingMode.MULTIPOINT to "Multipoint Dual-Pairing",
                    HeadphoneRoutingMode.SINGLE_POINT_BYPASS to "Single-Point Auto-Handover",
                    HeadphoneRoutingMode.DISABLED to "Disabled"
                ),
                onOptionSelected = onRoutingModeChange,
                rowTestTag = "settings_popup_headphone_mode",
                optionTagPrefix = "headphone_mode"
            )

            AnimatedVisibility(
                visible = handoffState.routingMode == HeadphoneRoutingMode.SINGLE_POINT_BYPASS,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("target_headphone_picker")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Target Bluetooth Headphone (${handoffState.bondedAudioDevices.size} bonded)",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (handoffState.bondedAudioDevices.isEmpty()) {
                            Text(
                                text = "No bonded Bluetooth audio devices detected.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            handoffState.bondedAudioDevices.forEach { dev ->
                                val isTarget = dev.macAddress == handoffState.targetHeadphoneMac
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onSelectHeadphone(dev.macAddress, dev.name) }
                                        .padding(vertical = 4.dp, horizontal = 4.dp)
                                        .testTag("bonded_headphone_${dev.macAddress}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    RadioButton(
                                        selected = isTarget,
                                        onClick = { onSelectHeadphone(dev.macAddress, dev.name) }
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = dev.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = dev.macAddress,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_shield),
                title = "Backpack Loudspeaker Guard",
                checked = backpackSpeakerFirewallEnabled,
                onCheckedChange = onBackpackFirewallChange,
                switchTestTag = "backpack_speaker_firewall_switch"
            )
        }
    }
}

private data class SettingsModuleMeta(
    val key: String,
    val title: String,
    val icon: ImageVector
)

private val PowerModuleItems = listOf(
    SettingsModuleMeta(
        key = BridgeModuleKeys.TRUECALLER_SCRAPER,
        title = "Truecaller Caller ID Reader",
        icon = Icons.Outlined.Call
    )
)

private fun moduleStateForKey(modules: PowerSavingModules, key: String): Boolean = when (key) {
    BridgeModuleKeys.TRUECALLER_SCRAPER -> modules.isTruecallerScraperEnabled
    BridgeModuleKeys.SINGLE_HEADPHONE_BYPASS -> modules.isSingleHeadphoneBypassEnabled
    else -> false
}

@Composable
fun PowerModulesCategoryCard(
    modules: PowerSavingModules,
    onToggleModule: (String, Boolean) -> Unit,
    onOpenDedicatedPage: (() -> Unit)? = null,
    powerTaskGate: com.omni.bridge.power.PowerTaskGateState = com.omni.bridge.power.PowerTaskGateState(),
    osCapabilities: com.omni.bridge.power.AndroidOsCapabilityReport = com.omni.bridge.power.AndroidVersionCapabilityGate.evaluateCurrentDevice(),
    onToggleLowBatteryGate: (Boolean) -> Unit = {}
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_category_power_modules"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "EXTRA CONTROLS & BATTERY GATE",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                if (onOpenDedicatedPage != null) {
                    AssistChip(
                        onClick = onOpenDedicatedPage,
                        shape = RoundedCornerShape(999.dp),
                        label = { Text("Dedicated Page") },
                        modifier = Modifier.testTag("open_power_modules_page_button")
                    )
                }
            }

            // Low-Battery Power Task Gate (<= 20% or System Battery Saver) — flat row without nested box
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onToggleLowBatteryGate(!powerTaskGate.autoGateEnabled) }
                    .padding(vertical = 2.dp)
                    .testTag("low_battery_task_gate_card"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_battery_saver),
                    contentDescription = "Low-Battery Sync Gate",
                    tint = if (powerTaskGate.autoGateEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = "Low-Battery Sync Gate (≤20%)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = powerTaskGate.autoGateEnabled,
                    onCheckedChange = onToggleLowBatteryGate,
                    modifier = Modifier.testTag("low_battery_gate_switch")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

            PowerModuleItems.forEachIndexed { index, item ->
                val enabled = moduleStateForKey(modules, item.key)
                if (index > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onToggleModule(item.key, !enabled) }
                        .padding(vertical = 2.dp)
                        .testTag("module_card_${item.key}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.title,
                        tint = if (enabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked -> onToggleModule(item.key, checked) },
                        modifier = Modifier.testTag("module_switch_${item.key}")
                    )
                }
            }
        }
    }
}

@Composable
fun AppearanceAndAudioCategoryCard(
    themeMode: AppThemeMode,
    fontPreset: AppFontPreset,
    dynamicColor: Boolean,
    audioState: AudioEngineState = AudioEngineState(),
    dismissedPreFlightBanner: Boolean = false,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onFontPresetChange: (AppFontPreset) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    materialPalette: MaterialThemePalette = MaterialThemePalette.COBALT_BRIDGE,
    onMaterialPaletteChange: (MaterialThemePalette) -> Unit = {},
    onMasterDelayChange: (Long) -> Unit = {},
    onActionDelayChange: (Long) -> Unit = {},
    onDismissPreFlightChange: (Boolean) -> Unit = {}
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_category_appearance"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "APPEARANCE & MATERIAL THEME",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            SettingsPopupMenuRow(
                title = "Theme Mode",
                selectedValue = themeMode,
                selectedLabel = themeMode.label,
                options = AppThemeMode.entries.map { it to it.label },
                onOptionSelected = onThemeModeChange,
                rowTestTag = "settings_popup_theme_mode",
                optionTagPrefix = "theme_mode"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            SettingsPopupMenuRow(
                title = "Typography Style",
                selectedValue = fontPreset,
                selectedLabel = fontPreset.label,
                options = AppFontPreset.entries.map { it to it.label },
                onOptionSelected = onFontPresetChange,
                rowTestTag = "settings_popup_font_preset",
                optionTagPrefix = "font_preset"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onDynamicColorChange(!dynamicColor) },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Material You (Wallpaper)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = dynamicColor,
                    onCheckedChange = onDynamicColorChange,
                    modifier = Modifier.testTag("dynamic_color_switch")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .testTag("material_palette_picker_row"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                MaterialThemePalette.entries.forEach { palette ->
                    val isSelected = !dynamicColor && materialPalette == palette
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onMaterialPaletteChange(palette) }
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .testTag("material_palette_${palette.name.lowercase()}")
                            .semantics { contentDescription = "${palette.label} Material palette" }
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .border(
                                    width = if (isSelected) 2.5.dp else 1.dp,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                    },
                                    shape = CircleShape
                                )
                                .padding(4.dp)
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(palette.seedColor)
                            ) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.overlayOnSurface,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = palette.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MinimalistSwitchRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTestTag: String
) = MinimalistSwitchRow(
    icon = rememberVectorPainter(icon),
    title = title,
    checked = checked,
    onCheckedChange = onCheckedChange,
    switchTestTag = switchTestTag
)

@Composable
fun MinimalistSwitchRow(
    icon: Painter,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTestTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = icon,
            contentDescription = title,
            tint = if (checked) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(switchTestTag)
        )
    }
}

/**
 * Material 3 Settings-style clean single-line category row (Icon + Title).
 */
@Composable
fun PixelSettingsCategoryRow(
    title: String,
    icon: ImageVector,
    selected: Boolean = false,
    onClick: () -> Unit,
    rowTestTag: String
) = PixelSettingsCategoryRow(
    title = title,
    icon = rememberVectorPainter(icon),
    selected = selected,
    onClick = onClick,
    rowTestTag = rowTestTag
)

@Composable
fun PixelSettingsCategoryRow(
    title: String,
    icon: Painter,
    selected: Boolean = false,
    onClick: () -> Unit,
    rowTestTag: String
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .testTag(rowTestTag),
        shape = RoundedCornerShape(24.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier.size(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = icon,
                        contentDescription = title,
                        tint = if (selected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
fun NetworkAndHotspotSettingsCard(
    hotspotAutoWakeEnabled: Boolean,
    allowHotspotPasswordSharing: Boolean,
    lanHttpPortalEnabled: Boolean = false,
    backgroundAutoReconnectDefault: Boolean = true,
    wakeOnDemandCommandsEnabled: Boolean = true,
    showDeviceLatencyTelemetry: Boolean = false,
    autoSwitchSameWifiEnabled: Boolean = true,
    chatAutoSwitchWifiForFiles: Boolean = true,
    chatAutoDownloadIncomingFiles: Boolean = true,
    onHotspotAutoWakeChange: (Boolean) -> Unit,
    onAllowHotspotPasswordSharingChange: (Boolean) -> Unit,
    onLanHttpPortalChange: (Boolean) -> Unit = {},
    onBackgroundAutoReconnectChange: (Boolean) -> Unit = {},
    onWakeOnDemandCommandsChange: (Boolean) -> Unit = {},
    onShowDeviceLatencyTelemetryChange: (Boolean) -> Unit = {},
    onAutoSwitchSameWifiChange: (Boolean) -> Unit = {},
    onChatAutoSwitchWifiForFilesChange: (Boolean) -> Unit = {},
    onChatAutoDownloadIncomingFilesChange: (Boolean) -> Unit = {},
    topologyMode: com.omni.bridge.TopologyMode = com.omni.bridge.TopologyMode.SIMULTANEOUS,
    showAllDiscoveryRoles: Boolean = true,
    defaultAccessPermissions: com.omni.bridge.PeerAccessPermissions = com.omni.bridge.PeerAccessPermissions(),
    onTopologyModeChange: (com.omni.bridge.TopologyMode) -> Unit = {},
    onShowAllDiscoveryRolesChange: (Boolean) -> Unit = {},
    onDefaultAccessPermissionsChange: (com.omni.bridge.PeerAccessPermissions) -> Unit = {}
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_subpage_network"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Discovery Role",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            com.omni.bridge.ui.modals.RoleFilterStrip(
                currentMode = topologyMode,
                showAllRoles = showAllDiscoveryRoles,
                hiddenByRoleCount = 0,
                onSelectMode = onTopologyModeChange,
                onToggleShowAllRoles = onShowAllDiscoveryRolesChange
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Text(
                text = "Default Nearby Access",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            com.omni.bridge.ui.modals.DefaultPeerAccessRow(
                label = "Calls",
                icon = Icons.Outlined.Call,
                checked = defaultAccessPermissions.allowCalls,
                onCheckedChange = {
                    onDefaultAccessPermissionsChange(defaultAccessPermissions.copy(allowCalls = it))
                },
                testTag = "settings_default_access_calls"
            )
            com.omni.bridge.ui.modals.DefaultPeerAccessRow(
                label = "Contacts",
                icon = Icons.Outlined.Person,
                checked = defaultAccessPermissions.allowContacts,
                onCheckedChange = {
                    onDefaultAccessPermissionsChange(defaultAccessPermissions.copy(allowContacts = it))
                },
                testTag = "settings_default_access_contacts"
            )
            com.omni.bridge.ui.modals.DefaultPeerAccessRow(
                label = "Messages",
                painter = painterResource(R.drawable.ic_sms),
                checked = defaultAccessPermissions.allowSms,
                onCheckedChange = {
                    onDefaultAccessPermissionsChange(defaultAccessPermissions.copy(allowSms = it))
                },
                testTag = "settings_default_access_sms"
            )
            com.omni.bridge.ui.modals.DefaultPeerAccessRow(
                label = "Files",
                painter = painterResource(R.drawable.ic_folder),
                checked = defaultAccessPermissions.allowFiles,
                onCheckedChange = {
                    onDefaultAccessPermissionsChange(defaultAccessPermissions.copy(allowFiles = it))
                },
                testTag = "settings_default_access_files"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_wifi),
                title = "Auto-Switch Same Wi-Fi",
                checked = autoSwitchSameWifiEnabled,
                onCheckedChange = onAutoSwitchSameWifiChange,
                switchTestTag = "auto_switch_same_wifi_switch"
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_swap_horiz),
                title = "Chat Auto-Switch to Wi-Fi for Files",
                checked = chatAutoSwitchWifiForFiles,
                onCheckedChange = onChatAutoSwitchWifiForFilesChange,
                switchTestTag = "chat_auto_switch_wifi_files_switch"
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_download),
                title = "Auto-Download Chat Files",
                checked = chatAutoDownloadIncomingFiles,
                onCheckedChange = onChatAutoDownloadIncomingFilesChange,
                switchTestTag = "chat_auto_download_incoming_files_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_timeline),
                title = "Show Device Latency",
                checked = showDeviceLatencyTelemetry,
                onCheckedChange = onShowDeviceLatencyTelemetryChange,
                switchTestTag = "show_device_latency_telemetry_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_autorenew_outlined),
                title = "Auto-Reconnect Saved Devices",
                checked = backgroundAutoReconnectDefault,
                onCheckedChange = onBackgroundAutoReconnectChange,
                switchTestTag = "background_auto_reconnect_default_switch"
            )

            MinimalistSwitchRow(
                icon = Icons.Outlined.Call,
                title = "Wake & Queue Calls, SMS & Files",
                checked = wakeOnDemandCommandsEnabled,
                onCheckedChange = onWakeOnDemandCommandsChange,
                switchTestTag = "wake_on_demand_commands_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_wifi_tethering),
                title = "Hotspot Auto-Wake via Bluetooth",
                checked = hotspotAutoWakeEnabled,
                onCheckedChange = onHotspotAutoWakeChange,
                switchTestTag = "hotspot_auto_wake_switch"
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_shield),
                title = "Share Hotspot Password",
                checked = allowHotspotPasswordSharing,
                onCheckedChange = onAllowHotspotPasswordSharingChange,
                switchTestTag = "allow_hotspot_password_sharing_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_public),
                title = "LAN HTTP Portal (iPhone / Safari)",
                checked = lanHttpPortalEnabled,
                onCheckedChange = onLanHttpPortalChange,
                switchTestTag = "lan_http_portal_switch"
            )
        }
    }
}

@Composable
fun NotificationsAndOtpSettingsCard(
    autoCopyIncomingOtp: Boolean,
    twoWayNotificationDismissSync: Boolean,
    onAutoCopyIncomingOtpChange: (Boolean) -> Unit,
    onTwoWayNotificationDismissSyncChange: (Boolean) -> Unit,
    onOpenAppFilterPage: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_subpage_notifications"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_content_copy),
                title = "Auto-Copy Incoming OTP",
                checked = autoCopyIncomingOtp,
                onCheckedChange = onAutoCopyIncomingOtpChange,
                switchTestTag = "auto_copy_incoming_otp_switch"
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_notifications_off),
                title = "2-Way Notification Dismiss",
                checked = twoWayNotificationDismissSync,
                onCheckedChange = onTwoWayNotificationDismissSyncChange,
                switchTestTag = "two_way_notif_dismiss_sync_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onOpenAppFilterPage() }
                    .padding(vertical = 4.dp)
                    .testTag("open_notif_app_filter_button"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "App Notification Filter",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                FilledTonalButton(
                    onClick = onOpenAppFilterPage,
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text("Configure", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun NotificationCustomizationCard(
    config: NotificationCustomizationConfig,
    onUpdateConfig: (NotificationCustomizationConfig) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_notification_customization_card"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "STATUS BAR & LOCK SCREEN NOTIFICATION",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_smartphone_outlined),
                title = "Show Device Name",
                checked = config.showDeviceName,
                onCheckedChange = { onUpdateConfig(config.copy(showDeviceName = it)) },
                switchTestTag = "notif_custom_show_device_name_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_battery_charging_full_outlined),
                title = "Show Battery Percent",
                checked = config.showBatteryPercent,
                onCheckedChange = { onUpdateConfig(config.copy(showBatteryPercent = it)) },
                switchTestTag = "notif_custom_show_battery_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_speed),
                title = "Show Connection & Speed",
                checked = config.showConnectionAndSpeed,
                onCheckedChange = { onUpdateConfig(config.copy(showConnectionAndSpeed = it)) },
                switchTestTag = "notif_custom_show_speed_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = Icons.Outlined.Notifications,
                title = "Show Active Features",
                checked = config.showActiveFeatures,
                onCheckedChange = { onUpdateConfig(config.copy(showActiveFeatures = it)) },
                switchTestTag = "notif_custom_show_features_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = Icons.Default.Lock,
                title = "Private on Lock Screen",
                checked = config.lockScreenPrivacyPrivate,
                onCheckedChange = { onUpdateConfig(config.copy(lockScreenPrivacyPrivate = it)) },
                switchTestTag = "notif_custom_lock_screen_privacy_switch"
            )
        }
    }
}

@Composable
fun ProAdvancedSettingsCard(
    allowReceiverStudioBroadcast: Boolean,
    requireFileAcceptConfirmation: Boolean,
    onAllowReceiverStudioBroadcastChange: (Boolean) -> Unit,
    onRequireFileAcceptConfirmationChange: (Boolean) -> Unit,
    connectionPriority: ConnectionPriority = ConnectionPriority.WIFI_HOTSPOT_FIRST,
    onConnectionPriorityChange: (ConnectionPriority) -> Unit = {},
    selectedHotspotBand: HotspotBand = HotspotBand.BAND_5GHZ,
    onHotspotBandChange: (HotspotBand) -> Unit = {},
    wakeOnDemandCommandsEnabled: Boolean = true,
    onWakeOnDemandCommandsChange: (Boolean) -> Unit = {},
    developerDiagnosticsEnabled: Boolean = false,
    onDeveloperDiagnosticsChange: (Boolean) -> Unit = {},
    onOpenDeveloperDiagnostics: () -> Unit = {},
    onOpenBugReports: () -> Unit = {},
    ftpServerState: StandaloneFtpServerState = StandaloneFtpServerState(),
    onToggleFtpServer: (() -> Unit)? = null,
    isProxyRunning: Boolean = false,
    isMailRelayActive: Boolean = false,
    isAutoBypassConnected: Boolean = false,
    onOpenAccessibilitySettings: () -> Unit = {},
    networkTelemetry: NetworkTelemetryDashboardState = NetworkTelemetryDashboardState(),
    isCompact: Boolean = true
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_subpage_pro_security"),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "PRO CONNECTION & SECURITY",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                SettingsPopupMenuRow(
                    title = "Connection Priority",
                    selectedValue = connectionPriority,
                    selectedLabel = connectionPriority.label,
                    options = ConnectionPriority.entries.map { it to it.label },
                    onOptionSelected = onConnectionPriorityChange,
                    rowTestTag = "settings_popup_pro_connection_priority",
                    optionTagPrefix = "pro_connection_priority"
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                SettingsPopupMenuRow(
                    title = "Hotspot Band",
                    selectedValue = selectedHotspotBand,
                    selectedLabel = selectedHotspotBand.label,
                    options = HotspotBand.entries.map { it to it.label },
                    onOptionSelected = onHotspotBandChange,
                    rowTestTag = "settings_popup_pro_hotspot_band",
                    optionTagPrefix = "pro_hotspot_band"
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                MinimalistSwitchRow(
                    icon = Icons.Outlined.Call,
                    title = "Wake & Queue Calls, SMS & Files",
                    checked = wakeOnDemandCommandsEnabled,
                    onCheckedChange = onWakeOnDemandCommandsChange,
                    switchTestTag = "pro_wake_on_demand_switch"
                )

                MinimalistSwitchRow(
                    icon = painterResource(R.drawable.ic_graphic_eq),
                    title = "Allow Receivers to Start Broadcasts",
                    checked = allowReceiverStudioBroadcast,
                    onCheckedChange = onAllowReceiverStudioBroadcastChange,
                    switchTestTag = "allow_receiver_studio_broadcast_switch"
                )

                MinimalistSwitchRow(
                    icon = painterResource(R.drawable.ic_folder),
                    title = "Confirm Before Saving Files",
                    checked = requireFileAcceptConfirmation,
                    onCheckedChange = onRequireFileAcceptConfirmationChange,
                    switchTestTag = "require_file_accept_confirmation_switch"
                )
            }
        }

        // Pro Network Services: Host FTPS, Proxy/VPN, Remote Mail Relay
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_subpage_pro_services"),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "PRO SERVERS & RELAYS",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("pro_host_ftps_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_cloud_upload),
                        contentDescription = null,
                        tint = if (ftpServerState.isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Host FTPS File Server",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (ftpServerState.isRunning) {
                                ftpServerState.statusMessage.ifBlank { "Active on port ${ftpServerState.listenPort} (AUTH TLS)" }
                            } else {
                                "Encrypted FTPS server on port ${ftpServerState.listenPort} (Quick Share)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (onToggleFtpServer != null) {
                        Switch(
                            checked = ftpServerState.isRunning,
                            onCheckedChange = { onToggleFtpServer() },
                            modifier = Modifier.testTag("pro_host_ftps_switch")
                        )
                    } else {
                        SettingsStatusBadge(
                            text = if (ftpServerState.isRunning) "Active" else "Standby",
                            isActive = ftpServerState.isRunning
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("pro_proxy_vpn_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_public),
                        contentDescription = null,
                        tint = if (isProxyRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Internet Proxy / VPN Relay",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (isProxyRunning) {
                                "Local HTTP/SOCKS internet relay active on :45458"
                            } else {
                                "Automatically bridges internet to peers when hotspot tethering is restricted"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    SettingsStatusBadge(
                        text = if (isProxyRunning) "Active" else "Auto",
                        isActive = isProxyRunning
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("pro_remote_mail_relay_row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MailOutline,
                        contentDescription = null,
                        tint = if (isMailRelayActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Remote Mail Relay",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Relays mail notifications and quick replies across linked devices",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    SettingsStatusBadge(
                        text = if (isMailRelayActive) "Active" else "Ready",
                        isActive = isMailRelayActive
                    )
                }
            }
        }

        // AutoBypass Accessibility Service (with explicit warning)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_subpage_pro_autobypass"),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (isAutoBypassConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "AutoBypass Accessibility",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (isAutoBypassConnected) "Connected & active" else "Not enabled in Android Accessibility",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(
                        onClick = onOpenAccessibilitySettings,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("pro_autobypass_settings_button")
                    ) {
                        Text(if (isAutoBypassConnected) "Manage" else "Enable", fontWeight = FontWeight.Bold)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Warning: AutoBypass uses Android Accessibility Service to assist with hands-free call actions, hotspot tile toggles, and banking-app pause detection. Only enable on devices you own.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        // Latency Charts
        TelemetryChartDashboardCard(
            telemetry = networkTelemetry,
            compactMode = isCompact,
            title = "Latency & Throughput Charts"
        )

        // Developer Diagnostics (ProtocolScreen)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_subpage_pro_diagnostics"),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MinimalistSwitchRow(
                    icon = painterResource(R.drawable.ic_bug_report),
                    title = "Developer Diagnostics",
                    checked = developerDiagnosticsEnabled,
                    onCheckedChange = onDeveloperDiagnosticsChange,
                    switchTestTag = "pro_developer_diagnostics_switch"
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onOpenDeveloperDiagnostics() }
                        .padding(vertical = 4.dp)
                        .testTag("open_developer_diagnostics_button"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Protocol & Packet Inspector",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Inspect live telemetry counters and wire packet schemas",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(
                        onClick = onOpenDeveloperDiagnostics,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Inspect", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onOpenBugReports() }
                        .padding(vertical = 4.dp)
                        .testTag("open_bug_reports_button"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Bug Reports & Crash Logs",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = onOpenBugReports,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Open", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun VoiceAnnouncementSettingsCard(
    announceCallerIdOnReceiver: Boolean,
    announceCallerIdOnHostAccessories: Boolean,
    autoReadIncomingSmsAloud: Boolean,
    onAnnounceCallerIdOnReceiverChange: (Boolean) -> Unit,
    onAnnounceCallerIdOnHostAccessoriesChange: (Boolean) -> Unit,
    onAutoReadIncomingSmsAloudChange: (Boolean) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_category_voice_announcements"),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "CALLER ID & SMS VOICE ANNOUNCEMENTS",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_record_voice_over_outlined),
                title = "Announce Caller ID on Receiver Devices",
                checked = announceCallerIdOnReceiver,
                onCheckedChange = onAnnounceCallerIdOnReceiverChange,
                switchTestTag = "announce_caller_id_receiver_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_volume_up),
                title = "Announce Caller ID on Host Audio Accessories",
                checked = announceCallerIdOnHostAccessories,
                onCheckedChange = onAnnounceCallerIdOnHostAccessoriesChange,
                switchTestTag = "announce_caller_id_host_accessories_switch"
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            MinimalistSwitchRow(
                icon = painterResource(R.drawable.ic_message_outlined),
                title = "Convert Incoming SMS & Texts to Voice",
                checked = autoReadIncomingSmsAloud,
                onCheckedChange = onAutoReadIncomingSmsAloudChange,
                switchTestTag = "auto_read_incoming_sms_aloud_switch"
            )
        }
    }
}

@Composable
private fun SettingsStatusBadge(
    text: String,
    isActive: Boolean
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        }
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = if (isActive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}


