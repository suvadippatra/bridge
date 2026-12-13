package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.view.TextureView
import androidx.compose.ui.graphics.asImageBitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.omni.bridge.ControlPacket
import com.omni.bridge.PacketCodec
import com.omni.bridge.QrTransportMode
import com.omni.bridge.TopologyMode
import com.omni.bridge.WifiDirectQrPairingManager
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors

/**
 * Strict role-based minimalist QR Pairing Modal:
 * - HOST / SIMULTANEOUS: directly shows the Host's Bluetooth or Wi-Fi QR code.
 * - RECEIVER: directly opens the live camera QR scanner automatically.
 */
@Composable
fun QrPairingModal(
    localPayload: ControlPacket.QrPairingPayload,
    isScanningCamera: Boolean,
    scanStatus: String,
    onStartCameraScan: () -> Unit,
    onStopCameraScan: () -> Unit,
    onConnectFromQrPayload: (ControlPacket.QrPairingPayload) -> Unit,
    onDismiss: () -> Unit,
    onPrepareWifiDirectQrGroup: () -> Unit = {},
    onPrepareBluetoothQrHost: () -> Unit = {},
    onBindPreviewTextureView: (TextureView) -> Unit = {},
    onRotateCameraPreview: () -> Unit = {},
    previewFrameBitmap: Bitmap? = null,
    initialTransportMode: QrTransportMode = localPayload.qrTransportMode,
    selectedRole: TopologyMode = localPayload.topologyMode,
    onConnectByIp: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    var isScannerMode by remember(selectedRole) {
        mutableStateOf(selectedRole == TopologyMode.RECEIVER)
    }
    var permissionDenied by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var isBtDiscoverable by remember {
        mutableStateOf(readIsBluetoothDiscoverable(context))
    }
    var promptedDiscoverableInModal by remember { mutableStateOf(false) }
    var wifiQrWaitTimedOut by remember(initialTransportMode, isScannerMode) { mutableStateOf(false) }
    var showProTools by remember { mutableStateOf(false) }
    var manualIpInput by remember { mutableStateOf("") }

    val btDiscoverableLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        isBtDiscoverable = result.resultCode > 0 || readIsBluetoothDiscoverable(context)
    }

    val requestBtDiscoverable: () -> Unit = {
        runCatching {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
            }
            btDiscoverableLauncher.launch(intent)
        }
    }

    val effectivePayload = remember(localPayload, initialTransportMode, selectedRole) {
        val code6 = localPayload.verificationCode6Digit.ifBlank {
            PacketCodec.computeSixDigitVerificationCode(
                deviceIdA = localPayload.deviceId,
                deviceIdB = "QR",
                nonceA = localPayload.sessionAuthToken.ifBlank { "SYNC" },
                nonceB = initialTransportMode.name
            )
        }
        localPayload.copy(
            topologyMode = selectedRole,
            qrTransportMode = initialTransportMode,
            btMac = if (initialTransportMode == QrTransportMode.BLUETOOTH) localPayload.btMac else "",
            lanIpv4 = localPayload.lanIpv4.ifBlank { localPayload.lastKnownIp.orEmpty() },
            verificationCode6Digit = code6
        )
    }

    val isPreparingWifiQr = !isScannerMode &&
        initialTransportMode == QrTransportMode.WIFI &&
        effectivePayload.wifiDirectSsid.isBlank() &&
        effectivePayload.lanIpv4.isBlank() &&
        !wifiQrWaitTimedOut

    val qrBitmap = remember(effectivePayload) {
        WifiDirectQrPairingManager.generateQrImageBitmap(effectivePayload, sizePx = 512)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            permissionDenied = false
            feedbackMessage = null
            onStartCameraScan()
        } else {
            permissionDenied = true
            feedbackMessage = "Camera permission required to scan QR."
        }
    }

    LaunchedEffect(isScannerMode, initialTransportMode) {
        if (!isScannerMode) {
            onStopCameraScan()
            if (initialTransportMode == QrTransportMode.WIFI) {
                onPrepareWifiDirectQrGroup()
                kotlinx.coroutines.delay(5_000L)
                wifiQrWaitTimedOut = true
            } else {
                onPrepareBluetoothQrHost()
                val currentlyDiscoverable = readIsBluetoothDiscoverable(context)
                isBtDiscoverable = currentlyDiscoverable
                if (!currentlyDiscoverable && !promptedDiscoverableInModal) {
                    promptedDiscoverableInModal = true
                    requestBtDiscoverable()
                }
            }
        } else {
            val hasCameraPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCameraPerm) {
                permissionDenied = false
                onStartCameraScan()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onStopCameraScan()
        }
    }

    Dialog(
        onDismissRequest = {
            onStopCameraScan()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 20.dp)
                .widthIn(max = 420.dp)
                .testTag("qr_pairing_modal"),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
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
                            painter = if (initialTransportMode == QrTransportMode.BLUETOOTH) {
                                painterResource(R.drawable.ic_bluetooth)
                            } else {
                                painterResource(R.drawable.ic_wifi)
                            },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        val titlePrefix = if (isScannerMode) "Scan" else "Show"
                        val transportTitle = if (initialTransportMode == QrTransportMode.BLUETOOTH) "Bluetooth QR" else "Wi-Fi QR"
                        Text(
                            text = "$titlePrefix $transportTitle",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = {
                            onStopCameraScan()
                            onDismiss()
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("qr_modal_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close QR Modal"
                        )
                    }
                }

                // Segmented Show QR | Scan QR switcher so either phone can show or scan
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val showSelected = !isScannerMode
                        Surface(
                            onClick = { isScannerMode = false },
                            shape = RoundedCornerShape(999.dp),
                            color = if (showSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .testTag("qr_tab_show_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "Show QR",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = if (showSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        val scanSelected = isScannerMode
                        Surface(
                            onClick = { isScannerMode = true },
                            shape = RoundedCornerShape(999.dp),
                            color = if (scanSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp)
                                .testTag("qr_tab_scan_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "Scan QR",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = if (scanSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                if (!isScannerMode) {
                    ShowMinimalQrTabContent(
                        localPayload = effectivePayload,
                        qrBitmap = qrBitmap,
                        isPreparingWifiQr = isPreparingWifiQr,
                        isBluetoothMode = initialTransportMode == QrTransportMode.BLUETOOTH,
                        isBtDiscoverable = isBtDiscoverable,
                        onRequestBtDiscoverable = requestBtDiscoverable
                    )
                } else {
                    ScanMinimalQrTabContent(
                        isScanningCamera = isScanningCamera,
                        scanStatus = scanStatus,
                        permissionDenied = permissionDenied,
                        onRetryCameraPermission = {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onStopCameraScan = {
                            onStopCameraScan()
                            onDismiss()
                        },
                        onBindPreviewTextureView = onBindPreviewTextureView,
                        onRotateCameraPreview = onRotateCameraPreview,
                        previewFrameBitmap = previewFrameBitmap
                    )
                }

                feedbackMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                // Expandable Pro Tools -> Connect by IP
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showProTools = !showProTools }
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("qr_pro_tools_toggle"),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Pro Tools -> Connect by IP",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Icon(
                                painter = if (showProTools) painterResource(R.drawable.ic_expand_less) else painterResource(R.drawable.ic_expand_more),
                                contentDescription = if (showProTools) "Collapse Pro Tools" else "Expand Pro Tools",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        AnimatedVisibility(
                            visible = showProTools,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = manualIpInput,
                                    onValueChange = { manualIpInput = it },
                                    placeholder = { Text("192.168.1.42") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("qr_manual_ip_input")
                                )
                                Button(
                                    onClick = {
                                        val ip = manualIpInput.trim()
                                        if (ip.isNotEmpty()) {
                                            if (onConnectByIp != null) {
                                                onConnectByIp(ip)
                                            } else {
                                                onConnectFromQrPayload(
                                                    localPayload.copy(
                                                        lanIpv4 = ip,
                                                        qrTransportMode = QrTransportMode.WIFI
                                                    )
                                                )
                                            }
                                        }
                                    },
                                    enabled = manualIpInput.isNotBlank(),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("qr_manual_ip_connect_button")
                                ) {
                                    Text("Connect", maxLines = 1, softWrap = false)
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
private fun ShowMinimalQrTabContent(
    localPayload: ControlPacket.QrPairingPayload,
    qrBitmap: androidx.compose.ui.graphics.ImageBitmap,
    isPreparingWifiQr: Boolean = false,
    isBluetoothMode: Boolean = false,
    isBtDiscoverable: Boolean = true,
    onRequestBtDiscoverable: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(236.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(
                    if (isPreparingWifiQr) {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    } else {
                        LocalBridgeSemanticColors.current.qrLightCanvas
                    }
                )
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f),
                    shape = RoundedCornerShape(20.dp)
                )
                .padding(12.dp)
                .testTag("qr_code_bitmap_box"),
            contentAlignment = Alignment.Center
        ) {
            if (isPreparingWifiQr) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        strokeWidth = 3.dp
                    )
                    Text(
                        text = "Preparing Wi-Fi QR...",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Image(
                    bitmap = qrBitmap,
                    contentDescription = "QR code for ${localPayload.deviceName}",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (localPayload.verificationCode6Digit.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = localPayload.topologyMode.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = "•",
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f)
                    )
                    Text(
                        text = "Code ${PacketCodec.formatSixDigitCode(localPayload.verificationCode6Digit)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.testTag("qr_verification_code_badge")
                    )
                }
            }
        }

        if (isBluetoothMode) {
            if (isBtDiscoverable) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.testTag("qr_bt_visible_badge")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Bluetooth Visible",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            } else {
                FilledTonalButton(
                    onClick = onRequestBtDiscoverable,
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier
                        .height(38.dp)
                        .testTag("qr_bt_make_visible_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_bluetooth),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Make Bluetooth Visible",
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

private fun readIsBluetoothDiscoverable(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) != PackageManager.PERMISSION_GRANTED
    ) {
        return false
    }
    return runCatching {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
    }.getOrDefault(false)
}

@Composable
private fun ScanMinimalQrTabContent(
    isScanningCamera: Boolean,
    scanStatus: String,
    permissionDenied: Boolean,
    onRetryCameraPermission: () -> Unit,
    onStopCameraScan: () -> Unit,
    onBindPreviewTextureView: (TextureView) -> Unit,
    onRotateCameraPreview: () -> Unit = {},
    previewFrameBitmap: Bitmap? = null
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val semantic = LocalBridgeSemanticColors.current
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(276.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(semantic.overlaySurface)
                .border(
                    width = 1.5.dp,
                    color = if (isScanningCamera) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(20.dp)
                )
                .testTag("qr_camera_preview_box"),
            contentAlignment = Alignment.Center
        ) {
            if (isScanningCamera) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { tv ->
                            onBindPreviewTextureView(tv)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("qr_live_texture_view")
                )
                if (previewFrameBitmap != null) {
                    val frameImage = remember(previewFrameBitmap) { previewFrameBitmap.asImageBitmap() }
                    Image(
                        bitmap = frameImage,
                        contentDescription = "Live QR camera viewfinder",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("qr_live_preview_image")
                    )
                }
            }
            QrReticleOverlay(isActive = isScanningCamera)
            if (isScanningCamera) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = semantic.overlayScrim.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                ) {
                    IconButton(
                        onClick = onRotateCameraPreview,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("qr_rotate_camera_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_rotate_right),
                            contentDescription = "Rotate camera orientation 90 degrees",
                            tint = semantic.overlayOnSurface,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(semantic.overlayScrim.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = scanStatus.ifBlank { if (isScanningCamera) "Scanning Host QR..." else "Starting camera..." },
                    style = MaterialTheme.typography.labelMedium,
                    color = semantic.overlayOnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (permissionDenied) {
            Button(
                onClick = onRetryCameraPermission,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("qr_grant_camera_button"),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(painterResource(R.drawable.ic_camera_alt), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Allow Camera", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        } else if (isScanningCamera) {
            FilledTonalButton(
                onClick = onStopCameraScan,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("qr_stop_camera_button"),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(painterResource(R.drawable.ic_stop), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Cancel Scan", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun QrReticleOverlay(isActive: Boolean) {
    val semantic = LocalBridgeSemanticColors.current
    val frameColor = if (isActive) semantic.statusOnline else semantic.overlayOnSurface.copy(alpha = 0.45f)
    Canvas(modifier = Modifier.size(164.dp)) {
        drawRoundRect(
            color = frameColor,
            topLeft = Offset.Zero,
            size = Size(size.width, size.height),
            cornerRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx()),
            style = Stroke(width = 3.dp.toPx())
        )
    }
}
