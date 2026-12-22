package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

typealias QrPairingManager = WifiDirectQrPairingManager

/**
 * Dedicated Wi-Fi Direct P2P QR Pairing Manager & Live Camera2 Viewfinder Scanner (< 400 lines):
 * - Bluetooth is Tap-to-Connect ONLY; Bluetooth MAC is completely excluded from the QR workflow.
 * - Opening `Show My QR` automatically calls `wifiP2pManager.createGroup()` + `requestGroupInfo()`
 *   to obtain the autonomous Wi-Fi Direct group `networkName (SSID)`, `passphrase`, and Group Owner IP
 *   (`192.168.49.1`), plus a random 16-char `sessionAuthToken`, encoding [ControlPacket.QrPairingPayload]
 *   into a sharp ZXing [ImageBitmap].
 * - Fixes the Blind Camera Bug by attaching both `previewSurface` (from a live [TextureView]) and
 *   `imageReader.surface` into `CameraDevice.createCaptureSession(listOf(previewSurface, imageReader.surface), ...)`.
 */
class WifiDirectQrPairingManager(
    context: Context,
    private val wifiDirectTransport: WifiDirectTransport? = null,
    private val discoveryArbiter: com.omni.bridge.transport.UnifiedDiscoveryArbiter? = null,
    private val deviceTlsKeystore: com.omni.bridge.security.DeviceTlsKeystore? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiP2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var p2pChannel: WifiP2pManager.Channel? = null

    private val _isScanningCamera = MutableStateFlow(false)
    val isScanningCamera: StateFlow<Boolean> = _isScanningCamera.asStateFlow()

    private val _lastScanStatus = MutableStateFlow("Point camera at peer Wi-Fi Direct QR code")
    val lastScanStatus: StateFlow<String> = _lastScanStatus.asStateFlow()

    private val _activeGroupPayload = MutableStateFlow<ControlPacket.QrPairingPayload?>(null)
    val activeGroupPayload: StateFlow<ControlPacket.QrPairingPayload?> = _activeGroupPayload.asStateFlow()

    private val _isPreparingGroup = MutableStateFlow(false)
    val isPreparingGroup: StateFlow<Boolean> = _isPreparingGroup.asStateFlow()

    private val _previewFrameBitmap = MutableStateFlow<Bitmap?>(null)
    val previewFrameBitmap: StateFlow<Bitmap?> = _previewFrameBitmap.asStateFlow()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var activePreviewSurface: Surface? = null
    private var activePreviewTextureView: TextureView? = null
    private var activeScanCallback: ((ControlPacket.QrPairingPayload) -> Unit)? = null
    private var clientWifiDirectCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var activeWifiDirectNetwork: Network? = null
        private set

    @Volatile
    private var lastPreviewRenderMs: Long = 0L

    private val qrPrefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var localSessionAuthToken: String = ""

    fun getOrCreateSessionAuthToken(): String {
        val cached = localSessionAuthToken
        if (cached.length >= 16) return cached
        val persisted = runCatching { qrPrefs.getString(KEY_SESSION_TOKEN, null) }.getOrNull()
        if (!persisted.isNullOrBlank() && persisted.length >= 16) {
            localSessionAuthToken = persisted
            return persisted
        }
        val fresh = generateSessionAuthToken()
        localSessionAuthToken = fresh
        runCatching { qrPrefs.edit().putString(KEY_SESSION_TOKEN, fresh).apply() }
        return fresh
    }

    fun rotateSessionAuthToken(): String {
        val fresh = generateSessionAuthToken()
        localSessionAuthToken = fresh
        runCatching { qrPrefs.edit().putString(KEY_SESSION_TOKEN, fresh).apply() }
        return fresh
    }

    @SuppressLint("MissingPermission")
    fun prepareWifiDirectGroupForQr(
        basePayload: ControlPacket.QrPairingPayload,
        onPayloadUpdated: (ControlPacket.QrPairingPayload) -> Unit = {}
    ) {
        val token = basePayload.sessionAuthToken.takeIf { it.length >= 16 } ?: getOrCreateSessionAuthToken()
        val initial = basePayload.copy(
            btMac = "",
            groupOwnerIp = basePayload.groupOwnerIp.ifBlank { DEFAULT_GROUP_OWNER_IP },
            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
            sessionAuthToken = token
        )
        deviceTlsKeystore?.beginPairingWindow()
        _activeGroupPayload.value = initial
        _isPreparingGroup.value = true
        onPayloadUpdated(initial)

        val sharedTransport = wifiDirectTransport
        if (sharedTransport != null) {
            sharedTransport.start()
            sharedTransport.createGroupWithCredentials(
                onCredentialsReady = { ssid, pass, ip ->
                    val updated = initial.copy(
                        btMac = "",
                        wifiDirectSsid = ssid,
                        wifiDirectPassphrase = pass,
                        groupOwnerIp = ip.ifBlank { DEFAULT_GROUP_OWNER_IP },
                        controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                        sessionAuthToken = token
                    )
                    _activeGroupPayload.value = updated
                    _isPreparingGroup.value = false
                    onPayloadUpdated(updated)
                },
                onFailed = {
                    _isPreparingGroup.value = false
                }
            )
            mainHandler.postDelayed({ _isPreparingGroup.value = false }, 4_000L)
            return
        }

        val manager = wifiP2pManager ?: run {
            _isPreparingGroup.value = false
            return
        }
        val channel = p2pChannel ?: runCatching {
            manager.initialize(appContext, Looper.getMainLooper(), null)
        }.getOrNull()?.also { p2pChannel = it } ?: run {
            _isPreparingGroup.value = false
            return
        }

        fun pollGroupInfo(attempt: Int) {
            runCatching {
                manager.requestGroupInfo(channel) { group: WifiP2pGroup? ->
                    if (group != null && !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()) {
                        val updated = initial.copy(
                            btMac = "",
                            wifiDirectSsid = group.networkName.orEmpty(),
                            wifiDirectPassphrase = group.passphrase.orEmpty(),
                            groupOwnerIp = DEFAULT_GROUP_OWNER_IP,
                            controlPort = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
                            sessionAuthToken = token
                        )
                        _activeGroupPayload.value = updated
                        _isPreparingGroup.value = false
                        onPayloadUpdated(updated)
                    } else if (attempt < 6) {
                        mainHandler.postDelayed({ pollGroupInfo(attempt + 1) }, 400L)
                    } else {
                        _isPreparingGroup.value = false
                    }
                }
            }.onFailure { _isPreparingGroup.value = false }
        }

        runCatching {
            manager.requestGroupInfo(channel) { existingGroup ->
                if (existingGroup != null && !existingGroup.networkName.isNullOrBlank() && !existingGroup.passphrase.isNullOrBlank()) {
                    pollGroupInfo(0)
                } else {
                    createGroupWith5GhzFallback(manager, channel) { pollGroupInfo(0) }
                }
            }
        }.onFailure { _isPreparingGroup.value = false }
    }

    @SuppressLint("MissingPermission")
    fun joinScannedWifiDirectGroup(
        payload: ControlPacket.QrPairingPayload,
        onGroupJoined: (groupOwnerIp: String, controlPort: Int) -> Unit,
        onFailed: (String) -> Unit = {},
        onProgress: (String) -> Unit = {}
    ) {
        deviceTlsKeystore?.beginPairingWindow()
        val targetIp = payload.groupOwnerIp.ifBlank { DEFAULT_GROUP_OWNER_IP }
        val targetPort = if (payload.controlPort > 0) payload.controlPort else LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT
        val ssid = payload.wifiDirectSsid.trim()
        val passphrase = payload.wifiDirectPassphrase.trim()

        if (ssid.isBlank() || passphrase.length < 8) {
            val lanFallback = payload.lanIpv4.trim().ifBlank { payload.lastKnownIp?.trim().orEmpty() }
            if (lanFallback.isNotBlank()) {
                onProgress("Joining over shared Wi-Fi ($lanFallback)")
                onGroupJoined(lanFallback, targetPort)
            } else if (targetIp.isNotBlank() && targetIp != DEFAULT_GROUP_OWNER_IP) {
                onProgress("Dialing $targetIp")
                onGroupJoined(targetIp, targetPort)
            } else {
                val msg = "Host Wi-Fi Direct group not ready — ask Host to refresh Wi-Fi QR"
                _lastScanStatus.value = msg
                onFailed(msg)
            }
            return
        }

        val cm = connectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cm != null) {
            releaseClientWifiDirectCallback()
            onProgress("Requesting Wi-Fi Direct link ($ssid)")
            val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            val notified = java.util.concurrent.atomic.AtomicBoolean(false)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeWifiDirectNetwork = network
                    discoveryArbiter?.acquireNetworkBindingLease(LEASE_OWNER_QR)
                    if (notified.compareAndSet(false, true)) {
                        onProgress("Waiting for Host control port")
                        probeTcpReachability(
                            network = network,
                            targetIp = targetIp,
                            targetPort = targetPort,
                            maxWaitMs = 4_000L
                        ) { reachable ->
                            if (reachable) {
                                mainHandler.post { onGroupJoined(targetIp, targetPort) }
                            } else {
                                mainHandler.post {
                                    onFailed("Connected to Wi-Fi Direct but Host control port ($targetIp:$targetPort) was unreachable")
                                }
                            }
                        }
                    }
                }
                override fun onLost(network: Network) {
                    if (activeWifiDirectNetwork == network) activeWifiDirectNetwork = null
                    releaseLeaseOrClearBinding(cm)
                }
                override fun onUnavailable() {
                    activeWifiDirectNetwork = null
                    releaseLeaseOrClearBinding(cm)
                    if (notified.compareAndSet(false, true)) {
                        onProgress("Trying fallback Wi-Fi Direct join")
                        joinViaWifiP2pConfigFallback(ssid, passphrase, targetIp, targetPort, onGroupJoined, onFailed)
                    }
                }
            }
            clientWifiDirectCallback = callback
            runCatching {
                cm.requestNetwork(request, callback, 35_000)
            }.onFailure {
                if (notified.compareAndSet(false, true)) {
                    joinViaWifiP2pConfigFallback(ssid, passphrase, targetIp, targetPort, onGroupJoined, onFailed)
                }
            }
        } else {
            onProgress("Joining Wi-Fi Direct group")
            joinViaWifiP2pConfigFallback(ssid, passphrase, targetIp, targetPort, onGroupJoined, onFailed)
        }
    }

    private fun probeTcpReachability(
        network: Network,
        targetIp: String,
        targetPort: Int,
        maxWaitMs: Long,
        onDone: (Boolean) -> Unit
    ) {
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "WifiDirectReachabilityProbe").apply { isDaemon = true }
        }
        executor.execute {
            val deadline = System.currentTimeMillis() + maxWaitMs
            var reachable = false
            try {
                while (System.currentTimeMillis() < deadline && activeWifiDirectNetwork === network) {
                    val socket = java.net.Socket()
                    try {
                        runCatching { network.bindSocket(socket) }
                        socket.connect(java.net.InetSocketAddress(targetIp, targetPort), 350)
                        reachable = true
                        break
                    } catch (_: Exception) {
                        runCatching { Thread.sleep(200L) }
                    } finally {
                        runCatching { socket.close() }
                    }
                }
            } finally {
                onDone(reachable)
                executor.shutdown()
            }
        }
    }

    private fun releaseLeaseOrClearBinding(cm: ConnectivityManager?) {
        val arbiter = discoveryArbiter
        if (arbiter != null) {
            arbiter.releaseNetworkBindingLease(LEASE_OWNER_QR, cm)
        } else {
            runCatching { cm?.bindProcessToNetwork(null) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun joinViaWifiP2pConfigFallback(
        ssid: String,
        passphrase: String,
        targetIp: String,
        targetPort: Int,
        onGroupJoined: (String, Int) -> Unit,
        onFailed: (String) -> Unit = {}
    ) {
        val sharedTransport = wifiDirectTransport
        if (sharedTransport != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            sharedTransport.joinGroupViaP2pConfig(ssid, passphrase) { joined ->
                if (joined) {
                    mainHandler.post { onGroupJoined(targetIp, targetPort) }
                } else {
                    // Fallback direct WifiP2pManager.connect attempt before reporting failure
                    val manager = wifiP2pManager
                    val channel = p2pChannel ?: manager?.initialize(appContext, Looper.getMainLooper(), null)?.also { p2pChannel = it }
                    val configAuto = if (manager != null && channel != null) {
                        runCatching {
                            WifiP2pConfig.Builder()
                                .setNetworkName(ssid)
                                .setPassphrase(passphrase)
                                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                                .build()
                        }.getOrNull()
                    } else null
                    if (manager != null && channel != null && configAuto != null) {
                        manager.connect(channel, configAuto, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() { mainHandler.postDelayed({ onGroupJoined(targetIp, targetPort) }, 900L) }
                            override fun onFailure(rAuto: Int) {
                                val msg = "Wi-Fi Direct join failed (code=$rAuto)"
                                _lastScanStatus.value = msg
                                com.omni.bridge.diagnostics.BugReportRecorder.record(
                                    level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                    category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                                    feature = "WifiDirectQrPairing",
                                    summary = "QR Wi-Fi Direct fallback join failed",
                                    detail = "code=$rAuto"
                                )
                                mainHandler.post { onFailed(msg) }
                            }
                        })
                    } else {
                        val msg = "Wi-Fi Direct unavailable on this device"
                        _lastScanStatus.value = msg
                        com.omni.bridge.diagnostics.BugReportRecorder.record(
                            level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                            category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                            feature = "WifiDirectQrPairing",
                            summary = "Wi-Fi Direct manager/channel unavailable during QR join"
                        )
                        mainHandler.post { onFailed(msg) }
                    }
                }
            }
            return
        }
        val manager = wifiP2pManager
        val channel = p2pChannel ?: manager?.initialize(appContext, Looper.getMainLooper(), null)?.also { p2pChannel = it }
        if (manager != null && channel != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config2g = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                    .build()
            }.getOrNull()
            val configAuto = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .build()
            }.getOrNull()
            val primaryConfig = config2g ?: configAuto
            if (primaryConfig != null) {
                manager.connect(channel, primaryConfig, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { mainHandler.postDelayed({ onGroupJoined(targetIp, targetPort) }, 900L) }
                    override fun onFailure(rPrimary: Int) {
                        if (config2g != null && configAuto != null) {
                            manager.connect(channel, configAuto, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() { mainHandler.postDelayed({ onGroupJoined(targetIp, targetPort) }, 900L) }
                                override fun onFailure(rAuto: Int) {
                                    val msg = "Wi-Fi Direct join failed (code=$rAuto)"
                                    _lastScanStatus.value = msg
                                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                                        level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                        category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                                        feature = "WifiDirectQrPairing",
                                        summary = "QR Wi-Fi Direct join failed after AUTO retry",
                                        detail = "primaryCode=$rPrimary autoCode=$rAuto"
                                    )
                                    mainHandler.post { onFailed(msg) }
                                }
                            })
                        } else {
                            val msg = "Wi-Fi Direct join failed (code=$rPrimary)"
                            _lastScanStatus.value = msg
                            com.omni.bridge.diagnostics.BugReportRecorder.record(
                                level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                                category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                                feature = "WifiDirectQrPairing",
                                summary = "QR Wi-Fi Direct join failed",
                                detail = "code=$rPrimary"
                            )
                            mainHandler.post { onFailed(msg) }
                        }
                    }
                })
                return
            }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wm != null) {
                runCatching {
                    @Suppress("DEPRECATION")
                    if (!wm.isWifiEnabled) {
                        wm.isWifiEnabled = true
                    }
                    @Suppress("DEPRECATION")
                    val quotedSsid = "\"$ssid\""
                    @Suppress("DEPRECATION")
                    val wifiConfig = android.net.wifi.WifiConfiguration().apply {
                        SSID = quotedSsid
                        preSharedKey = "\"$passphrase\""
                    }
                    @Suppress("DEPRECATION")
                    var netId = wm.addNetwork(wifiConfig)
                    if (netId == -1) {
                        @Suppress("DEPRECATION")
                        val existingId = wm.configuredNetworks?.firstOrNull {
                            it.SSID == quotedSsid || it.SSID == ssid
                        }?.networkId ?: -1
                        if (existingId != -1) {
                            wifiConfig.networkId = existingId
                            @Suppress("DEPRECATION")
                            val updatedId = wm.updateNetwork(wifiConfig)
                            netId = if (updatedId != -1) updatedId else existingId
                        }
                    }
                    if (netId != -1) {
                        @Suppress("DEPRECATION")
                        wm.disconnect()
                        @Suppress("DEPRECATION")
                        wm.enableNetwork(netId, true)
                        @Suppress("DEPRECATION")
                        wm.reconnect()
                    }
                }
                // Wait for Android 8/9 Wi-Fi association + DHCP IP (up to 12s) instead of dialing 0ms later
                fun pollLegacyAssociation(attempt: Int) {
                    @Suppress("DEPRECATION")
                    val info = runCatching { wm.connectionInfo }.getOrNull()
                    val currentSsid = info?.ssid?.trim('"').orEmpty()
                    val hasIp = (info?.ipAddress ?: 0) != 0
                    if ((currentSsid.equals(ssid, ignoreCase = true) && hasIp) || attempt >= 24) {
                        onGroupJoined(targetIp, targetPort)
                    } else {
                        mainHandler.postDelayed({ pollLegacyAssociation(attempt + 1) }, 500L)
                    }
                }
                mainHandler.postDelayed({ pollLegacyAssociation(0) }, 800L)
                return
            }
        }
        val msg = "Wi-Fi Direct join unavailable"
        _lastScanStatus.value = msg
        mainHandler.post { onFailed(msg) }
    }

    @SuppressLint("MissingPermission")
    private fun createGroupWith5GhzFallback(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        onComplete: () -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config2G = runCatching {
                WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                    .build()
            }.getOrNull()

            if (config2G != null) {
                manager.createGroup(channel, config2G, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        mainHandler.postDelayed({ onComplete() }, 350L)
                    }

                    override fun onFailure(reason: Int) {
                        Log.d("WifiDirectQrPairing", "createGroup 2.4GHz failed ($reason) — retrying with GROUP_OWNER_BAND_AUTO")
                        val configAuto = runCatching {
                            WifiP2pConfig.Builder()
                                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                                .build()
                        }.getOrNull()

                        if (configAuto != null) {
                            manager.createGroup(channel, configAuto, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() { mainHandler.postDelayed({ onComplete() }, 350L) }
                                override fun onFailure(rAuto: Int) {
                                    manager.createGroup(channel, object : WifiP2pManager.ActionListener {
                                        override fun onSuccess() { mainHandler.postDelayed({ onComplete() }, 350L) }
                                        override fun onFailure(rLegacy: Int) { onComplete() }
                                    })
                                }
                            })
                        } else {
                            manager.createGroup(channel, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() { mainHandler.postDelayed({ onComplete() }, 350L) }
                                override fun onFailure(rLegacy: Int) { onComplete() }
                            })
                        }
                    }
                })
                return
            }
        }

        manager.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { mainHandler.postDelayed({ onComplete() }, 350L) }
            override fun onFailure(reason: Int) { onComplete() }
        })
    }

    private var negotiatedCaptureWidth: Int = 1280
    private var negotiatedCaptureHeight: Int = 720
    private var sensorOrientationDegrees: Int = 90
    private var isFrontFacingCamera: Boolean = false

    @SuppressLint("MissingPermission")
    fun startCameraQrScanner(
        previewTextureView: TextureView? = activePreviewTextureView,
        onPayloadScanned: (ControlPacket.QrPairingPayload) -> Unit
    ): Boolean {
        activeScanCallback = onPayloadScanned
        if (previewTextureView != null) activePreviewTextureView = previewTextureView
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            _lastScanStatus.value = "Camera permission required to scan QR code"
            _isScanningCamera.value = false
            return false
        }

        val textureView = activePreviewTextureView
        if (textureView != null) {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    applyCenterCropTransform(textureView, width, height)
                    openCameraWithPreview(textureView, onPayloadScanned)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    applyCenterCropTransform(textureView, width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        if (textureView == null || !textureView.isAvailable) {
            _isScanningCamera.value = true
            _lastScanStatus.value = "Initializing live camera preview..."
            return true
        }
        applyCenterCropTransform(textureView, textureView.width, textureView.height)
        return openCameraWithPreview(textureView, onPayloadScanned)
    }

    @Volatile
    private var manualPreviewRotationOffsetDeg: Int = 0

    fun rotateCameraPreview90Degrees() {
        manualPreviewRotationOffsetDeg = (manualPreviewRotationOffsetDeg + 90) % 360
        lastPreviewRenderMs = 0L
        val tv = activePreviewTextureView
        if (tv != null && tv.width > 0 && tv.height > 0) {
            applyCenterCropTransform(tv, tv.width, tv.height)
        }
    }

    private fun applyCenterCropTransform(textureView: TextureView, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        mainHandler.post {
            runCatching {
                val matrix = android.graphics.Matrix()
                val centerX = viewWidth / 2f
                val centerY = viewHeight / 2f
                val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                @Suppress("DEPRECATION")
                val displayRotation = runCatching { textureView.display?.rotation }.getOrNull()
                    ?: wm?.defaultDisplay?.rotation
                    ?: Surface.ROTATION_0

                val rawW = negotiatedCaptureWidth.toFloat().coerceAtLeast(1f)
                val rawH = negotiatedCaptureHeight.toFloat().coerceAtLeast(1f)
                val viewRect = android.graphics.RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())

                // Android's TextureView already applies SurfaceTexture.getTransformMatrix() internally,
                // which rotates the camera sensor stream to upright portrait when displayRotation == ROTATION_0.
                // Therefore we must NOT apply an extra 90-degree sensorOrientation rotation in portrait!
                if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
                    val bufferRect = android.graphics.RectF(0f, 0f, rawH, rawW)
                    bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
                    matrix.setRectToRect(viewRect, bufferRect, android.graphics.Matrix.ScaleToFit.FILL)
                    val scale = maxOf(
                        viewHeight.toFloat() / rawH,
                        viewWidth.toFloat() / rawW
                    )
                    matrix.postScale(scale, scale, centerX, centerY)
                    matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
                } else {
                    // Portrait (ROTATION_0) or Reverse-Portrait (ROTATION_180):
                    // SurfaceTexture already delivers an upright portrait buffer of effective aspect (uprightW, uprightH)
                    // stretched into (viewWidth, viewHeight). Un-stretch it to 1:1 square pixels and center-crop.
                    val uprightW = if (sensorOrientationDegrees % 180 != 0) rawH else rawW
                    val uprightH = if (sensorOrientationDegrees % 180 != 0) rawW else rawH
                    val coverScale = maxOf(
                        viewWidth.toFloat() / uprightW,
                        viewHeight.toFloat() / uprightH
                    )
                    val scaleX = (uprightW / viewWidth.toFloat()) * coverScale
                    val scaleY = (uprightH / viewHeight.toFloat()) * coverScale
                    matrix.postScale(scaleX, scaleY, centerX, centerY)
                    if (displayRotation == Surface.ROTATION_180) {
                        matrix.postRotate(180f, centerX, centerY)
                    }
                }

                if (manualPreviewRotationOffsetDeg != 0) {
                    matrix.postRotate(manualPreviewRotationOffsetDeg.toFloat(), centerX, centerY)
                }

                textureView.setTransform(matrix)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraWithPreview(
        textureView: TextureView?,
        onPayloadScanned: (ControlPacket.QrPairingPayload) -> Unit
    ): Boolean {
        stopCameraResourcesOnly()
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        val cameraId = runCatching {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull()
        }.getOrNull() ?: return false

        val characteristics = runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull()
        sensorOrientationDegrees = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        isFrontFacingCamera = characteristics?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val streamMap = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val supportedYuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val bestSize = supportedYuvSizes
            .filter { it.width in 640..1920 && it.height in 480..1080 }
            .minByOrNull { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
            ?: supportedYuvSizes.firstOrNull { it.width >= 640 && it.height >= 480 }
            ?: supportedYuvSizes.firstOrNull()
        negotiatedCaptureWidth = bestSize?.width ?: 1280
        negotiatedCaptureHeight = bestSize?.height ?: 720

        val thread = HandlerThread("WifiDirectQrCamThread").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler

        val reader = ImageReader.newInstance(
            negotiatedCaptureWidth,
            negotiatedCaptureHeight,
            ImageFormat.YUV_420_888,
            2
        )
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val planes = image.planes
                val yPlane = planes.getOrNull(0) ?: return@setOnImageAvailableListener
                val yBuf = yPlane.buffer
                val yBytes = ByteArray(yBuf.remaining()).also { yBuf.get(it) }
                val imgW = image.width
                val imgH = image.height
                val yRowStride = yPlane.rowStride

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastPreviewRenderMs >= 45L && planes.size >= 3) {
                    lastPreviewRenderMs = nowMs
                    val uPlane = planes[1]
                    val vPlane = planes[2]
                    val uBuf = uPlane.buffer
                    val vBuf = vPlane.buffer
                    val uBytes = ByteArray(uBuf.remaining()).also { uBuf.get(it) }
                    val vBytes = ByteArray(vBuf.remaining()).also { vBuf.get(it) }
                    val uprightBmp = buildUprightPreviewBitmap(
                        yBytes = yBytes,
                        uBytes = uBytes,
                        vBytes = vBytes,
                        width = imgW,
                        height = imgH,
                        yRowStride = yRowStride,
                        uvRowStride = uPlane.rowStride,
                        uvPixelStride = uPlane.pixelStride
                    )
                    if (uprightBmp != null) {
                        _previewFrameBitmap.value = uprightBmp
                    }
                }

                val decoded = decodeQrPayloadFromLuminance(yBytes, imgW, imgH, yRowStride)
                if (decoded != null) {
                    _lastScanStatus.value = "Scanned QR: ${decoded.deviceName}"
                    stopCameraQrScanner()
                    mainHandler.post { onPayloadScanned(decoded) }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { image.close() }
            }
        }, handler)

        return runCatching {
            _isScanningCamera.value = true
            _lastScanStatus.value = "Point camera at Bridge QR code..."
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { cameraDevice = camera; startCaptureSession(camera, textureView, reader, handler) }
                override fun onDisconnected(camera: CameraDevice) { runCatching { camera.close() }; stopCameraQrScanner() }
                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    _lastScanStatus.value = "Camera error ($error)"
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                        category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                        feature = "WifiDirectQrPairing.camera",
                        summary = "QR camera device error",
                        detail = "errorCode=$error"
                    )
                    stopCameraQrScanner()
                }
            }, handler)
            true
        }.getOrElse { e ->
            Log.w(TAG, "Unable to open camera for QR scan: ${e.message}")
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                feature = "WifiDirectQrPairing.camera",
                summary = "Unable to open QR camera",
                detail = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            )
            stopCameraQrScanner()
            false
        }
    }

    private fun startCaptureSession(
        camera: CameraDevice,
        textureView: TextureView?,
        reader: ImageReader,
        handler: Handler
    ) {
        runCatching {
            val targets = mutableListOf<Surface>(reader.surface)
            val surfaceTexture = textureView?.surfaceTexture
            if (surfaceTexture != null && textureView != null) {
                surfaceTexture.setDefaultBufferSize(negotiatedCaptureWidth, negotiatedCaptureHeight)
                applyCenterCropTransform(textureView, textureView.width, textureView.height)
                val previewSurface = Surface(surfaceTexture)
                activePreviewSurface = previewSurface
                targets.add(0, previewSurface)
            }
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                targets.forEach { addTarget(it) }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) { captureSession = session; runCatching { session.setRepeatingRequest(reqBuilder.build(), null, handler) } }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    _lastScanStatus.value = "Camera preview configuration failed"
                    com.omni.bridge.diagnostics.BugReportRecorder.record(
                        level = com.omni.bridge.diagnostics.BugReportLevel.WARNING,
                        category = com.omni.bridge.diagnostics.BugReportCategory.PAIRING,
                        feature = "WifiDirectQrPairing.camera",
                        summary = "QR camera preview configuration failed"
                    )
                }
            }, handler)
        }
    }

    private fun resolveDisplayRotationDegrees(): Int {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        @Suppress("DEPRECATION")
        val rot = runCatching { activePreviewTextureView?.display?.rotation }.getOrNull()
            ?: wm?.defaultDisplay?.rotation
            ?: Surface.ROTATION_0
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun buildUprightPreviewBitmap(
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int
    ): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val step = (maxOf(width, height) / 320).coerceIn(2, 6)
        val sampleW = (width / step).coerceAtLeast(1)
        val sampleH = (height / step).coerceAtLeast(1)

        val displayDeg = resolveDisplayRotationDegrees()
        val baseRotation = if (isFrontFacingCamera) {
            (360 - ((sensorOrientationDegrees + displayDeg) % 360)) % 360
        } else {
            (sensorOrientationDegrees - displayDeg + 360) % 360
        }
        val totalRotation = (baseRotation + manualPreviewRotationOffsetDeg) % 360
        val outW = if (totalRotation == 90 || totalRotation == 270) sampleH else sampleW
        val outH = if (totalRotation == 90 || totalRotation == 270) sampleW else sampleH
        val pixels = IntArray(outW * outH)

        for (sy in 0 until sampleH) {
            val srcY = sy * step
            val yRowOffset = srcY * yRowStride
            val uvRowOffset = (srcY ushr 1) * uvRowStride
            for (sx in 0 until sampleW) {
                val srcX = sx * step
                val yIdx = yRowOffset + srcX
                if (yIdx >= yBytes.size) continue
                val yVal = (yBytes[yIdx].toInt() and 0xFF) - 16
                val uvIdx = uvRowOffset + (srcX ushr 1) * uvPixelStride
                val uVal = if (uvIdx < uBytes.size) (uBytes[uvIdx].toInt() and 0xFF) - 128 else 0
                val vVal = if (uvIdx < vBytes.size) (vBytes[uvIdx].toInt() and 0xFF) - 128 else 0

                val c = if (yVal < 0) 0 else yVal
                val r = ((298 * c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * uVal + 128) shr 8).coerceIn(0, 255)
                val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

                val dx: Int
                val dy: Int
                when (totalRotation) {
                    90 -> {
                        dx = sampleH - 1 - sy
                        dy = sx
                    }
                    180 -> {
                        dx = sampleW - 1 - sx
                        dy = sampleH - 1 - sy
                    }
                    270 -> {
                        dx = sy
                        dy = sampleW - 1 - sx
                    }
                    else -> {
                        dx = sx
                        dy = sy
                    }
                }
                val outIdx = dy * outW + dx
                if (outIdx in pixels.indices) {
                    pixels[outIdx] = argb
                }
            }
        }
        return runCatching {
            Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        }.getOrNull()
    }

    fun bindPreviewTextureView(textureView: TextureView) {
        if (activePreviewTextureView === textureView && cameraDevice != null) return
        activePreviewTextureView = textureView
        val cb = activeScanCallback
        if (_isScanningCamera.value && cb != null) startCameraQrScanner(textureView, cb)
    }

    fun stopCameraQrScanner() {
        stopCameraResourcesOnly()
        activePreviewTextureView = null
        _previewFrameBitmap.value = null
        _isScanningCamera.value = false
    }

    private fun stopCameraResourcesOnly() {
        runCatching { captureSession?.close() }; captureSession = null
        runCatching { cameraDevice?.close() }; cameraDevice = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { activePreviewSurface?.release() }; activePreviewSurface = null
        runCatching { cameraThread?.quitSafely() }; cameraThread = null; cameraHandler = null
    }

    fun releaseClientWifiDirectCallback() {
        val cb = clientWifiDirectCallback
        if (cb != null) {
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
            clientWifiDirectCallback = null
        }
        activeWifiDirectNetwork = null
        releaseLeaseOrClearBinding(connectivityManager)
    }

    fun cleanup() {
        stopCameraQrScanner()
        releaseClientWifiDirectCallback()
    }

    companion object {
        private const val TAG = "WifiDirectQrPairing"
        private const val PREFS_NAME = "omni_bridge_qr_session"
        private const val KEY_SESSION_TOKEN = "session_auth_token"
        private const val LEASE_OWNER_QR = "wifi_direct_qr"
        const val DEFAULT_GROUP_OWNER_IP = "192.168.49.1"
        private const val SB2_QR_PREFIX = "SB2|"
        const val SB2_TTL_MS = 10 * 60_000L
        private const val MAX_CLOCK_SKEW_MS = 5 * 60_000L

        @Deprecated("SB1| QR format is deprecated; use SB2|")
        private const val COMPACT_QR_PREFIX = "SB1|"
        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        private val secureRandom = SecureRandom()
        private val consumedSb2Nonces = ConcurrentHashMap<String, Long>()

        data class Sb2QrPayload(
            val deviceId: String,
            val hints: String,
            val btMac: String = "",
            val certFpSha256: String = "",
            val ed25519PubB64: String = "",
            val ephX25519Pub: String = "",
            val pakeNonce: String,
            val issuedAtEpochMs: Long = System.currentTimeMillis()
        )

        fun generateSessionAuthToken(length: Int = 16): String = buildString(length) {
            repeat(length) { append(TOKEN_ALPHABET[secureRandom.nextInt(TOKEN_ALPHABET.length)]) }
        }

        private fun encodeHintsFromPayload(payload: ControlPacket.QrPairingPayload): String {
            val normalized = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) {
                payload
            } else {
                payload.copy(btMac = "")
            }
            val modeCode = if (normalized.qrTransportMode == QrTransportMode.BLUETOOTH) "B" else "W"
            val roleCode = when (normalized.topologyMode) {
                TopologyMode.HOST -> "H"
                TopologyMode.RECEIVER -> "R"
                TopologyMode.SIMULTANEOUS -> "S"
            }
            val simFlag = if (normalized.hasSimCard) "1" else "0"
            val safeName = normalized.deviceName.replace("|", " ").trim()
            val lanIp = normalized.lanIpv4.ifBlank { normalized.lastKnownIp.orEmpty() }
            val goIp = normalized.groupOwnerIp.takeUnless { it == DEFAULT_GROUP_OWNER_IP }.orEmpty()
            val portStr = normalized.controlPort.takeUnless { it == LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT }?.toString().orEmpty()
            val safeSsid = normalized.wifiDirectSsid.replace("|", "")
            val safePass = normalized.wifiDirectPassphrase.replace("|", "")
            val psmStr = normalized.l2capPsm.takeIf { it > 0 }?.toString().orEmpty()
            val rawHints = listOf(
                modeCode,
                roleCode,
                simFlag,
                safeName,
                lanIp.replace("|", ""),
                goIp.replace("|", ""),
                portStr,
                safeSsid,
                safePass,
                normalized.verificationCode6Digit.replace("|", ""),
                psmStr
            ).joinToString("|")
            return Base64.getUrlEncoder().withoutPadding().encodeToString(rawHints.toByteArray(Charsets.UTF_8))
        }

        fun encodeSb2QrPayload(sb2: Sb2QrPayload): String {
            return listOf(
                "SB2",
                sb2.deviceId.replace("|", "").trim(),
                sb2.hints.replace("|", "").trim(),
                sb2.btMac.replace("|", "").trim(),
                sb2.certFpSha256.replace("|", "").trim(),
                sb2.ed25519PubB64.replace("|", "").trim(),
                sb2.ephX25519Pub.replace("|", "").trim(),
                sb2.pakeNonce.replace("|", "").trim(),
                sb2.issuedAtEpochMs.toString()
            ).joinToString("|")
        }

        fun decodeSb2QrPayload(
            rawText: String,
            nowEpochMs: Long = System.currentTimeMillis(),
            consumeNonce: Boolean = true
        ): Sb2QrPayload? {
            if (!rawText.startsWith(SB2_QR_PREFIX)) return null
            val parts = rawText.split("|")
            if (parts.size < 9) return null
            val deviceId = parts[1].trim()
            if (deviceId.isEmpty()) return null
            val hints = parts[2].trim()
            val btMac = parts[3].trim()
            val certFpSha256 = parts[4].trim()
            val ed25519PubB64 = parts[5].trim()
            val ephX25519Pub = parts[6].trim()
            val pakeNonce = parts[7].trim()
            val issuedAtEpochMs = parts[8].trim().toLongOrNull() ?: return null
            if (pakeNonce.isEmpty()) return null

            val ageMs = nowEpochMs - issuedAtEpochMs
            if (ageMs > SB2_TTL_MS || ageMs < -MAX_CLOCK_SKEW_MS) {
                return null
            }

            pruneExpiredSb2Nonces(nowEpochMs)
            // Short 3s deduplication window prevents double-firing on consecutive camera frames
            // while still allowing the user to retry scanning the same Host QR if connection failed.
            val prevSeenAt = consumedSb2Nonces[pakeNonce]
            if (prevSeenAt != null && (nowEpochMs - prevSeenAt) < 3_000L) {
                return null
            }
            if (consumeNonce) {
                consumedSb2Nonces[pakeNonce] = nowEpochMs
            }

            return Sb2QrPayload(
                deviceId = deviceId,
                hints = hints,
                btMac = btMac,
                certFpSha256 = certFpSha256,
                ed25519PubB64 = ed25519PubB64,
                ephX25519Pub = ephX25519Pub,
                pakeNonce = pakeNonce,
                issuedAtEpochMs = issuedAtEpochMs
            )
        }

        private fun pruneExpiredSb2Nonces(nowEpochMs: Long) {
            consumedSb2Nonces.entries.removeIf { (_, seenAt) ->
                (nowEpochMs - seenAt) > SB2_TTL_MS
            }
        }

        private fun sb2ToControlPayload(sb2: Sb2QrPayload): ControlPacket.QrPairingPayload? {
            val decodedHints = runCatching {
                String(Base64.getUrlDecoder().decode(sb2.hints), Charsets.UTF_8)
            }.getOrNull() ?: return null
            val hp = decodedHints.split("|")
            if (hp.size < 9) return null
            val mode = if (hp[0].equals("B", ignoreCase = true)) QrTransportMode.BLUETOOTH else QrTransportMode.WIFI
            val role = when (hp[1].uppercase()) {
                "H" -> TopologyMode.HOST
                "R" -> TopologyMode.RECEIVER
                else -> TopologyMode.SIMULTANEOUS
            }
            val hasSim = hp[2] == "1"
            val deviceName = hp[3].trim().ifBlank { sb2.deviceId }
            val lanIp = hp[4].trim()
            val goIp = hp[5].trim().ifBlank { DEFAULT_GROUP_OWNER_IP }
            val port = hp[6].trim().toIntOrNull() ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT
            val ssid = hp[7].trim()
            val pass = hp[8].trim()
            val pin6 = hp.getOrNull(9)?.trim().orEmpty()
            val l2capPsm = hp.getOrNull(10)?.trim()?.toIntOrNull()?.coerceIn(0, 65535) ?: 0
            val btMac = if (mode == QrTransportMode.BLUETOOTH) sb2.btMac else ""
            return ControlPacket.QrPairingPayload(
                deviceId = sb2.deviceId,
                deviceName = deviceName,
                btMac = btMac,
                wifiDirectMac = "",
                topologyMode = role,
                lastKnownIp = lanIp.ifBlank { null },
                lanIpv4 = lanIp,
                lanPrefixLength = 24,
                wifiDirectSsid = ssid,
                wifiDirectPassphrase = pass,
                groupOwnerIp = goIp,
                controlPort = port,
                sessionAuthToken = sb2.pakeNonce,
                hasSimCard = hasSim,
                qrTransportMode = mode,
                verificationCode6Digit = pin6,
                l2capPsm = l2capPsm
            )
        }

        /**
         * Encodes a compact `SB2|...` QR string with 120s TTL and single-use PAKE nonce.
         */
        fun encodeCompactQrPayload(
            payload: ControlPacket.QrPairingPayload,
            certFpSha256: String = "",
            ed25519PubB64: String = "",
            ephX25519Pub: String = "",
            issuedAtEpochMs: Long = System.currentTimeMillis()
        ): String {
            val hints = encodeHintsFromPayload(payload)
            val pakeNonce = payload.sessionAuthToken.ifBlank { generateSessionAuthToken(16) }
            val btMac = if (payload.qrTransportMode == QrTransportMode.BLUETOOTH) payload.btMac else ""
            return encodeSb2QrPayload(
                Sb2QrPayload(
                    deviceId = payload.deviceId,
                    hints = hints,
                    btMac = btMac,
                    certFpSha256 = certFpSha256,
                    ed25519PubB64 = ed25519PubB64,
                    ephX25519Pub = ephX25519Pub,
                    pakeNonce = pakeNonce,
                    issuedAtEpochMs = issuedAtEpochMs
                )
            )
        }

        @Deprecated("SB1| QR format is deprecated; use decodeSb2QrPayload / SB2|")
        fun decodeCompactQrPayload(rawText: String): ControlPacket.QrPairingPayload? {
            if (!rawText.startsWith(COMPACT_QR_PREFIX)) return null
            val parts = rawText.split("|")
            if (parts.size < 13) return null
            val mode = if (parts[1].equals("B", ignoreCase = true)) QrTransportMode.BLUETOOTH else QrTransportMode.WIFI
            val role = when (parts[2].uppercase()) {
                "H" -> TopologyMode.HOST
                "R" -> TopologyMode.RECEIVER
                else -> TopologyMode.SIMULTANEOUS
            }
            val hasSim = parts[3] == "1"
            val deviceId = parts[4].trim()
            if (deviceId.isEmpty()) return null
            val deviceName = parts[5].trim().ifBlank { deviceId }
            val btMac = if (mode == QrTransportMode.BLUETOOTH) parts[6].trim() else ""
            val lanIp = parts[7].trim()
            val goIp = parts[8].trim().ifBlank { DEFAULT_GROUP_OWNER_IP }
            val port = parts[9].trim().toIntOrNull() ?: LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT
            val ssid = parts[10].trim()
            val pass = parts[11].trim()
            val token = parts[12].trim()
            val pin6 = parts.getOrNull(13)?.trim().orEmpty()
            val l2capPsm = parts.getOrNull(14)?.trim()?.toIntOrNull()?.coerceIn(0, 65535) ?: 0
            return ControlPacket.QrPairingPayload(
                deviceId = deviceId,
                deviceName = deviceName,
                btMac = btMac,
                wifiDirectMac = "",
                topologyMode = role,
                lastKnownIp = lanIp.ifBlank { null },
                lanIpv4 = lanIp,
                lanPrefixLength = 24,
                wifiDirectSsid = ssid,
                wifiDirectPassphrase = pass,
                groupOwnerIp = goIp,
                controlPort = port,
                sessionAuthToken = token,
                hasSimCard = hasSim,
                qrTransportMode = mode,
                verificationCode6Digit = pin6,
                l2capPsm = l2capPsm
            )
        }

        fun generateQrBitmap(payload: ControlPacket.QrPairingPayload, sizePx: Int = 512): Bitmap {
            val compactPayload = encodeCompactQrPayload(payload)
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(compactPayload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
            return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx) }
        }

        fun generateQrImageBitmap(payload: ControlPacket.QrPairingPayload, sizePx: Int = 512): ImageBitmap =
            generateQrBitmap(payload, sizePx).asImageBitmap()

        fun decodeQrPayloadFromBitmap(bitmap: Bitmap): ControlPacket.QrPairingPayload? {
            val (w, h) = bitmap.width to bitmap.height
            val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
            val source = RGBLuminanceSource(w, h, pixels)
            val hints = mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.CHARACTER_SET to "UTF-8",
                DecodeHintType.TRY_HARDER to true
            )
            val reader = MultiFormatReader()
            return runCatching {
                parseDecodedQrString(reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text)
            }.getOrNull() ?: runCatching {
                parseDecodedQrString(reader.decode(BinaryBitmap(com.google.zxing.common.GlobalHistogramBinarizer(source)), hints).text)
            }.getOrNull()
        }

        fun decodeQrPayloadFromLuminance(yBytes: ByteArray, width: Int, height: Int, rowStride: Int = width): ControlPacket.QrPairingPayload? {
            val effectiveStride = rowStride.coerceAtLeast(width)
            val minRequiredSize = (height - 1) * effectiveStride + width
            if (width <= 0 || height <= 0 || yBytes.size < minRequiredSize) return null
            val packed = if (effectiveStride == width && yBytes.size >= width * height) {
                yBytes
            } else {
                ByteArray(width * height).also { out ->
                    for (row in 0 until height) {
                        System.arraycopy(yBytes, row * effectiveStride, out, row * width, width)
                    }
                }
            }
            val hints = mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.CHARACTER_SET to "UTF-8",
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.ALSO_INVERTED to true
            )
            val reader = MultiFormatReader()

            fun tryDecodeSource(source: PlanarYUVLuminanceSource): ControlPacket.QrPairingPayload? {
                runCatching {
                    val decoded = parseDecodedQrString(reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text)
                    if (decoded != null) return decoded
                }
                runCatching {
                    val decoded = parseDecodedQrString(
                        reader.decode(BinaryBitmap(com.google.zxing.common.GlobalHistogramBinarizer(source)), hints).text
                    )
                    if (decoded != null) return decoded
                }
                return null
            }

            // Fast path 1: center 72% reticle crop (ignores outer clutter and focuses on viewfinder box)
            if (width >= 200 && height >= 200) {
                val cropW = (width * 0.72f).toInt()
                val cropH = (height * 0.72f).toInt()
                val left = (width - cropW) / 2
                val top = (height - cropH) / 2
                val croppedSource = PlanarYUVLuminanceSource(packed, width, height, left, top, cropW, cropH, false)
                tryDecodeSource(croppedSource)?.let { return it }
            }

            // Path 2: full frame (0 deg)
            val fullSource = PlanarYUVLuminanceSource(packed, width, height, 0, 0, width, height, false)
            tryDecodeSource(fullSource)?.let { return it }

            // Path 3: 90-degree clockwise rotation (portrait sensor orientation)
            runCatching {
                val rotated90 = ByteArray(width * height)
                for (y in 0 until height) {
                    val rowOffset = y * width
                    for (x in 0 until width) {
                        rotated90[x * height + (height - 1 - y)] = packed[rowOffset + x]
                    }
                }
                val rotatedSource90 = PlanarYUVLuminanceSource(rotated90, height, width, 0, 0, height, width, false)
                tryDecodeSource(rotatedSource90)
            }.getOrNull()?.let { return it }

            // Path 4: 270-degree counter-clockwise rotation (reverse sensor / front camera orientation)
            return runCatching {
                val rotated270 = ByteArray(width * height)
                for (y in 0 until height) {
                    val rowOffset = y * width
                    for (x in 0 until width) {
                        rotated270[(width - 1 - x) * height + y] = packed[rowOffset + x]
                    }
                }
                val rotatedSource270 = PlanarYUVLuminanceSource(rotated270, height, width, 0, 0, height, width, false)
                tryDecodeSource(rotatedSource270)
            }.getOrNull()
        }

        fun parseDecodedQrString(rawText: String): ControlPacket.QrPairingPayload? {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith(SB2_QR_PREFIX)) {
                val sb2 = decodeSb2QrPayload(trimmed) ?: return null
                return sb2ToControlPayload(sb2)
            }
            @Suppress("DEPRECATION")
            if (trimmed.startsWith(COMPACT_QR_PREFIX)) {
                return decodeCompactQrPayload(trimmed)
            }
            val decoded = runCatching { PacketCodec.decodePacket(trimmed) as? ControlPacket.QrPairingPayload }.getOrNull()
                ?: runCatching { PacketCodec.json.decodeFromString<ControlPacket.QrPairingPayload>(trimmed) }.getOrNull()
                ?: return null
            return if (decoded.qrTransportMode == QrTransportMode.BLUETOOTH) {
                decoded
            } else {
                decoded.copy(btMac = "")
            }
        }
    }
}
