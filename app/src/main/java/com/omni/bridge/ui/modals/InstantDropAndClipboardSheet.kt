package com.omni.bridge.ui.modals

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omni.bridge.clipboard.ClipboardAndQuickShareUiState
import com.omni.bridge.clipboard.QuickShareUrlQrGenerator

/**
 * Responsive Centered Dialog for Connectionless & Peer-Linked Quick Share:
 * 1. Local HTTP & Embedded FTP Server over Wi-Fi / Hotspot with QR download link
 * 2. Direct Bluetooth OPP File Push without prior Bridge pairing
 * 3. Native Android App-to-App system share sheet integration
 * 4. Two-Way Clipboard Sync & History
 */
@Composable
fun InstantDropAndClipboardSheet(
    state: ClipboardAndQuickShareUiState,
    isLowBatteryGated: Boolean,
    hasConnectedPeers: Boolean = false,
    localIpv4: String? = null,
    webDropUrl: String? = null,
    lanHttpPortalEnabled: Boolean = false,
    onToggleLanHttpPortal: (Boolean) -> Unit = {},
    onDismiss: () -> Unit,
    onPickQuickShareFiles: (List<Uri>) -> Unit,
    onClearHostedQuickShare: () -> Unit,
    onToggleFtpServer: () -> Unit = {},
    onShareViaBluetoothOpp: (List<Uri>) -> Unit = {},
    onShareViaSystemApp: (List<Uri>, String?) -> Unit = { _, _ -> },
    onSendClipboardNow: (String?) -> Unit,
    onToggleAutoClipboardSync: (Boolean) -> Unit,
    onCopyHistoryItem: (String) -> Unit,
    developerDiagnosticsEnabled: Boolean = false,
    tempNearbyState: com.omni.bridge.transport.TempNearbyUiState = com.omni.bridge.transport.TempNearbyUiState(),
    onStartTempBroadcast: (com.omni.bridge.transport.TempBroadcastKind, String, String) -> Unit = { _, _, _ -> },
    onStopTempBroadcast: () -> Unit = {},
    onToggleTempReceive: (Boolean) -> Unit = {},
    onJoinTempBroadcast: (com.omni.bridge.transport.DiscoveredTempBroadcast, String) -> String? = { _, _ -> null },
    onLeaveTempGuestSession: () -> Unit = {},
    connectAttempt: com.omni.bridge.ConnectAttemptState? = null,
    onRefreshTempNearby: (() -> Unit)? = null,
    onCancelConnectAttempt: () -> Unit = onLeaveTempGuestSession,
    onDismissConnectBanner: () -> Unit = {}
) {
    val context = LocalContext.current
    var manualClipInput by remember { mutableStateOf("") }
    var showFtpQrInsteadOfHttp by remember { mutableStateOf(false) }
    var showProTools by remember { mutableStateOf(state.ftpServerState.isRunning) }

    val multiFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            showFtpQrInsteadOfHttp = false
            onPickQuickShareFiles(uris)
        }
    }

    val btOppFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onShareViaBluetoothOpp(uris)
        }
    }

    val systemAppFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onShareViaSystemApp(uris, manualClipInput.takeIf { it.isNotBlank() })
        }
    }

    val hasSelectedFiles = state.hostedQuickShareItems.isNotEmpty()

    val resolvedWebDropUrl = remember(
        lanHttpPortalEnabled,
        state.authenticatedWebDropHttpUrl,
        state.authenticatedWebDropUrl,
        webDropUrl,
        state.quickDropAccessKey
    ) {
        when {
            lanHttpPortalEnabled && state.authenticatedWebDropHttpUrl.isNotBlank() ->
                state.authenticatedWebDropHttpUrl
            state.authenticatedWebDropUrl.isNotBlank() ->
                state.authenticatedWebDropUrl
            !webDropUrl.isNullOrBlank() && state.quickDropAccessKey.isNotBlank() && !webDropUrl.contains("key=") ->
                "$webDropUrl?key=${state.quickDropAccessKey}"
            !webDropUrl.isNullOrBlank() -> webDropUrl
            else -> ""
        }
    }

    val activeQrUrl = remember(
        hasSelectedFiles,
        state.activeShareUrl,
        resolvedWebDropUrl,
        state.ftpServerState.isRunning,
        state.ftpServerState.ftpUrl,
        showFtpQrInsteadOfHttp,
        lanHttpPortalEnabled
    ) {
        when {
            showFtpQrInsteadOfHttp && state.ftpServerState.isRunning && state.ftpServerState.ftpUrl.isNotBlank() ->
                state.ftpServerState.ftpUrl
            lanHttpPortalEnabled && resolvedWebDropUrl.startsWith("http://") ->
                resolvedWebDropUrl
            hasSelectedFiles && state.activeShareUrl.isNotBlank() ->
                state.activeShareUrl
            hasSelectedFiles && resolvedWebDropUrl.isNotBlank() ->
                resolvedWebDropUrl
            state.ftpServerState.isRunning && state.ftpServerState.ftpUrl.isNotBlank() ->
                state.ftpServerState.ftpUrl
            resolvedWebDropUrl.isNotBlank() ->
                resolvedWebDropUrl
            else -> ""
        }
    }

    val qrBitmap = remember(activeQrUrl) {
        if (activeQrUrl.isNotBlank()) {
            QuickShareUrlQrGenerator.generateUrlQrBitmap(activeQrUrl, 480)
        } else {
            null
        }
    }

    val hostedUris = remember(state.hostedQuickShareItems) {
        state.hostedQuickShareItems.map { it.uri }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth()
                .widthIn(max = 430.dp)
                .heightIn(max = 660.dp)
                .testTag("quick_share_clipboard_sheet"),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Minimalist Header Row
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
                            imageVector = Icons.Default.Share,
                            contentDescription = "Quick Share",
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Quick Share",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (hasConnectedPeers) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            }
                        ) {
                            Text(
                                text = if (hasConnectedPeers) "Linked" else "Direct",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (hasConnectedPeers) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("quick_share_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Quick Share"
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 6.dp)
                ) {
                    // 0. Battery-Safe Opt-In Nearby Visibility (Quick Share Temp Connect)
                    item {
                        com.omni.bridge.ui.components.TempNearbyControlStrip(
                            state = tempNearbyState,
                            defaultKind = com.omni.bridge.transport.TempBroadcastKind.QUICK_SHARE,
                            onStartBroadcast = onStartTempBroadcast,
                            onStopBroadcast = onStopTempBroadcast,
                            onToggleReceive = onToggleTempReceive,
                            onJoinBroadcast = onJoinTempBroadcast,
                            onLeaveGuestSession = onLeaveTempGuestSession,
                            filterKinds = setOf(com.omni.bridge.transport.TempBroadcastKind.QUICK_SHARE),
                            connectAttempt = connectAttempt,
                            onRefresh = onRefreshTempNearby,
                            onCancelConnect = onCancelConnectAttempt,
                            onDismissConnectBanner = onDismissConnectBanner
                        )
                    }

                    // 1. Send Files Card
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (hasSelectedFiles) {
                                                "${state.hostedQuickShareItems.size} file(s) ready"
                                            } else {
                                                "Send Files"
                                            },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (hasSelectedFiles) {
                                            Text(
                                                text = state.hostedQuickShareItems.joinToString(", ") { it.fileName },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Button(
                                        onClick = { multiFilePicker.launch(arrayOf("*/*")) },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("quick_share_pick_files_button"),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_folder_open),
                                            contentDescription = "Pick files",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = if (hasSelectedFiles) "Change" else "Select Files",
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = {
                                            if (hostedUris.isNotEmpty()) {
                                                onShareViaBluetoothOpp(hostedUris)
                                            } else {
                                                btOppFilePicker.launch(arrayOf("*/*"))
                                            }
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("quick_share_bt_opp_button"),
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_bluetooth),
                                            contentDescription = "Bluetooth Push",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Bluetooth",
                                            style = MaterialTheme.typography.labelLarge,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            if (hostedUris.isNotEmpty() || manualClipInput.isNotBlank()) {
                                                onShareViaSystemApp(
                                                    hostedUris,
                                                    manualClipInput.takeIf { it.isNotBlank() }
                                                )
                                            } else {
                                                systemAppFilePicker.launch(arrayOf("*/*"))
                                            }
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("quick_share_system_app_button"),
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_ios_share),
                                            contentDescription = "App-to-App Share",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "More Apps",
                                            style = MaterialTheme.typography.labelLarge,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Web Drop QR Card
                    if (activeQrUrl.isNotBlank()) {
                        item {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("quick_share_web_drop_qr_card"),
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (qrBitmap != null) {
                                        Image(
                                            bitmap = qrBitmap.asImageBitmap(),
                                            contentDescription = "Web Drop QR",
                                            modifier = Modifier
                                                .size(96.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.qrLightCanvas)
                                                .padding(6.dp)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_qr_code_2),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = when {
                                                    activeQrUrl.startsWith("ftp://") -> "FTPS Endpoint"
                                                    activeQrUrl.startsWith("https://") -> "HTTPS Drop QR"
                                                    else -> "HTTP Drop QR"
                                                },
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            if (state.quickDropPin.isNotBlank()) {
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = MaterialTheme.colorScheme.secondaryContainer
                                                ) {
                                                    Text(
                                                        text = "PIN ${state.quickDropPin}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = activeQrUrl,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "LAN HTTP (iPhone)",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Switch(
                                                checked = lanHttpPortalEnabled,
                                                onCheckedChange = onToggleLanHttpPortal,
                                                modifier = Modifier.testTag("quick_share_lan_http_toggle")
                                            )
                                        }
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            TextButton(
                                                onClick = {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                    cm?.setPrimaryClip(ClipData.newPlainText("Share URL", activeQrUrl))
                                                },
                                                contentPadding = PaddingValues(0.dp)
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_content_copy),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text("Copy Link", maxLines = 1, softWrap = false)
                                            }
                                            AnimatedVisibility(
                                                visible = hasSelectedFiles,
                                                enter = fadeIn() + expandHorizontally(),
                                                exit = fadeOut() + shrinkHorizontally()
                                            ) {
                                                TextButton(
                                                    onClick = onClearHostedQuickShare,
                                                    contentPadding = PaddingValues(0.dp)
                                                ) {
                                                    Text("Clear Files", maxLines = 1, softWrap = false)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 3. Incoming Quick Share Offers
                    if (state.incomingQuickShareOffers.isNotEmpty()) {
                        item {
                            Text(
                                text = "Incoming Shares",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        items(state.incomingQuickShareOffers, key = { it.shareToken }) { offer ->
                            OutlinedCard(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = offer.fileName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = offer.sourceDeviceName.ifBlank { "Connected Peer" },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    FilledTonalButton(
                                        onClick = {
                                            val url = offer.downloadUrl
                                            if (url.isNotBlank()) {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        }
                                                    )
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_download),
                                            contentDescription = "Download",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("Save", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }

                    // 4. Two-Way Clipboard Sync
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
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
                                            painter = painterResource(R.drawable.ic_content_paste),
                                            contentDescription = "Clipboard Sync",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = "Pinned Clipboard",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = hasConnectedPeers,
                                        enter = fadeIn() + expandHorizontally(),
                                        exit = fadeOut() + shrinkHorizontally()
                                    ) {
                                        Switch(
                                            checked = state.autoSyncClipboard && !isLowBatteryGated,
                                            onCheckedChange = onToggleAutoClipboardSync,
                                            modifier = Modifier.testTag("clipboard_auto_sync_switch")
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = manualClipInput,
                                        onValueChange = { manualClipInput = it },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("clipboard_manual_input"),
                                        placeholder = {
                                            Text(
                                                text = "Text or device clipboard",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        singleLine = true,
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    AnimatedVisibility(
                                        visible = hasConnectedPeers || manualClipInput.isNotBlank(),
                                        enter = fadeIn() + expandHorizontally(),
                                        exit = fadeOut() + shrinkHorizontally()
                                    ) {
                                        Button(
                                            onClick = {
                                                val textToSend = manualClipInput.takeIf { it.isNotBlank() }
                                                if (hasConnectedPeers) {
                                                    onSendClipboardNow(textToSend)
                                                } else if (textToSend != null) {
                                                    onShareViaSystemApp(emptyList(), textToSend)
                                                } else {
                                                    onSendClipboardNow(null)
                                                }
                                                manualClipInput = ""
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                            modifier = Modifier.testTag("send_clipboard_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.Send,
                                                contentDescription = "Send Clipboard",
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                text = if (hasConnectedPeers) "Send" else "Share",
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }

                                state.recentClips.take(5).forEach { clip ->
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = clip.text,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = clip.sourceDeviceName,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                IconButton(onClick = { onCopyHistoryItem(clip.text) }) {
                                                    Icon(
                                                        painter = painterResource(R.drawable.ic_content_copy),
                                                        contentDescription = "Copy clip",
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                                IconButton(
                                                    onClick = { onShareViaSystemApp(emptyList(), clip.text) }
                                                ) {
                                                    Icon(
                                                        painter = painterResource(R.drawable.ic_ios_share),
                                                        contentDescription = "Share clip to app",
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 5. Developer Pro Tools (Host FTPS Server) — hidden unless Developer Diagnostics is enabled
                    if (developerDiagnosticsEnabled || state.ftpServerState.isRunning) {
                        item {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { showProTools = !showProTools }
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                            .testTag("quick_share_pro_tools_toggle"),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Developer FTPS Server",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Icon(
                                            painter = if (showProTools) painterResource(R.drawable.ic_expand_less) else painterResource(R.drawable.ic_expand_more),
                                            contentDescription = if (showProTools) "Collapse Developer Tools" else "Expand Developer Tools",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showProTools,
                                        enter = expandVertically() + fadeIn(),
                                        exit = shrinkVertically() + fadeOut()
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (state.ftpServerState.isRunning) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHigh
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Icon(
                                                        painter = painterResource(R.drawable.ic_dns),
                                                        contentDescription = "FTPS Server",
                                                        tint = if (state.ftpServerState.isRunning) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.onSurfaceVariant
                                                        },
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                    Text(
                                                        text = if (state.ftpServerState.isRunning) {
                                                            state.ftpServerState.ftpUrl
                                                        } else {
                                                            "Host FTPS Server (Port ${state.ftpServerState.listenPort})"
                                                        },
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontFamily = if (state.ftpServerState.isRunning) {
                                                            FontFamily.Monospace
                                                        } else {
                                                            FontFamily.Default
                                                        },
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                Spacer(Modifier.width(8.dp))
                                                FilledTonalButton(
                                                    onClick = {
                                                        val turningOn = !state.ftpServerState.isRunning
                                                        onToggleFtpServer()
                                                        showFtpQrInsteadOfHttp = turningOn
                                                    },
                                                    shape = RoundedCornerShape(999.dp),
                                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                    modifier = Modifier.testTag("quick_share_ftp_toggle_button")
                                                ) {
                                                    Text(
                                                        text = if (state.ftpServerState.isRunning) "Stop FTPS" else "Host FTPS Server",
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = FontWeight.Bold,
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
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
        }
    }
}
