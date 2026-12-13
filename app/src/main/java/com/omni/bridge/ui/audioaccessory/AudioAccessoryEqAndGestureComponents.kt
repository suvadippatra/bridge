package com.omni.bridge.ui.audioaccessory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omni.bridge.audioaccessory.AccessoryEqPreset
import com.omni.bridge.audioaccessory.ActionFunction
import com.omni.bridge.audioaccessory.AudioAccessoryLiveState
import com.omni.bridge.audioaccessory.ButtonConfigEntry
import com.omni.bridge.audioaccessory.ControlTarget
import com.omni.bridge.audioaccessory.GestureType
import com.omni.bridge.audioaccessory.VendorAncProtocolFraming
import kotlin.math.roundToInt

/**
 * Minimalist EQ Presets + 10-Band Custom Graphic Equalizer card (`31Hz–16kHz`, `-6..+6 dB`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioAccessoryEqualizerCard(
    liveState: AudioAccessoryLiveState,
    onSelectEqPreset: (AccessoryEqPreset) -> Unit,
    onApplyCustom10BandEq: (List<Int>) -> Unit,
    onSetDynamicBass: (Boolean, Int) -> Unit,
    onToggleVolumeEnhancer: (Boolean) -> Unit
) {
    val caps = liveState.capabilities
    val draftBands = remember(liveState.macAddress) {
        mutableStateListOf<Int>().apply {
            addAll((0 until 10).map { liveState.customEqBands.getOrNull(it) ?: 0 })
        }
    }
    LaunchedEffect(liveState.customEqBands) {
        for (i in 0 until 10) {
            draftBands[i] = liveState.customEqBands.getOrNull(i) ?: 0
        }
    }
    var show10BandSliders by remember { mutableStateOf(liveState.eqPreset == AccessoryEqPreset.CUSTOM) }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("accessory_eq_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sound & Equalizer",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                if (caps.supportsCustom10BandEq) {
                    FilledTonalButton(
                        onClick = { show10BandSliders = !show10BandSliders },
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("accessory_toggle_10band_eq")
                    ) {
                        Text(
                            text = if (show10BandSliders) "Hide 10-Band" else "10-Band EQ",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            if (caps.supportsEqPresets) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AccessoryEqPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = liveState.eqPreset == preset,
                            onClick = {
                                onSelectEqPreset(preset)
                                if (preset == AccessoryEqPreset.CUSTOM) show10BandSliders = true
                            },
                            label = { Text(preset.label, maxLines = 1) },
                            modifier = Modifier.testTag("accessory_eq_preset_${preset.name.lowercase()}")
                        )
                    }
                }
            }

            if (caps.supportsCustom10BandEq && show10BandSliders) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    VendorAncProtocolFraming.EQ_BAND_LABELS.forEachIndexed { idx, freqLabel ->
                        val gain = draftBands[idx]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = freqLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.width(46.dp)
                            )
                            Slider(
                                value = gain.toFloat(),
                                onValueChange = { draftBands[idx] = it.roundToInt().coerceIn(-6, 6) },
                                valueRange = -6f..6f,
                                steps = 11,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("accessory_eq_band_$idx")
                            )
                            Text(
                                text = if (gain > 0) "+${gain}dB" else "${gain}dB",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.width(42.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                for (i in 0 until 10) draftBands[i] = 0
                                onApplyCustom10BandEq(List(10) { 0 })
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("accessory_eq_reset_btn")
                        ) {
                            Text("Reset")
                        }
                        Button(
                            onClick = { onApplyCustom10BandEq(draftBands.toList()) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("accessory_eq_apply_btn")
                        ) {
                            Text("Apply EQ")
                        }
                    }
                }
            }

            if (caps.supportsDynamicBass) {
                var draftBassLevel by remember(liveState.macAddress, liveState.dynamicBassLevel) {
                    androidx.compose.runtime.mutableIntStateOf(liveState.dynamicBassLevel)
                }
                MinimalToggleRow(
                    label = "Dynamic Bass",
                    checked = liveState.dynamicBassEnabled,
                    testTag = "accessory_dynamic_bass_switch",
                    onCheckedChange = { enabled -> onSetDynamicBass(enabled, draftBassLevel) }
                )
                if (liveState.dynamicBassEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Level $draftBassLevel",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.width(68.dp)
                        )
                        Slider(
                            value = draftBassLevel.toFloat(),
                            onValueChange = { draftBassLevel = it.roundToInt().coerceIn(1, 5) },
                            onValueChangeFinished = { onSetDynamicBass(true, draftBassLevel) },
                            valueRange = 1f..5f,
                            steps = 3,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("accessory_dynamic_bass_slider")
                        )
                    }
                }
            }

            if (caps.supportsVolumeEnhancer) {
                MinimalToggleRow(
                    label = "Volume Enhancer",
                    checked = liveState.volumeEnhancerEnabled,
                    testTag = "accessory_volume_enhancer_switch",
                    onCheckedChange = onToggleVolumeEnhancer
                )
            }
        }
    }
}

/**
 * Hardware button & touch gesture remapper supporting both Neckband MFK buttons
 * and TWS Left/Right + Dual-Touch 1s Hold Game Mode.
 */
