package com.omni.bridge.ui.audioaccessory

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.audioaccessory.AccessoryEqPreset
import com.omni.bridge.audioaccessory.AncMode
import com.omni.bridge.audioaccessory.AudioAccessoryConnectionState
import com.omni.bridge.audioaccessory.AudioAccessoryLiveState
import com.omni.bridge.audioaccessory.AudioFormFactor
import com.omni.bridge.audioaccessory.BatteryTelemetry
import com.omni.bridge.audioaccessory.ButtonConfigEntry
import com.omni.bridge.audioaccessory.MultipointHostStatus
import com.omni.bridge.audioaccessory.PairedHostDevice

/**
 * Minimalist, adaptive Bluetooth Audio Accessory control workspace supporting:
 * - Neckband single-unit vs TWS Tri-Unit (L / R / Case) telemetry
 * - Dynamic capability-gated ANC / Wind / Vocal Boost
 * - EQ Presets + 10-Band Graphic EQ + Spatial Audio + Dynamic Bass + Volume Enhancer
 * - Hardware Multipoint Dual-Device table with 1-tap Seamless Secondary Swap
 * - Button/Touch Remapping, Game Mode, Auto-Answer, Fit Test, Find Earbuds, and Generic BT fallback
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioAccessoryWorkspaceScreen(
    liveState: AudioAccessoryLiveState,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRefresh: () -> Unit,
    onSetAncMode: (AncMode) -> Unit,
    onToggleWindNoise: (Boolean) -> Unit,
    onToggleVocalBoost: (Boolean) -> Unit,
    onSelectEqPreset: (AccessoryEqPreset) -> Unit,
    onApplyCustom10BandEq: (List<Int>) -> Unit,
    onToggleSpatialAudio: (Boolean) -> Unit,
    onSetDynamicBass: (Boolean, Int) -> Unit,
    onToggleVolumeEnhancer: (Boolean) -> Unit,
    onToggleDualConnection: (Boolean) -> Unit,
    onRefreshPairedHosts: () -> Unit,
    onConnectSecondaryHost: (ByteArray) -> Unit,
    onDisconnectSecondaryHost: (ByteArray) -> Unit,
    onSwapSecondaryHost: (ByteArray, ByteArray) -> Unit,
    onUpdateControlMapping: (List<ButtonConfigEntry>) -> Unit,
    onToggleDualTouchGameMode: (Boolean) -> Unit,
    onToggleGameMode: (Boolean) -> Unit,
    onToggleAutoAnswer: (Boolean) -> Unit,
    onToggleFindMyPhone: (Boolean) -> Unit = {},
    onToggleInEarDetection: (Boolean) -> Unit = {},
    onStartFitTest: () -> Unit,
    onToggleFindEarbuds: (Boolean) -> Unit,
    onDismissFindMyPhone: () -> Unit,
    onOpenSystemMediaOutput: () -> Unit,
    onRenameAccessory: (String) -> Unit = {}
) {
    if (showBackButton) {
        BackHandler(onBack = onBack)
    }

    val isConnected = liveState.connectionState == AudioAccessoryConnectionState.CONNECTED
    val isConnecting = liveState.connectionState == AudioAccessoryConnectionState.CONNECTING ||
        liveState.connectionState == AudioAccessoryConnectionState.HANDSHAKING
    val caps = liveState.capabilities
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameDraft by remember(liveState.displayName) { mutableStateOf(liveState.displayName) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
        ) {
            com.omni.bridge.ui.components.SafeSubpageHeader(
                title = liveState.displayName,
                onBack = if (showBackButton) onBack else null,
                leadingPainter = if (liveState.formFactor == AudioFormFactor.TWS_EARBUDS) {
                    painterResource(R.drawable.ic_earbuds)
                } else {
                    painterResource(R.drawable.ic_headphones)
                },
                actions = {
                    IconButton(
                        onClick = {
                            renameDraft = liveState.displayName
                            showRenameDialog = true
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("accessory_rename_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Rename Accessory"
                        )
                    }
                    IconButton(
                        onClick = onRefresh,
                        enabled = isConnected && !isConnecting,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("accessory_refresh_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Telemetry"
                        )
                    }
                }
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("audio_accessory_workspace_list"),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {

            // Status + Battery Hero Strip
            item {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("accessory_hero_card")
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (isConnected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    }
                                ) {
                                    Text(
                                        text = liveState.connectionState.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isConnected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer
                                ) {
                                    Text(
                                        text = liveState.adapterLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }

                            when {
                                isConnected -> {
                                    OutlinedButton(
                                        onClick = onDisconnect,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("accessory_disconnect_btn")
                                    ) {
                                        Text("Disconnect", maxLines = 1)
                                    }
                                }
                                isConnecting -> {
                                    OutlinedButton(
                                        onClick = onDisconnect,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("accessory_cancel_connect_btn")
                                    ) {
                                        Text("Cancel", maxLines = 1)
                                    }
                                }
                                else -> {
                                    Button(
                                        onClick = onConnect,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("accessory_connect_btn")
                                    ) {
                                        Text("Connect", maxLines = 1)
                                    }
                                }
                            }
                        }

                        if (isConnected && liveState.battery != BatteryTelemetry.Unknown) {
                            BatteryStrip(liveState.battery)
                        }

                        if (isConnected && !liveState.isVendorControlSupported) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("accessory_vendor_offline_banner")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = liveState.vendorUnsupportedNotice ?: "Control channel offline",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    TextButton(
                                        onClick = onRefresh,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("accessory_retry_vendor_control_btn")
                                    ) {
                                        Text("Retry", maxLines = 1)
                                    }
                                }
                            }
                        }

                        if (liveState.lastError != null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = liveState.lastError.orEmpty(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }

                        if (liveState.isFindPhoneRinging) {
                            Button(
                                onClick = onDismissFindMyPhone,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("accessory_stop_find_phone_btn")
                            ) {
                                Icon(painterResource(R.drawable.ic_notifications_active), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Stop Find My Phone Ring")
                            }
                        }
                    }
                }
            }

            if (!isConnected) {
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("accessory_disconnected_gate_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_bluetooth_connected),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                            Text(
                                text = "Connect headset to use controls",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            val showVendorAdvanced = isConnected && (
                caps.supportsAnc || caps.supportsEqPresets || caps.supportsCustom10BandEq ||
                    caps.supportsSpatialAudio || caps.supportsDynamicBass || caps.supportsVolumeEnhancer ||
                    caps.supportsMultipointTable || caps.supportsButtonRemap || caps.supportsTouchRemap ||
                    caps.supportsDualTouchHold || caps.supportsGameMode || caps.supportsAutoAnswer ||
                    caps.supportsInEarDetection || caps.supportsFindMyPhone || caps.supportsFitTest ||
                    caps.supportsFindEarbuds
                )

            // Noise Control Card (3-Mode Selector + Contextual ANC Intensity Row)
            if (showVendorAdvanced && caps.supportsAnc) {
                item {
                    val isAncActive = liveState.ancMode == AncMode.DEEP ||
                        liveState.ancMode == AncMode.MODERATE ||
                        liveState.ancMode == AncMode.LIGHT ||
                        liveState.ancMode == AncMode.SMART
                    var lastAncLevel by remember(liveState.macAddress) {
                        mutableStateOf(if (isAncActive) liveState.ancMode else AncMode.DEEP)
                    }
                    LaunchedEffect(liveState.ancMode) {
                        if (isAncActive) lastAncLevel = liveState.ancMode
                    }

                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("accessory_anc_card")
                    ) {
                        val ancControlsEnabled = liveState.isVendorControlSupported && !liveState.isAncSwitchPending
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Noise Control",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                if (liveState.isAncSwitchPending) {
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .size(16.dp)
                                            .testTag("accessory_anc_pending_indicator"),
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChip(
                                    selected = isAncActive,
                                    enabled = ancControlsEnabled,
                                    onClick = { onSetAncMode(lastAncLevel) },
                                    label = { Text("ANC On", maxLines = 1, softWrap = false) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("accessory_anc_mode_on")
                                )
                                FilterChip(
                                    selected = liveState.ancMode == AncMode.TRANSPARENCY,
                                    enabled = ancControlsEnabled,
                                    onClick = { onSetAncMode(AncMode.TRANSPARENCY) },
                                    label = { Text("Transparency", maxLines = 1, softWrap = false) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("accessory_anc_transparency")
                                )
                                FilterChip(
                                    selected = liveState.ancMode == AncMode.OFF,
                                    enabled = ancControlsEnabled,
                                    onClick = { onSetAncMode(AncMode.OFF) },
                                    label = { Text("Normal", maxLines = 1, softWrap = false) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("accessory_anc_off")
                                )
                            }
                            if (isAncActive) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val ancLevels = listOf(
                                        AncMode.DEEP to "Max",
                                        AncMode.MODERATE to "Moderate",
                                        AncMode.LIGHT to "Mild",
                                        AncMode.SMART to "Smart"
                                    )
                                    ancLevels.forEach { (level, label) ->
                                        FilterChip(
                                            selected = liveState.ancMode == level,
                                            enabled = ancControlsEnabled,
                                            onClick = { onSetAncMode(level) },
                                            label = { Text(label, maxLines = 1, softWrap = false) },
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.testTag("accessory_anc_${level.name.lowercase()}")
                                        )
                                    }
                                }
                            }
                            if (caps.supportsWindNoiseReduction) {
                                MinimalToggleRow(
                                    label = "Wind Noise Reduction",
                                    checked = liveState.windNoiseReduction,
                                    testTag = "accessory_wind_noise_switch",
                                    onCheckedChange = onToggleWindNoise
                                )
                            }
                            if (caps.supportsVocalBoost) {
                                MinimalToggleRow(
                                    label = "Vocal Enhancement",
                                    checked = liveState.vocalBoost,
                                    testTag = "accessory_vocal_boost_switch",
                                    onCheckedChange = onToggleVocalBoost
                                )
                            }
                        }
                    }
                }
            }

            // Dedicated Spatial Audio & Game Mode Card
            if (showVendorAdvanced && (caps.supportsSpatialAudio || caps.supportsGameMode)) {
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("accessory_spatial_game_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Spatial Audio & Game Mode",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            if (caps.supportsSpatialAudio) {
                                MinimalToggleRow(
                                    label = "360° Spatial Audio",
                                    checked = liveState.spatialAudioEnabled,
                                    testTag = "accessory_spatial_audio_switch",
                                    onCheckedChange = onToggleSpatialAudio
                                )
                            }
                            if (caps.supportsGameMode) {
                                MinimalToggleRow(
                                    label = "Game Mode (Low Latency)",
                                    checked = liveState.gameModeEnabled,
                                    testTag = "accessory_game_mode_switch",
                                    onCheckedChange = onToggleGameMode
                                )
                            }
                        }
                    }
                }
            }

            // Equalizer + Sound Effects Card (only rendered when hardware vendor protocol confirms support)
            if (showVendorAdvanced && (caps.supportsEqPresets || caps.supportsCustom10BandEq ||
                caps.supportsDynamicBass || caps.supportsVolumeEnhancer)
            ) {
                item {
                    AudioAccessoryEqualizerCard(
                        liveState = liveState,
                        onSelectEqPreset = onSelectEqPreset,
                        onApplyCustom10BandEq = onApplyCustom10BandEq,
                        onSetDynamicBass = onSetDynamicBass,
                        onToggleVolumeEnhancer = onToggleVolumeEnhancer
                    )
                }
            }

            // Multipoint Dual-Device Card
            if (showVendorAdvanced && caps.supportsMultipointTable) {
                item {
                    MultipointDualDeviceCard(
                        dualEnabled = liveState.dualConnectionEnabled,
                        hosts = liveState.pairedHostDevices,
                        onToggleDualConnection = onToggleDualConnection,
                        onRefresh = onRefreshPairedHosts,
                        onConnectHost = onConnectSecondaryHost,
                        onDisconnectHost = onDisconnectSecondaryHost,
                        onSwapSecondaryHost = onSwapSecondaryHost
                    )
                }
            }

            // Controls & Gestures Card
            if (showVendorAdvanced && (caps.supportsButtonRemap || caps.supportsTouchRemap || caps.supportsDualTouchHold)) {
                item {
                    AudioAccessoryGesturesCard(
                        liveState = liveState,
                        onUpdateControlMapping = onUpdateControlMapping,
                        onToggleDualTouchGameMode = onToggleDualTouchGameMode
                    )
                }
            }

            // Utilities Card (Auto-Answer, In-Ear Detection, Find My Phone, Fit Test, Find Earbuds)
            if (showVendorAdvanced && (caps.supportsAutoAnswer || caps.supportsInEarDetection ||
                caps.supportsFindMyPhone || caps.supportsFitTest || caps.supportsFindEarbuds)
            ) {
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("accessory_utilities_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Utilities",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            if (caps.supportsInEarDetection) {
                                MinimalToggleRow(
                                    label = "In-Ear Detection",
                                    checked = liveState.inEarDetectionEnabled,
                                    testTag = "accessory_in_ear_detection_switch",
                                    onCheckedChange = onToggleInEarDetection
                                )
                            }
                            if (caps.supportsAutoAnswer) {
                                MinimalToggleRow(
                                    label = "Magnetic Auto-Answer",
                                    checked = liveState.autoAnswerEnabled,
                                    testTag = "accessory_auto_answer_switch",
                                    onCheckedChange = onToggleAutoAnswer
                                )
                            }
                            if (caps.supportsFindMyPhone) {
                                MinimalToggleRow(
                                    label = "Find My Phone Trigger",
                                    checked = liveState.findMyPhoneEnabled,
                                    testTag = "accessory_find_phone_switch",
                                    onCheckedChange = onToggleFindMyPhone
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (caps.supportsFitTest) {
                                    FilledTonalButton(
                                        onClick = onStartFitTest,
                                        enabled = !liveState.isFitTestRunning,
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("accessory_fit_test_btn")
                                    ) {
                                        Text(
                                            text = if (liveState.isFitTestRunning) "Testing..." else "Fit Test",
                                            maxLines = 1
                                        )
                                    }
                                }
                                if (caps.supportsFindEarbuds) {
                                    Button(
                                        onClick = { onToggleFindEarbuds(!liveState.isFindBudsActive) },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("accessory_find_buds_btn")
                                    ) {
                                        Text(
                                            text = if (liveState.isFindBudsActive) "Stop Ring" else "Find Buds",
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                            liveState.fitTestResult?.let { fit ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FitBadge(label = "L: ${if (fit.leftGoodSeal) "Good Fit" else "Adjust"}", good = fit.leftGoodSeal)
                                    FitBadge(label = "R: ${if (fit.rightGoodSeal) "Good Fit" else "Adjust"}", good = fit.rightGoodSeal)
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        if (showRenameDialog) {
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                title = { Text("Rename Accessory") },
                text = {
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it.take(40) },
                        label = { Text("Display Name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("accessory_rename_input")
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val trimmed = renameDraft.trim()
                            if (trimmed.isNotEmpty()) {
                                onRenameAccessory(trimmed)
                            }
                            showRenameDialog = false
                        },
                        enabled = renameDraft.isNotBlank(),
                        modifier = Modifier.testTag("accessory_rename_save")
                    ) {
                        Text("Save")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRenameDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun BatteryStrip(battery: BatteryTelemetry) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when (battery) {
            is BatteryTelemetry.SingleUnit -> {
                BatteryPill(
                    label = if (battery.isCharging) "Battery ${battery.levelPercent}% ⚡" else "Battery ${battery.levelPercent}%",
                    modifier = Modifier.weight(1f)
                )
            }
            is BatteryTelemetry.TriUnit -> {
                BatteryPill(
                    label = "L ${battery.leftPercent?.let { "$it%" } ?: "--"}${if (battery.leftCharging) " ⚡" else ""}",
                    modifier = Modifier.weight(1f)
                )
                BatteryPill(
                    label = "R ${battery.rightPercent?.let { "$it%" } ?: "--"}${if (battery.rightCharging) " ⚡" else ""}",
                    modifier = Modifier.weight(1f)
                )
                BatteryPill(
                    label = "Case ${battery.casePercent?.let { "$it%" } ?: "--"}${if (battery.caseCharging) " ⚡" else ""}",
                    modifier = Modifier.weight(1f)
                )
            }
            BatteryTelemetry.Unknown -> {
                BatteryPill(label = "Battery --%", modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun BatteryPill(label: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_battery_charging_full),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun MultipointDualDeviceCard(
    dualEnabled: Boolean,
    hosts: List<PairedHostDevice>,
    onToggleDualConnection: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onConnectHost: (ByteArray) -> Unit,
    onDisconnectHost: (ByteArray) -> Unit,
    onSwapSecondaryHost: (ByteArray, ByteArray) -> Unit
) {
    val activeSecondary = hosts.firstOrNull { it.status == MultipointHostStatus.CONNECTED }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("accessory_multipoint_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_devices), contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = "Dual-Device Connection",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("accessory_multipoint_refresh")
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh Multipoint")
                }
            }

            MinimalToggleRow(
                label = "Multipoint Active",
                checked = dualEnabled,
                testTag = "accessory_dual_connection_switch",
                onCheckedChange = onToggleDualConnection
            )

            hosts.forEach { host ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = host.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = host.status.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        when (host.status) {
                            MultipointHostStatus.THIS_DEVICE -> {
                                OutlinedButton(
                                    onClick = { onDisconnectHost(host.macBytes) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("multipoint_disconnect_this_device")
                                ) {
                                    Text("Disconnect", maxLines = 1, softWrap = false)
                                }
                            }
                            MultipointHostStatus.CONNECTED -> {
                                OutlinedButton(
                                    onClick = { onDisconnectHost(host.macBytes) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("multipoint_disconnect_${host.macFormatted}")
                                ) {
                                    Text("Disconnect", maxLines = 1, softWrap = false)
                                }
                            }
                            MultipointHostStatus.NOT_CONNECTED -> {
                                FilledTonalButton(
                                    onClick = {
                                        if (activeSecondary != null) {
                                            onSwapSecondaryHost(activeSecondary.macBytes, host.macBytes)
                                        } else {
                                            onConnectHost(host.macBytes)
                                        }
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("multipoint_swap_${host.macFormatted}")
                                ) {
                                    if (activeSecondary != null) {
                                        Icon(painterResource(R.drawable.ic_swap_horiz), contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Swap", maxLines = 1)
                                    } else {
                                        Text("Connect", maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FitBadge(label: String, good: Boolean) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (good) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = if (good) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

