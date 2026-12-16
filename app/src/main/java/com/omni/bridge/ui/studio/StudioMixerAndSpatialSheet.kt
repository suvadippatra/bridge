package com.omni.bridge.ui.studio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioEqPreset
import com.omni.bridge.AudioQualityPreset
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.SpeakerPosition
import com.omni.bridge.TopologyMode
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Collapsible unified Studio Mixer bottom sheet bundling EQ/Quality/Speed/Mic Gain
 * alongside the 8D/2D Spatial Stage & Multi-Speaker delay controls.
 */
@Composable
fun StudioMixerModalBottomSheet(
    localDeviceId: String,
    localDeviceName: String,
    peers: List<PeerDeviceState>,
    audioState: AudioEngineState,
    topologyMode: TopologyMode,
    localSpeakerMonitorEnabled: Boolean,
    allowReceiverStudioBroadcast: Boolean,
    initialTabSpatial: Boolean = false,
    onDismiss: () -> Unit,
    onSetLocalSpeakerMonitor: (Boolean) -> Unit,
    onSetAudioQualityPreset: (AudioQualityPreset) -> Unit,
    onSetAudioEqPreset: (AudioEqPreset) -> Unit,
    onSetCustomEqBandDb: (Int, Float) -> Unit,
    onResetCustomEqBands: () -> Unit,
    onSetPlaybackSpeed: (Float) -> Unit,
    onSetPlaybackPitch: (Float) -> Unit,
    onSetMicGainBoostDb: (Float) -> Unit,
    onSetAllowReceiverBroadcast: (Boolean) -> Unit,
    onToggleSpeaker: (String, Boolean) -> Unit,
    onSetSpeakerVolume: (String, Float) -> Unit,
    onSetSpeakerPosition: (String, SpeakerPosition) -> Unit,
    onSetLocalDelayMs: (Long) -> Unit,
    onSetPeerDelayMs: (String, Long) -> Unit,
    onRunNtpClockSync: () -> Unit,
    onApplyAutoSurround: () -> Unit,
    onUpdateSpatialStagePosition: (Float, Float) -> Unit,
    onToggle8dOrbit: (Boolean) -> Unit
) {
    var showSpatialTab by remember(initialTabSpatial) { mutableStateOf(initialTabSpatial) }

    StudioProToolModalSheet(
        title = "Studio Mixer",
        closeDescription = "Close Mixer",
        testTag = "studio_unified_mixer_sheet",
        onDismiss = onDismiss
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = !showSpatialTab,
                onClick = { showSpatialTab = false },
                label = { Text("EQ & Tuning", maxLines = 1, softWrap = false) },
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("mixer_tab_tuning")
            )
            FilterChip(
                selected = showSpatialTab,
                onClick = { showSpatialTab = true },
                label = { Text("8D & Speakers", maxLines = 1, softWrap = false) },
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("mixer_tab_spatial")
            )
        }

        if (showSpatialTab) {
            StudioSpeakerAndSpatialAudioCard(
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
                peers = peers,
                audioState = audioState,
                onToggleSpeaker = onToggleSpeaker,
                onSetSpeakerVolume = onSetSpeakerVolume,
                onSetSpeakerPosition = onSetSpeakerPosition,
                onSetLocalDelayMs = onSetLocalDelayMs,
                onSetPeerDelayMs = onSetPeerDelayMs,
                onRunNtpClockSync = onRunNtpClockSync,
                onApplyAutoSurround = onApplyAutoSurround,
                onUpdateSpatialStagePosition = onUpdateSpatialStagePosition,
                onToggle8dOrbit = onToggle8dOrbit
            )
        } else {
            StudioParametersControlCard(
                audioState = audioState,
                topologyMode = topologyMode,
                hasConnectedPeers = peers.isNotEmpty(),
                localSpeakerMonitorEnabled = localSpeakerMonitorEnabled,
                allowReceiverStudioBroadcast = allowReceiverStudioBroadcast,
                onSetLocalSpeakerMonitor = onSetLocalSpeakerMonitor,
                onSetAudioQualityPreset = onSetAudioQualityPreset,
                onSetAudioEqPreset = onSetAudioEqPreset,
                onSetCustomEqBandDb = onSetCustomEqBandDb,
                onResetCustomEqBands = onResetCustomEqBands,
                onSetPlaybackSpeed = onSetPlaybackSpeed,
                onSetPlaybackPitch = onSetPlaybackPitch,
                onSetMicGainBoostDb = onSetMicGainBoostDb,
                onSetAllowReceiverBroadcast = onSetAllowReceiverBroadcast,
                onRunNtpClockSync = onRunNtpClockSync
            )
        }
    }
}

