package com.omni.bridge.ui.viewmodel

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.TextureView
import androidx.core.content.ContextCompat
import com.omni.bridge.ControlPacket
import com.omni.bridge.HybridTransportService
import com.omni.bridge.LanDiscoveryAndTcpTransport
import com.omni.bridge.PacketCodec
import com.omni.bridge.QrPairingManager
import com.omni.bridge.QrTransportMode
import com.omni.bridge.TransportType
import com.omni.bridge.data.BridgeSettingsStore
import com.omni.bridge.data.ConnectionPriority
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.ui.BridgeUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Modular QR pairing, Wi-Fi Direct / Bluetooth QR host preparation, and camera QR scanner
 * helper delegated to by [com.omni.bridge.ui.BridgeViewModel].
 */
class BridgeQrAndDiscoveryHelper(
    private val app: Application,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val settingsStore: BridgeSettingsStore,
    private val activeRouterProvider: () -> TransportRouter?,
    private val fallbackQrPairingManager: QrPairingManager,
    private val onSetPendingQrConnectPayload: (ControlPacket.QrPairingPayload?) -> Unit
) {

    fun prepareWifiDirectQrGroup() {
        val router = activeRouterProvider()
        if (router != null) {
            router.prepareWifiDirectQrGroup { updated ->
                uiState.update { it.copy(localQrPairingPayload = updated) }
            }
        } else {
            fallbackQrPairingManager.prepareWifiDirectGroupForQr(buildLocalQrPairingPayload()) { updated ->
                uiState.update { it.copy(localQrPairingPayload = updated) }
            }
        }
    }

    fun prepareBluetoothQrHost() {
        val router = activeRouterProvider()
        router?.prepareBluetoothQrHost()
        val updated = buildLocalQrPairingPayload(QrTransportMode.BLUETOOTH)
        uiState.update { it.copy(localQrPairingPayload = updated) }
        scope.launch {
            delay(450L)
            val refreshed = buildLocalQrPairingPayload(QrTransportMode.BLUETOOTH)
            uiState.update { it.copy(localQrPairingPayload = refreshed) }
        }
    }

    fun isBluetoothDiscoverable(): Boolean {
        val router = activeRouterProvider()
        if (router != null) {
            return router.bluetoothTransport.isClassicDiscoverable()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching {
            val mgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            mgr?.adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        }.getOrDefault(false)
    }

    fun bindQrPreviewTextureView(textureView: TextureView) {
        val router = activeRouterProvider()
        if (router != null) {
            router.qrPairingManager.bindPreviewTextureView(textureView)
        } else {
            fallbackQrPairingManager.bindPreviewTextureView(textureView)
        }
    }

    fun buildLocalQrPairingPayload(mode: QrTransportMode = QrTransportMode.WIFI): ControlPacket.QrPairingPayload {
        val router = activeRouterProvider()
        if (router != null) {
            return router.buildLocalQrPairingPayload(mode)
        }
        val state = uiState.value
        val lanIp = state.transportHealth.localIpv4
        val token = fallbackQrPairingManager.getOrCreateSessionAuthToken()
        val pin6 = PacketCodec.computeSixDigitVerificationCode(
            deviceIdA = state.localNode.deviceId,
            deviceIdB = "QR",
            nonceA = token,
            nonceB = mode.name,
            transport = if (mode == QrTransportMode.BLUETOOTH) TransportType.BLUETOOTH_RFCOMM else TransportType.WIFI_DIRECT
        )
        return ControlPacket.QrPairingPayload(
            deviceId = state.localNode.deviceId,
            deviceName = state.localNode.deviceName,
            btMac = "",
            topologyMode = state.topologyMode,
            lastKnownIp = lanIp,
            lanIpv4 = lanIp.orEmpty(),
            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = token,
            qrTransportMode = mode,
            verificationCode6Digit = pin6
        )
    }

    fun startCameraQrScanner(
        previewTextureView: TextureView? = null,
        onScanned: (ControlPacket.QrPairingPayload) -> Unit = { connectFromQrPayload(it) }
    ) {
        uiState.update { it.copy(isQrCameraScanning = true, qrScanStatus = "Scanning Host QR...") }
        val mainSafeCallback: (ControlPacket.QrPairingPayload) -> Unit = { decoded ->
            scope.launch {
                onScanned(decoded)
            }
        }
        val router = activeRouterProvider()
        if (router != null) {
            router.qrPairingManager.startCameraQrScanner(previewTextureView, mainSafeCallback)
        } else {
            fallbackQrPairingManager.startCameraQrScanner(previewTextureView, mainSafeCallback)
        }
    }

    fun stopCameraQrScanner() {
        val router = activeRouterProvider()
        if (router != null) {
            router.qrPairingManager.stopCameraQrScanner()
        } else {
            fallbackQrPairingManager.stopCameraQrScanner()
        }
        uiState.update { it.copy(isQrCameraScanning = false) }
    }

    fun rotateQrCameraPreview() {
        val router = activeRouterProvider()
        if (router != null) {
            router.qrPairingManager.rotateCameraPreview90Degrees()
        } else {
            fallbackQrPairingManager.rotateCameraPreview90Degrees()
        }
    }

    fun connectFromQrPayload(payload: ControlPacket.QrPairingPayload) {
        val targetKey = payload.deviceId.ifBlank {
            payload.btMac.ifBlank { payload.lanIpv4.ifBlank { payload.groupOwnerIp } }
        }
        val targetLabel = payload.deviceName.ifBlank { targetKey.ifBlank { "Host" } }
        val expectedPriority = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) {
            ConnectionPriority.BLUETOOTH_LOW_POWER
        } else {
            ConnectionPriority.WIFI_HOTSPOT_FIRST
        }
        settingsStore.setConnectionPriority(expectedPriority)
        uiState.update {
            it.copy(
                connectionPriority = expectedPriority,
                isConnectingPeerId = targetKey,
                qrScanStatus = "Connecting to $targetLabel..."
            )
        }
        val router = activeRouterProvider()
        if (router != null) {
            onSetPendingQrConnectPayload(null)
            router.connectFromQrPayload(payload)
        } else {
            onSetPendingQrConnectPayload(payload)
            runCatching {
                HybridTransportService.start(
                    app,
                    hubMode = settingsStore.resolveIsHubRole()
                )
            }
        }
    }
}
