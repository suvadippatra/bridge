package com.omni.bridge.ui.studio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.StudioGroupSummary
import com.omni.bridge.StudioStreamType
import com.omni.bridge.cast.CastContentMode
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.cast.UniversalCastUiState
import com.omni.bridge.ui.cast.UniversalCastStudioCard

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudioCastBottomSheet(
    castState: UniversalCastUiState,
    peers: List<PeerDeviceState>,
    developerDiagnosticsEnabled: Boolean,
    isTempBroadcasting: Boolean,
    onDismiss: () -> Unit,
    onSelectProtocol: (CastProtocolType) -> Unit,
    onSelectContentMode: (CastContentMode) -> Unit,
    onToggleReceiverMode: (Boolean) -> Unit,
    onOpenCastReceiverFullScreen: () -> Unit,
    onAttachReceiverSurface: (android.view.Surface?) -> Unit,
    onStartDiscovery: () -> Unit,
    onStartCastSender: (String, Boolean) -> Unit,
    onStartAudioCast: () -> Unit,
    onStartCameraMicCast: (String) -> Unit,
    onStopCastSender: () -> Unit,
    onRequestPeerScreen: (String) -> Unit,
    onRespondCastConsent: (String, Boolean) -> Unit,
    onOpenRemoteScreenDialog: () -> Unit
) {
    val castSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = castSheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("studio_cast_bottom_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            UniversalCastStudioCard(
                castState = castState,
                connectedPeers = peers,
                developerDiagnosticsEnabled = developerDiagnosticsEnabled,
                isTempBroadcasting = isTempBroadcasting,
                onSelectProtocol = onSelectProtocol,
                onSelectContentMode = onSelectContentMode,
                onToggleReceiverMode = onToggleReceiverMode,
                onOpenCastReceiverFullScreen = {
                    onDismiss()
                    onOpenCastReceiverFullScreen()
                },
                onAttachReceiverSurface = onAttachReceiverSurface,
                onStartDiscovery = onStartDiscovery,
                onStartCastSender = { ip, desktop ->
                    onDismiss()
                    onStartCastSender(ip, desktop)
                },
                onStartAudioCast = {
                    onDismiss()
                    onStartAudioCast()
                },
                onStartCameraMicCast = { ip ->
                    onDismiss()
                    onStartCameraMicCast(ip)
                },
                onStopCastSender = onStopCastSender,
                onRequestPeerScreen = { ip ->
                    onDismiss()
                    onRequestPeerScreen(ip)
                },
                onRespondCastConsent = onRespondCastConsent,
                onOpenRemoteScreenDialog = {
                    onDismiss()
                    onOpenRemoteScreenDialog()
                },
                onClose = onDismiss
            )
        }
    }
}

@Composable
fun StudioCreateGroupDialog(
    pendingStreamAction: StudioStreamType?,
    groupNameDraft: String,
    usePasswordInDialog: Boolean,
    passwordDraftInDialog: String,
    onGroupNameChange: (String) -> Unit,
    onUsePasswordChange: (Boolean) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = when (pendingStreamAction) {
                    StudioStreamType.LOCAL_AUDIO, StudioStreamType.LOCAL_VIDEO -> "Sync Play Group"
                    StudioStreamType.LIVE_MIC -> "Live Mic Group"
                    StudioStreamType.SYSTEM_AUDIO -> "Cast Audio Group"
                    null -> "Group"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("create_join_group_dialog"),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = groupNameDraft,
                    onValueChange = onGroupNameChange,
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    label = { Text("Group Name") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("studio_group_name_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = !usePasswordInDialog,
                        onClick = { onUsePasswordChange(false) },
                        leadingIcon = {
                            Icon(
                                painterResource(R.drawable.ic_lock_open),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = {
                            Text("Open Group", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("group_access_all_devices_chip")
                    )
                    FilterChip(
                        selected = usePasswordInDialog,
                        onClick = { onUsePasswordChange(true) },
                        leadingIcon = {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = {
                            Text("Password", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("group_access_password_chip")
                    )
                }

                AnimatedVisibility(visible = usePasswordInDialog) {
                    OutlinedTextField(
                        value = passwordDraftInDialog,
                        onValueChange = onPasswordChange,
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        label = { Text("Group Password") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("studio_group_password_input")
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !usePasswordInDialog || passwordDraftInDialog.isNotBlank(),
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.testTag("confirm_create_group_button")
            ) {
                Text(if (pendingStreamAction != null) "Start" else "Create", maxLines = 1, softWrap = false)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", maxLines = 1, softWrap = false)
            }
        }
    )
}

@Composable
fun StudioJoinPasswordGroupDialog(
    targetGroup: StudioGroupSummary,
    passwordInput: String,
    onPasswordChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Join ${targetGroup.groupName}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Hosted by ${targetGroup.hostName}. Enter the group password:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = passwordInput,
                    onValueChange = onPasswordChange,
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    label = { Text("Group Password") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("incoming_invite_password_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = passwordInput.isNotBlank(),
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.testTag("accept_studio_invite_button")
            ) {
                Text("Unlock & Join")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("decline_studio_invite_button")
            ) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun StudioRenameGroupDialog(
    renameDraft: String,
    onRenameDraftChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Rename Group", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        },
        text = {
            OutlinedTextField(
                value = renameDraft,
                onValueChange = onRenameDraftChange,
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                label = { Text("New Group Name") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = RoundedCornerShape(999.dp)
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
