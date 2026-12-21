package com.omni.bridge.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.ConnectAttemptState
import com.omni.bridge.R
import com.omni.bridge.transport.DiscoveredTempBroadcast
import com.omni.bridge.transport.TempBroadcastKind
import com.omni.bridge.transport.TempNearbyUiState
import com.omni.bridge.ui.modals.ConnectAttemptProgressBanner

/**
 * Compact battery-safe opt-in Nearby Temp Broadcast & Receive pill bar.
 * Both toggles default to OFF; zero subtitle clutter.
 */
@Composable
fun TempNearbyControlStrip(
    state: TempNearbyUiState,
    defaultKind: TempBroadcastKind,
    onStartBroadcast: (TempBroadcastKind, String, String) -> Unit,
    onStopBroadcast: () -> Unit,
    onToggleReceive: (Boolean) -> Unit,
    onJoinBroadcast: (DiscoveredTempBroadcast, String) -> String?,
    onLeaveGuestSession: () -> Unit,
    filterKinds: Set<TempBroadcastKind>? = null,
    connectAttempt: ConnectAttemptState? = null,
    onRefresh: (() -> Unit)? = null,
    onCancelConnect: () -> Unit = onLeaveGuestSession,
    onDismissConnectBanner: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showSetupDialog by remember { mutableStateOf(false) }
    var passcodeTarget by remember { mutableStateOf<DiscoveredTempBroadcast?>(null) }
    var passcodeError by remember { mutableStateOf<String?>(null) }

    val visibleBroadcasts = remember(state.discoveredBroadcasts, filterKinds) {
        if (filterKinds == null) state.discoveredBroadcasts
        else state.discoveredBroadcasts.filter { filterKinds.contains(it.kind) }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("temp_nearby_control_strip"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.isBroadcasting) {
                Button(
                    onClick = onStopBroadcast,
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("temp_broadcast_toggle_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_radar),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (state.passcodeEnabled) "Broadcasting · Lock" else "Broadcasting",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                FilledTonalButton(
                    onClick = { showSetupDialog = true },
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("temp_broadcast_toggle_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_radar),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Broadcast Nearby",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (state.isReceiving) {
                Button(
                    onClick = { onToggleReceive(false) },
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("temp_receive_toggle_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_graphic_eq),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (visibleBroadcasts.isNotEmpty()) {
                            "Receiving (${visibleBroadcasts.size})"
                        } else {
                            "Receiving"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                FilledTonalButton(
                    onClick = { onToggleReceive(true) },
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("temp_receive_toggle_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_graphic_eq),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Receive Nearby",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (onRefresh != null && state.isReceiving) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("temp_nearby_refresh_button")
                ) {
                    if (state.isJoiningDirectGroup) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh nearby broadcasts"
                        )
                    }
                }
            }
        }

        ConnectAttemptProgressBanner(
            attempt = connectAttempt,
            onCancel = onCancelConnect,
            onDismiss = onDismissConnectBanner
        )

        // Active Temp Guest Session pill
        val guest = state.activeGuestSession
        AnimatedVisibility(
            visible = guest != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            if (guest != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("temp_active_guest_pill")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${guest.hostName} · ${guest.kind.label}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (state.isJoiningDirectGroup) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                Text(
                                    text = if (state.isJoiningDirectGroup) "Connecting Wi-Fi Direct..." else "Temp Guest",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                )
                            }
                        }
                        TextButton(
                            onClick = onLeaveGuestSession,
                            modifier = Modifier.testTag("temp_leave_guest_button")
                        ) {
                            Text("Leave", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Compact multi-channel scanning status pill while Receive Nearby is ON and searching
        AnimatedVisibility(
            visible = state.isReceiving && visibleBroadcasts.isEmpty(),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("temp_scanning_status_pill")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Scanning BLE · Wi-Fi Direct · LAN",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Discovered Nearby Broadcasts Tray (shown only when Receive Nearby is ON and signals exist)
        AnimatedVisibility(
            visible = state.isReceiving && visibleBroadcasts.isNotEmpty(),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("temp_discovered_broadcasts_tray"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                visibleBroadcasts.forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("temp_broadcast_item_${item.sessionId}")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = when (item.kind) {
                                        TempBroadcastKind.SYNC_PLAY -> rememberVectorPainter(Icons.Default.PlayArrow)
                                        TempBroadcastKind.AUDIO_SHARE -> painterResource(R.drawable.ic_graphic_eq)
                                        TempBroadcastKind.STUDIO_GROUP -> painterResource(R.drawable.ic_speaker_group)
                                        TempBroadcastKind.QUICK_SHARE -> rememberVectorPainter(Icons.Default.Share)
                                        TempBroadcastKind.CAST_STREAM -> painterResource(R.drawable.ic_cast)
                                    },
                                    contentDescription = item.kind.label,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = item.senderName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (item.requiresPasscode) {
                                            Icon(
                                                imageVector = Icons.Default.Lock,
                                                contentDescription = "Passcode protected",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${item.kind.label} · ${item.sourceChannel}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = {
                                    if (item.requiresPasscode) {
                                        passcodeError = null
                                        passcodeTarget = item
                                    } else {
                                        onJoinBroadcast(item, "")
                                    }
                                },
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("temp_join_button_${item.sessionId}")
                            ) {
                                Text("Join", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSetupDialog) {
        TempBroadcastSetupDialog(
            initialKind = defaultKind,
            onDismiss = { showSetupDialog = false },
            onStart = { kind, title, passcode ->
                showSetupDialog = false
                onStartBroadcast(kind, title, passcode)
            }
        )
    }

    val target = passcodeTarget
    if (target != null) {
        TempBroadcastPasscodeDialog(
            broadcast = target,
            errorText = passcodeError,
            onDismiss = {
                passcodeTarget = null
                passcodeError = null
            },
            onSubmit = { entered ->
                val err = onJoinBroadcast(target, entered)
                if (err == null) {
                    passcodeTarget = null
                    passcodeError = null
                } else {
                    passcodeError = err
                }
            }
        )
    }
}

@Composable
private fun TempBroadcastSetupDialog(
    initialKind: TempBroadcastKind,
    onDismiss: () -> Unit,
    onStart: (TempBroadcastKind, String, String) -> Unit
) {
    var selectedKind by remember { mutableStateOf(initialKind) }
    var usePasscode by remember { mutableStateOf(false) }
    var passcodeDraft by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("temp_broadcast_setup_dialog"),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Nearby Broadcast",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Close")
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(TempBroadcastKind.SYNC_PLAY, TempBroadcastKind.AUDIO_SHARE).forEach { kind ->
                            FilterChip(
                                selected = selectedKind == kind,
                                onClick = { selectedKind = kind },
                                label = {
                                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        Text(kind.label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                },
                                modifier = Modifier.weight(1f).height(48.dp)
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(TempBroadcastKind.STUDIO_GROUP, TempBroadcastKind.QUICK_SHARE).forEach { kind ->
                            FilterChip(
                                selected = selectedKind == kind,
                                onClick = { selectedKind = kind },
                                label = {
                                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        Text(kind.label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                },
                                modifier = Modifier.weight(1f).height(48.dp)
                            )
                        }
                    }
                    FilterChip(
                        selected = selectedKind == TempBroadcastKind.CAST_STREAM,
                        onClick = { selectedKind = TempBroadcastKind.CAST_STREAM },
                        label = {
                            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text(TempBroadcastKind.CAST_STREAM.label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Require Passcode",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Switch(
                        checked = usePasscode,
                        onCheckedChange = { usePasscode = it },
                        modifier = Modifier.testTag("temp_broadcast_passcode_switch")
                    )
                }

                if (usePasscode) {
                    OutlinedTextField(
                        value = passcodeDraft,
                        onValueChange = { if (it.length <= 8) passcodeDraft = it },
                        label = { Text("Passcode") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("temp_broadcast_passcode_input")
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val code = if (usePasscode) passcodeDraft.trim() else ""
                    onStart(selectedKind, selectedKind.label, code)
                },
                enabled = !usePasscode || passcodeDraft.trim().length >= 4,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("temp_broadcast_start_confirm")
            ) {
                Text("Start", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.height(48.dp)) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun TempBroadcastPasscodeDialog(
    broadcast: DiscoveredTempBroadcast,
    errorText: String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("temp_broadcast_join_passcode_dialog"),
        title = {
            Text(
                text = "Join ${broadcast.senderName}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { if (it.length <= 8) input = it },
                    label = { Text("Passcode") },
                    singleLine = true,
                    isError = errorText != null,
                    supportingText = errorText?.let { err -> { Text(err) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("temp_join_passcode_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(input) },
                enabled = input.isNotBlank(),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("temp_join_passcode_confirm")
            ) {
                Text("Join", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.height(48.dp)) {
                Text("Cancel")
            }
        }
    )
}