@Composable
fun AudioAccessoryGesturesCard(
    liveState: AudioAccessoryLiveState,
    onUpdateControlMapping: (List<ButtonConfigEntry>) -> Unit,
    onToggleDualTouchGameMode: (Boolean) -> Unit
) {
    val caps = liveState.capabilities
    if (!caps.supportsButtonRemap && !caps.supportsTouchRemap && !caps.supportsDualTouchHold) return

    val defaultSlots = remember(caps.supportsButtonRemap, caps.supportsTouchRemap) {
        if (caps.supportsButtonRemap) {
            listOf(
                ControlTarget.NECKBAND_MFK_BUTTON to GestureType.DOUBLE_CLICK,
                ControlTarget.NECKBAND_MFK_BUTTON to GestureType.TRIPLE_CLICK,
                ControlTarget.NECKBAND_MFK_BUTTON to GestureType.LONG_PRESS_1S
            )
        } else {
            listOf(
                ControlTarget.LEFT_EARBUD_TOUCH to GestureType.DOUBLE_CLICK,
                ControlTarget.LEFT_EARBUD_TOUCH to GestureType.TRIPLE_CLICK,
                ControlTarget.RIGHT_EARBUD_TOUCH to GestureType.DOUBLE_CLICK,
                ControlTarget.RIGHT_EARBUD_TOUCH to GestureType.TRIPLE_CLICK
            )
        }
    }

    val selectableActions = remember(caps.supportsAnc) {
        ActionFunction.entries.filter { caps.supportsAnc || it != ActionFunction.ANC_CYCLE }
    }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("accessory_gestures_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Controls & Gestures",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            defaultSlots.forEach { (target, gesture) ->
                val currentAction = liveState.buttonMappings.firstOrNull {
                    it.target == target && it.gesture == gesture
                }?.function ?: ActionFunction.PLAY_PAUSE

                var expanded by remember(target, gesture) { mutableStateOf(false) }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${target.label} · ${gesture.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        FilledTonalButton(
                            onClick = { expanded = true },
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("gesture_${target.name.lowercase()}_${gesture.name.lowercase()}")
                        ) {
                            Text(currentAction.label, maxLines = 1)
                        }
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            selectableActions.forEach { action ->
                                DropdownMenuItem(
                                    text = { Text(action.label) },
                                    onClick = {
                                        expanded = false
                                        val updated = liveState.buttonMappings
                                            .filterNot { it.target == target && it.gesture == gesture } +
                                            ButtonConfigEntry(target, gesture, action)
                                        onUpdateControlMapping(updated)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (caps.supportsDualTouchHold) {
                MinimalToggleRow(
                    label = "Hold Both Buds (1s) → Game Mode",
                    checked = liveState.dualTouchGameModeEnabled,
                    testTag = "accessory_dual_touch_game_mode_switch",
                    onCheckedChange = onToggleDualTouchGameMode
                )
            }
        }
    }
}

@Composable
internal fun MinimalToggleRow(
    label: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