/**
 * Studio Audio Parameters & Host Broadcast Permission Card:
 * - Local Speaker Monitor switch
 * - Stream Quality & Latency Preset
 * - Acoustic EQ Preset + 5-Band Custom EQ
 * - Playback Speed & Pitch
 * - Mic Gain Boost slider (+0 dB to +12 dB)
 * - Allow Receivers to Broadcast switch
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudioParametersControlCard(
    audioState: AudioEngineState,
    topologyMode: TopologyMode,
    hasConnectedPeers: Boolean = true,
    localSpeakerMonitorEnabled: Boolean,
    allowReceiverStudioBroadcast: Boolean,
    onSetLocalSpeakerMonitor: (Boolean) -> Unit,
    onSetAudioQualityPreset: (AudioQualityPreset) -> Unit,
    onSetAudioEqPreset: (AudioEqPreset) -> Unit,
    onSetCustomEqBandDb: (Int, Float) -> Unit,
    onResetCustomEqBands: () -> Unit,
    onSetPlaybackSpeed: (Float) -> Unit,
    onSetPlaybackPitch: (Float) -> Unit,
    onSetMicGainBoostDb: (Float) -> Unit,
    onSetAllowReceiverBroadcast: (Boolean) -> Unit,
    onRunNtpClockSync: () -> Unit
) {
    var showCustomEqSliders by remember {
        mutableStateOf(audioState.customEqBandsDb.any { kotlin.math.abs(it) >= 0.25f })
    }
    val eqBandLabels = remember { listOf("60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz") }
    val speedOptions = remember { listOf(0.75f, 1.0f, 1.25f, 1.5f) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_parameters_control_card"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tune),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = if (hasConnectedPeers) "Audio Tuning & Sync" else "Audio Tuning",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                AnimatedVisibility(
                    visible = hasConnectedPeers,
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onRunNtpClockSync,
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("studio_resync_clock_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Sync Clocks",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = hasConnectedPeers,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Play on This Host Device Too",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = localSpeakerMonitorEnabled,
                            onCheckedChange = onSetLocalSpeakerMonitor,
                            modifier = Modifier.testTag("studio_local_monitor_switch")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_popup_quality_preset"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Stream Quality & Latency",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AudioQualityPreset.entries.forEach { preset ->
                        val shortLabel = when (preset) {
                            AudioQualityPreset.LOSSLESS_48KHZ -> "48 kHz Lossless"
                            AudioQualityPreset.BALANCED_24KHZ -> "24 kHz Balanced"
                            AudioQualityPreset.VOICE_BT_16KHZ -> "16 kHz Voice"
                        }
                        FilterChip(
                            selected = audioState.audioQualityPreset == preset,
                            onClick = { onSetAudioQualityPreset(preset) },
                            label = {
                                Text(
                                    text = shortLabel,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("audio_quality_${preset.name.lowercase()}")
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_popup_eq_preset"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Acoustic Equalizer (EQ)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    FilledTonalButton(
                        onClick = { showCustomEqSliders = !showCustomEqSliders },
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("studio_toggle_5band_eq")
                    ) {
                        Text(
                            text = if (showCustomEqSliders) "Hide 5-Band" else "5-Band EQ",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AudioEqPreset.entries.forEach { eq ->
                        FilterChip(
                            selected = audioState.audioEqPreset == eq,
                            onClick = { onSetAudioEqPreset(eq) },
                            label = {
                                Text(
                                    text = eq.label,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("audio_eq_${eq.name.lowercase()}")
                        )
                    }
                }

                if (showCustomEqSliders) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .testTag("studio_custom_5band_eq_section")
                    ) {
                        eqBandLabels.forEachIndexed { idx, freqLabel ->
                            val gain = audioState.customEqBandsDb.getOrElse(idx) { 0f }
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
                                    value = gain,
                                    onValueChange = { onSetCustomEqBandDb(idx, it.roundToInt().toFloat()) },
                                    valueRange = -6f..6f,
                                    steps = 11,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("studio_eq_band_$idx")
                                )
                                val rounded = gain.roundToInt()
                                Text(
                                    text = if (rounded > 0) "+${rounded}dB" else "${rounded}dB",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.width(42.dp)
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onResetCustomEqBands,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .align(Alignment.End)
                                .testTag("studio_eq_reset_bands")
                        ) {
                            Text("Reset Bands", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("studio_speed_pitch_section"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Playback Speed & Pitch",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    speedOptions.forEach { spd ->
                        val isSelected = kotlin.math.abs(audioState.playbackSpeed - spd) < 0.03f
                        FilterChip(
                            selected = isSelected,
                            onClick = { onSetPlaybackSpeed(spd) },
                            label = { Text("${spd}x", maxLines = 1, softWrap = false) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("studio_speed_${(spd * 100).roundToInt()}")
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Pitch",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = String.format(Locale.US, "%.2fx", audioState.playbackPitch),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = audioState.playbackPitch,
                    onValueChange = { raw ->
                        val snapped = (raw * 20f).roundToInt() / 20f
                        onSetPlaybackPitch(snapped)
                    },
                    valueRange = 0.75f..1.25f,
                    steps = 9,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_pitch_slider")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Live Mic Voice Gain Boost",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "+${audioState.micGainBoostDb.roundToInt()} dB",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = audioState.micGainBoostDb,
                    onValueChange = onSetMicGainBoostDb,
                    valueRange = 0f..12f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_mic_gain_slider")
                )
            }

            AnimatedVisibility(
                visible = topologyMode == TopologyMode.HOST && hasConnectedPeers,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Allow Receivers to Start Broadcasts",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = allowReceiverStudioBroadcast,
                            onCheckedChange = onSetAllowReceiverBroadcast,
                            modifier = Modifier.testTag("studio_allow_receiver_broadcast_switch")
                        )
                    }
                }
            }
        }
    }
}

/**
 * Shared M3 ModalBottomSheet container for Studio Pro Tools.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudioProToolModalSheet(
    title: String,
    closeDescription: String,
    testTag: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 4.dp)
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = closeDescription)
                }
            }
            content()
        }
    }
}

/**
 * Casual 3-preset EQ strip (Flat, Bass, Vocal) on the main Studio surface.
 */
@Composable
fun StudioCasualEqPresetStrip(
    selectedPreset: AudioEqPreset,
    onSelectPreset: (AudioEqPreset) -> Unit
) {
    val casualPresets = remember {
        listOf(
            AudioEqPreset.FLAT to "Flat",
            AudioEqPreset.BASS_BOOST to "Bass",
            AudioEqPreset.VOCAL_CLARITY to "Vocal"
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("studio_casual_eq_strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        casualPresets.forEach { (preset, label) ->
            FilterChip(
                selected = selectedPreset == preset,
                onClick = { onSelectPreset(preset) },
                label = {
                    Text(
                        text = label,
                        maxLines = 1,
                        softWrap = false
                    )
                },
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("studio_casual_eq_${label.lowercase()}")
            )
        }
    }
}
