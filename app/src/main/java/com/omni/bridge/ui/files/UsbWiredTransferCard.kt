package com.omni.bridge.ui.files

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omni.bridge.BridgeApplication
import com.omni.bridge.R
import com.omni.bridge.usb.UsbTransferCoordinator
import com.omni.bridge.usb.WiredUsbRoleMode
import java.util.Locale

@Composable
fun UsbWiredTransferCard(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coordinator = remember(context) {
        (context.applicationContext as? BridgeApplication)?.usbTransferCoordinator
    } ?: return

    val usbState by coordinator.state.collectAsStateWithLifecycle()
    var targetNcmHost by rememberSaveable { mutableStateOf("") }
    var showReceiveDialog by rememberSaveable { mutableStateOf(false) }
    var receiveFileName by rememberSaveable { mutableStateOf("") }
    var receiveExpectedMb by rememberSaveable { mutableStateOf("1024") }

    LaunchedEffect(coordinator) {
        coordinator.refreshRole()
    }

    val documentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            coordinator.sendUri(
                sourceUri = uri,
                targetNcmHost = targetNcmHost,
                ncmPort = UsbTransferCoordinator.DEFAULT_NCM_PORT
            )
        }
    }

    val badgeLabel = when {
        usbState.mode == WiredUsbRoleMode.USB_ETHERNET_NCM -> "USB NCM"
        usbState.mode == WiredUsbRoleMode.USB_HOST_AOA -> "AOA Host"
        usbState.mode == WiredUsbRoleMode.USB_ACCESSORY_AOA -> "AOA Device"
        usbState.isChargeOnlyCable -> "Charge-only"
        else -> "Disconnected"
    }
    val isLinkReady = usbState.mode != WiredUsbRoleMode.CHARGE_ONLY_OR_DISCONNECTED

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("usb_wired_transfer_card"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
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
                        painter = painterResource(R.drawable.ic_storage),
                        contentDescription = null,
                        tint = if (isLinkReady) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Wired USB",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = when {
                            isLinkReady -> MaterialTheme.colorScheme.primaryContainer
                            usbState.isChargeOnlyCable -> MaterialTheme.colorScheme.errorContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                isLinkReady -> MaterialTheme.colorScheme.onPrimaryContainer
                                usbState.isChargeOnlyCable -> MaterialTheme.colorScheme.onErrorContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { coordinator.refreshRole() },
                    modifier = Modifier.testTag("usb_refresh_role_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh USB status",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (usbState.mode == WiredUsbRoleMode.USB_ETHERNET_NCM) {
                OutlinedTextField(
                    value = targetNcmHost,
                    onValueChange = { targetNcmHost = it },
                    singleLine = true,
                    label = { Text("Peer USB IP") },
                    placeholder = { Text(usbState.ethernetAddresses.firstOrNull() ?: "192.168.42.129") },
                    enabled = !usbState.isTransferring,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("usb_ncm_peer_ip_input")
                )
            }

            AnimatedVisibility(
                visible = usbState.telemetry != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                val tel = usbState.telemetry
                if (tel != null) {
                    val progress = if (tel.totalBytes > 0L) {
                        (tel.bytesTransferred.toFloat() / tel.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                        )
                        val etaText = if (tel.etaSeconds >= 0L) "${tel.etaSeconds}s ETA" else "Calculating..."
                        Text(
                            text = String.format(
                                Locale.US,
                                "%.1f MB/s · avg %.1f MB/s · %s / %s · %s",
                                tel.instantMbPerSec,
                                tel.averageMbPerSec,
                                formatFileSizeBytes(tel.bytesTransferred),
                                formatFileSizeBytes(tel.totalBytes),
                                etaText
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            val notice = usbState.errorMessage ?: usbState.statusMessage
            if (!notice.isNullOrBlank()) {
                val isError = usbState.errorMessage != null
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isError) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { coordinator.clearMessages() }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss USB notice",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            if (usbState.isTransferring) {
                OutlinedButton(
                    onClick = { coordinator.cancelActive() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("usb_cancel_transfer_button")
                ) {
                    Text(if (usbState.isListening) "Stop Listening" else "Cancel Transfer")
                }
            } else if (isLinkReady) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { documentPicker.launch(arrayOf("*/*")) },
                        enabled = usbState.mode != WiredUsbRoleMode.USB_ETHERNET_NCM || targetNcmHost.isNotBlank(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("usb_send_file_button")
                    ) {
                        Text("Send File", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = { showReceiveDialog = true },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("usb_receive_file_button")
                    ) {
                        Text("Receive", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }

    if (showReceiveDialog) {
        AlertDialog(
            onDismissRequest = { showReceiveDialog = false },
            title = { Text("Receive over USB") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = receiveFileName,
                        onValueChange = { receiveFileName = it },
                        singleLine = true,
                        label = { Text("File name") },
                        placeholder = { Text("backup.tar") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = receiveExpectedMb,
                        onValueChange = { input -> receiveExpectedMb = input.filter { it.isDigit() } },
                        singleLine = true,
                        label = { Text("Expected size (MB)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (usbState.mode == WiredUsbRoleMode.USB_ETHERNET_NCM) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Port ${UsbTransferCoordinator.DEFAULT_NCM_PORT}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val sizeMb = receiveExpectedMb.toLongOrNull()?.coerceAtLeast(1L) ?: 1L
                        coordinator.startReceive(
                            fileName = receiveFileName,
                            expectedBytes = sizeMb * 1024L * 1024L,
                            ncmPort = UsbTransferCoordinator.DEFAULT_NCM_PORT
                        )
                        showReceiveDialog = false
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("usb_confirm_receive_button")
                ) {
                    Text("Start")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showReceiveDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}
