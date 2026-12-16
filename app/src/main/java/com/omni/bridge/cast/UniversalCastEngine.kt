package com.omni.bridge.cast

import android.content.Context
import android.media.projection.MediaProjection
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import android.util.Log
import android.view.Surface
import com.omni.bridge.security.BlindTagGenerator
import com.omni.bridge.security.DeviceTlsKeystore
import com.omni.bridge.security.HardenedPakeAuth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Bi-Directional Universal Cast, Miracast WFD & Wireless Desktop Engine.
 * Supports:
 * - Google Cast V2 Control (:8009) + AES-128-CTR RTP (:23456)
 * - Miracast Wi-Fi Display RTSP M1-M7 (:7236) + MPEG-TS RTP (:19000)
 * - USB 2.0 Workaround Wireless Desktop Mode (1080p60 VirtualDisplay + Secondary Home / Vendor Desktop launcher)
 */
class UniversalCastEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isLowBatteryGatedProvider: () -> Boolean = { false },
    private val tlsContextProvider: (() -> SSLContext?)? = null,
    private val preferredNetworkProvider: ((String) -> android.net.Network?)? = null
) {
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null

    private var castControlServerSocket: SSLServerSocket? = null
    private var miracastRtspServerSocket: ServerSocket? = null
    private var castRtpSocket: DatagramSocket? = null
    private var miracastRtpSocket: DatagramSocket? = null
    @Volatile
    private var senderUdpSocket: DatagramSocket? = null

    private val tlsKeystore: DeviceTlsKeystore by lazy {
        DeviceTlsKeystore(context.applicationContext)
    }

    private fun resolveMutualTlsContext(): SSLContext? =
        tlsContextProvider?.invoke() ?: tlsKeystore.buildMutualTlsContext(strictPinning = true)

    private var receiverServerJob: Job? = null
    private var rtpReceiveJob: Job? = null
    private var senderSessionJob: Job? = null

    private var videoEncoder: HardwareVideoEncoder? = null
    private var cameraCapturer: CameraCastSurfaceCapturer? = null
    private val bitrateController = AimdCastBitrateController(
        onBitrateUpdated = { nextBps ->
            videoEncoder?.updateBitrate(nextBps)
            _uiState.update { state ->
                state.copy(
                    telemetry = state.telemetry.copy(currentBitrateKbps = nextBps / 1000)
                )
            }
        }
    )
    private val videoDecoder = HardwareVideoDecoder()
    private var receiverOutputSurface: Surface? = null

    private var sessionAesKey: ByteArray = CastTransportCrypto.generateKeyMaterial()
    private var sessionAesIvMask: ByteArray = CastTransportCrypto.generateKeyMaterial()
    @Volatile
    private var senderStreamCipher: CastStreamCipher = CastStreamCipher(sessionAesKey, sessionAesIvMask)
    @Volatile
    private var receiverStreamCipher: CastStreamCipher = CastStreamCipher(sessionAesKey, sessionAesIvMask)
    private val discoveredSinkMap = ConcurrentHashMap<String, DiscoveredCastSink>()
    private val pendingResolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolvingService = AtomicBoolean(false)
    @Volatile
    private var registeredMdnsServiceName: String? = null
    private val pendingConsentDecisions = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val framesTransmittedCounter = AtomicLong(0L)
    private val framesReceivedCounter = AtomicLong(0L)
    private val rtcpAckCounter = AtomicLong(0L)
    @Volatile
    private var lastSenderUiEmitMs = 0L
    @Volatile
    private var lastReceiverUiEmitMs = 0L

    private val _uiState = MutableStateFlow(
        UniversalCastUiState(
            receiverDeviceName = "${Build.MODEL} Cast Display"
        )
    )
    val uiState: StateFlow<UniversalCastUiState> = _uiState.asStateFlow()

    fun setSelectedProtocol(protocol: CastProtocolType) {
        _uiState.update { it.copy(selectedProtocol = protocol) }
    }

    fun setSelectedContentMode(contentMode: CastContentMode) {
        _uiState.update { it.copy(selectedContentMode = contentMode) }
    }

    fun updateDesktopConfig(config: VirtualDesktopConfig) {
        _uiState.update { it.copy(desktopConfig = config) }
    }

    fun attachReceiverSurface(surface: Surface?) {
        receiverOutputSurface = surface
        runCatching {
            if (surface != null && surface.isValid && _uiState.value.receiverEnabled) {
                videoDecoder.start(surface)
            } else if (surface == null) {
                videoDecoder.stop()
            }
        }.onFailure { t ->
            Log.w(TAG, "attachReceiverSurface failed safely: ${t.message}")
        }
    }

    private fun collectLocalIpv4Addresses(): Set<String> {
        val result = HashSet<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        }
        result.add("127.0.0.1")
        result.add("0.0.0.0")
        return result
    }

    private fun isLocalOrInvalidIp(host: String): Boolean {
        val clean = host.trim()
        if (clean.isBlank() || clean.startsWith("127.") || clean == "0.0.0.0" || clean == "::1") {
            return true
        }
        return collectLocalIpv4Addresses().contains(clean)
    }

    /**
     * Syncs connected Bridge LAN peers as direct cast sinks so the user can cast immediately
     * without waiting for mDNS if a peer is already linked, pruning any disconnected peers.
     */
    fun syncKnownBridgePeers(peerIps: Map<String, String>) {
        val localIps = collectLocalIpv4Addresses()
        val activeIds = HashSet<String>()
        peerIps.forEach { (peerName, rawIp) ->
            val ip = rawIp.trim()
            if (ip.isNotBlank() && !ip.startsWith("127.") && !localIps.contains(ip)) {
                val id = "bridge-$ip"
                activeIds.add(id)
                val sink = DiscoveredCastSink(
                    id = id,
                    friendlyName = peerName.ifBlank { ip },
                    ipAddress = ip,
                    controlPort = CAST_CONTROL_PORT,
                    rtpPort = CAST_RTP_PORT,
                    protocol = CastProtocolType.BRIDGE_DIRECT,
                    supportsDesktopMode = true
                )
                discoveredSinkMap[id] = sink
            }
        }
        // Remove stale disconnected Bridge peer entries
        val iter = discoveredSinkMap.keys.iterator()
        while (iter.hasNext()) {
            val key = iter.next()
            if (key.startsWith("bridge-") && !activeIds.contains(key)) {
                iter.remove()
            }
        }
        publishDiscoveredSinks()
    }

    /**
     * Syncs nearby non-connected Temp Nearby Cast Display receivers into the Cast sink picker.
     */
    fun syncTempNearbyCastSinks(tempSinks: List<DiscoveredCastSink>) {
        val localIps = collectLocalIpv4Addresses()
        val activeIds = HashSet<String>()
        tempSinks.forEach { rawSink ->
            val ip = rawSink.ipAddress.trim()
            if (ip.isNotBlank() && !ip.startsWith("127.") && !localIps.contains(ip)) {
                val id = if (rawSink.id.startsWith("temp-")) rawSink.id else "temp-$ip"
                activeIds.add(id)
                if (!discoveredSinkMap.containsKey("bridge-$ip")) {
                    discoveredSinkMap[id] = rawSink.copy(id = id, ipAddress = ip)
                }
            }
        }
        val iter = discoveredSinkMap.keys.iterator()
        while (iter.hasNext()) {
            val key = iter.next()
            if (key.startsWith("temp-") && !activeIds.contains(key)) {
                iter.remove()
            }
        }
        publishDiscoveredSinks()
    }

    private fun drainNextPendingNsdResolve() {
        val mgr = nsdManager ?: return
        if (!isResolvingService.compareAndSet(false, true)) return
        val next = pendingResolveQueue.poll()
        if (next == null) {
            isResolvingService.set(false)
            return
        }
        try {
            @Suppress("DEPRECATION")
            mgr.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    isResolvingService.set(false)
                    drainNextPendingNsdResolve()
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    try {
                        @Suppress("DEPRECATION")
                        val host = resolved.host?.hostAddress?.trim().orEmpty()
                        if (!isSelfMdnsServiceName(resolved.serviceName) && !isLocalOrInvalidIp(host)) {
                            val friendly = resolved.serviceName
                                .removePrefix("Bridge-")
                                .trim()
                                .ifBlank { host }
                            val id = "mdns-$host"
                            // Avoid duplicate entry if this IP is already listed as a connected Bridge peer
                            if (!discoveredSinkMap.containsKey("bridge-$host")) {
                                discoveredSinkMap[id] = DiscoveredCastSink(
                                    id = id,
                                    friendlyName = friendly,
                                    ipAddress = host,
                                    controlPort = resolved.port.takeIf { it > 0 } ?: CAST_CONTROL_PORT,
                                    rtpPort = CAST_RTP_PORT,
                                    protocol = CastProtocolType.GOOGLE_CAST
                                )
                                publishDiscoveredSinks()
                            }
                        }
                    } finally {
                        isResolvingService.set(false)
                        drainNextPendingNsdResolve()
                    }
                }
            })
        } catch (_: Throwable) {
            isResolvingService.set(false)
            drainNextPendingNsdResolve()
        }
    }

    private fun isSelfMdnsServiceName(candidateName: String?): Boolean {
        val candidate = candidateName?.trim().orEmpty()
        if (candidate.isBlank()) return true
        val selfName = registeredMdnsServiceName?.trim().orEmpty()
        if (selfName.isBlank()) return false
        if (candidate.equals(selfName, ignoreCase = true)) return true
        // Android NSD appends " (2)" or " #2" on local conflict
        val normalizedCandidate = candidate.replace(Regex("\\s*[\\(#]\\d+[\\)]?$"), "").trim()
        val normalizedSelf = selfName.replace(Regex("\\s*[\\(#]\\d+[\\)]?$"), "").trim()
        return normalizedCandidate.equals(normalizedSelf, ignoreCase = true)
    }

    fun startDiscovery() {
        if (isLowBatteryGatedProvider()) {
            _uiState.update {
                it.copy(statusMessage = "Idle Cast discovery paused by Low-Battery Gate (direct peer cast still available)")
            }
            return
        }
        acquireMulticastLock()
        val mgr = nsdManager ?: return
        stopDiscovery()
        // Clear stale mDNS entries before a fresh scan; preserve live connected Bridge peers
        discoveredSinkMap.keys.removeAll { it.startsWith("mdns-") }
        publishDiscoveredSinks()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (isSelfMdnsServiceName(service.serviceName)) {
                    return
                }
                if (pendingResolveQueue.size < 16) {
                    pendingResolveQueue.offer(service)
                    drainNextPendingNsdResolve()
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val cleanLost = service.serviceName.removePrefix("Bridge-").trim()
                val removed = discoveredSinkMap.entries.removeIf { (key, sink) ->
                    key.startsWith("mdns-") &&
                        (sink.friendlyName.equals(cleanLost, ignoreCase = true) ||
                            sink.friendlyName.equals(service.serviceName, ignoreCase = true))
                }
                if (removed) {
                    publishDiscoveredSinks()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsdDiscoveryListener = listener
        try {
            mgr.discoverServices(GOOGLE_CAST_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            Log.w(TAG, "Cast NSD discovery failed: ${t.message}")
        }
    }

    fun stopDiscovery() {
        pendingResolveQueue.clear()
        isResolvingService.set(false)
        val mgr = nsdManager ?: return
        nsdDiscoveryListener?.let {
            try {
                mgr.stopServiceDiscovery(it)
            } catch (_: Throwable) {
            }
        }
        nsdDiscoveryListener = null
    }

    /**
     * Enables or disables Receiver (Sink) mode for both Google Cast V2 (:8009/:23456)
     * and Miracast Wi-Fi Display RTSP (:7236/:19000).
     */
    fun setReceiverModeEnabled(enabled: Boolean) {
        if (!enabled) {
            stopReceiverServers()
            _uiState.update {
                it.copy(
                    receiverEnabled = false,
                    mode = if (it.mode == CastOperatingMode.RECEIVER_READY || it.mode == CastOperatingMode.RECEIVER_STREAMING) {
                        CastOperatingMode.IDLE
                    } else {
                        it.mode
                    },
                    statusMessage = "Cast Receiver stopped"
                )
            }
            return
        }

        acquireMulticastLock()
        registerGoogleCastMdnsService()
        receiverOutputSurface?.let { videoDecoder.start(it) }

        receiverServerJob?.cancel()
        receiverServerJob = scope.launch(Dispatchers.IO) {
            launch { runGoogleCastControlServer() }
            launch { runMiracastRtspControlServer() }
            launch { runRtpReceiverLoop(CAST_RTP_PORT, isMiracast = false) }
            launch { runRtpReceiverLoop(MIRACAST_RTP_PORT, isMiracast = true) }
        }

        _uiState.update {
            it.copy(
                receiverEnabled = true,
                mode = CastOperatingMode.RECEIVER_READY,
                statusMessage = "Receiver listening on Bridge Cast / Chromecast (:8009) & Bridge Display (:7236)"
            )
        }
    }

    /**
     * Starts Wireless Desktop Mode (1080p60 VirtualDisplay + Secondary Home / Vendor Desktop launcher)
     * or Standard Screen Cast to the target sink IP.
     */
    fun startSenderSession(
        targetIp: String,
        protocol: CastProtocolType = _uiState.value.selectedProtocol,
        enableDesktopMode: Boolean = false,
        mediaProjection: MediaProjection? = null,
        contentMode: CastContentMode = _uiState.value.selectedContentMode
    ) {
        stopSenderSession()
        val cleanIp = targetIp.trim()
        if (cleanIp.isEmpty() && contentMode != CastContentMode.AUDIO_CAST) {
            _uiState.update { it.copy(statusMessage = "Select or enter a target receiver IP first") }
            return
        }
        if (contentMode == CastContentMode.AUDIO_CAST) {
            _uiState.update {
                it.copy(
                    mode = CastOperatingMode.SENDER_CAST,
                    selectedContentMode = CastContentMode.AUDIO_CAST,
                    telemetry = it.telemetry.copy(
                        activeProtocol = protocol,
                        targetHost = cleanIp.ifBlank { "Studio Group" },
                        resolutionLabel = "Audio Stream"
                    ),
                    statusMessage = "Audio Cast active"
                )
            }
            return
        }

        val needsMediaProjection = contentMode == CastContentMode.SCREEN_CAST && !enableDesktopMode
        if (needsMediaProjection && mediaProjection == null) {
            _uiState.update {
                it.copy(statusMessage = "Explicit MediaProjection permission required to cast screen")
            }
            return
        }

        sessionAesKey = CastTransportCrypto.generateKeyMaterial()
        sessionAesIvMask = CastTransportCrypto.generateKeyMaterial()
        senderStreamCipher = CastStreamCipher(sessionAesKey, sessionAesIvMask)
        framesTransmittedCounter.set(0L)

        val cfg = _uiState.value.desktopConfig
        var frameIdCounter = 1L
        var rtpSeqCounter = 1
        var tsContinuityCounter = 0

        senderSessionJob = scope.launch(Dispatchers.IO) {
            val negotiated = if (protocol == CastProtocolType.MIRACAST_WFD) {
                performMiracastRtspSenderHandshake(cleanIp)
            } else {
                performGoogleCastSenderHandshake(cleanIp, sessionAesIvMask)
            }

            if (protocol != CastProtocolType.MIRACAST_WFD && !negotiated) {
                _uiState.update {
                    it.copy(
                        mode = if (it.receiverEnabled) CastOperatingMode.RECEIVER_READY else CastOperatingMode.IDLE,
                        statusMessage = "Google Cast mTLS handshake failed or declined by $cleanIp"
                    )
                }
                return@launch
            }

            val udpSocket = DatagramSocket()
            preferredNetworkProvider?.invoke(cleanIp)?.let { net ->
                runCatching { net.bindSocket(udpSocket) }
            }
            senderUdpSocket = udpSocket
            val targetPort = if (protocol == CastProtocolType.MIRACAST_WFD) MIRACAST_RTP_PORT else CAST_RTP_PORT
            val targetAddress = InetAddress.getByName(cleanIp)

            try {
                val encoder = HardwareVideoEncoder(
                    width = cfg.width,
                    height = cfg.height,
                    fps = cfg.fps,
                    bitrateBps = cfg.bitrateBps,
                    onProjectionRevoked = { stopSenderSession() }
                ) { nalBytes, ptsUs, _ ->
                    try {
                        if (protocol == CastProtocolType.MIRACAST_WFD) {
                            val (packets, nextSeq) = MpegTsRtpPacketizer.packetizeAnnexBToMiracastRtp(
                                annexBFrame = nalBytes,
                                ptsUs = ptsUs,
                                rtpSequenceStart = rtpSeqCounter,
                                continuityCounterStart = tsContinuityCounter
                            )
                            rtpSeqCounter = nextSeq
                            tsContinuityCounter = (tsContinuityCounter + packets.size) and 0x0F
                            for (pkt in packets) {
                                udpSocket.send(DatagramPacket(pkt, pkt.size, targetAddress, targetPort))
                            }
                        } else {
                            val fId = frameIdCounter++
                            val encrypted = senderStreamCipher.transform(nalBytes, fId)
                            sendCastRtpFrame(udpSocket, targetAddress, targetPort, fId, encrypted)
                        }
                        val txCount = framesTransmittedCounter.incrementAndGet()
                        val now = System.currentTimeMillis()
                        if (txCount == 1L || now - lastSenderUiEmitMs >= UI_TELEMETRY_THROTTLE_MS) {
                            lastSenderUiEmitMs = now
                            _uiState.update { state ->
                                state.copy(
                                    telemetry = state.telemetry.copy(
                                        framesTransmitted = txCount
                                    )
                                )
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }

                videoEncoder = encoder
                bitrateController.reset(cfg.bitrateBps)
                val (started, launchedPkg) = when {
                    contentMode == CastContentMode.CAMERA_MIC_CAST -> {
                        val camSurface = encoder.startForCameraSurface()
                        if (camSurface != null) {
                            val capturer = CameraCastSurfaceCapturer(context) { running, facing, err ->
                                _uiState.update { st ->
                                    st.copy(
                                        statusMessage = when {
                                            err != null -> "Camera Cast: $err"
                                            running -> "$facing Cast -> $cleanIp:$targetPort"
                                            else -> st.statusMessage
                                        }
                                    )
                                }
                            }
                            cameraCapturer = capturer
                            capturer.start(camSurface, preferFrontCamera = false) to null
                        } else {
                            false to null
                        }
                    }
                    enableDesktopMode -> encoder.startWirelessDesktopDisplay(context, cfg, mediaProjection)
                    else -> (encoder.startWithMediaProjection(mediaProjection!!, cfg.dpi) to null)
                }

                val nextMode = if (enableDesktopMode) {
                    CastOperatingMode.SENDER_VIRTUAL_DESKTOP
                } else if (protocol == CastProtocolType.MIRACAST_WFD) {
                    CastOperatingMode.SENDER_MIRACAST
                } else {
                    CastOperatingMode.SENDER_CAST
                }

                _uiState.update { state ->
                    state.copy(
                        mode = if (started) nextMode else CastOperatingMode.IDLE,
                        selectedContentMode = contentMode,
                        telemetry = state.telemetry.copy(
                            activeProtocol = protocol,
                            targetHost = cleanIp,
                            resolutionLabel = if (contentMode == CastContentMode.CAMERA_MIC_CAST) {
                                "Camera2 · ${cfg.fps}fps"
                            } else {
                                "${cfg.width}x${cfg.height} @ ${cfg.fps}fps"
                            },
                            currentBitrateKbps = cfg.bitrateBps / 1000,
                            launchedDesktopPackage = launchedPkg
                        ),
                        statusMessage = when {
                            !started -> "Hardware H.264 encoder could not initialize"
                            contentMode == CastContentMode.CAMERA_MIC_CAST -> "Camera Cast active -> $cleanIp:$targetPort"
                            enableDesktopMode -> "Wireless Desktop active -> $cleanIp (${launchedPkg ?: "Secondary Display"})"
                            negotiated -> "Streaming ${protocol.label} -> $cleanIp:$targetPort"
                            else -> "Streaming Bridge Display (${protocol.label}) -> $cleanIp:$targetPort"
                        }
                    )
                }

                var lastSampleFrames = 0L
                while (isActive && !udpSocket.isClosed) {
                    kotlinx.coroutines.delay(1_000L)
                    val curFrames = framesTransmittedCounter.get()
                    val deltaFrames = (curFrames - lastSampleFrames).coerceAtLeast(0L)
                    lastSampleFrames = curFrames
                    val estimatedRttMs = if (deltaFrames > 0L) 22L else 95L
                    val estimatedDrops = if (deltaFrames == 0L && curFrames > 0L) 1 else 0
                    bitrateController.onTelemetrySample(
                        rttMs = estimatedRttMs,
                        pendingQueueFrames = if (deltaFrames == 0L) 5 else 1,
                        droppedFramesSinceLast = estimatedDrops
                    )
                }
            } finally {
                runCatching { udpSocket.close() }
                if (senderUdpSocket === udpSocket) {
                    senderUdpSocket = null
                }
            }
        }
    }

    fun toggleCameraFacing(): Boolean {
        return cameraCapturer?.toggleCameraFacing() == true
    }

    fun stopSenderSession() {
        senderSessionJob?.cancel()
        senderSessionJob = null
        cameraCapturer?.stop()
        cameraCapturer = null
        runCatching { senderUdpSocket?.close() }
        senderUdpSocket = null
        videoEncoder?.stop()
        videoEncoder = null
        _uiState.update { state ->
            val nextMode = if (state.receiverEnabled) CastOperatingMode.RECEIVER_READY else CastOperatingMode.IDLE
            state.copy(
                mode = nextMode,
                statusMessage = if (state.receiverEnabled) "Receiver active" else "Cast session stopped"
            )
        }
    }

    fun respondToCastConsent(sessionId: String, accepted: Boolean) {
        pendingConsentDecisions.remove(sessionId)?.complete(accepted)
        _uiState.update { state ->
            if (state.pendingConsent?.sessionId == sessionId) {
                state.copy(
                    pendingConsent = null,
                    mode = if (state.receiverEnabled) CastOperatingMode.RECEIVER_READY else CastOperatingMode.IDLE,
                    statusMessage = if (accepted) "Cast request accepted" else "Cast request declined"
                )
            } else {
                state
            }
        }
    }

    fun requestPeerScreen(targetIp: String) {
        val cleanIp = targetIp.trim()
        if (cleanIp.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "Enter a peer IP to request screen") }
            return
        }
        if (!_uiState.value.receiverEnabled) {
            setReceiverModeEnabled(true)
        }
        scope.launch(Dispatchers.IO) {
            val sslCtx = resolveMutualTlsContext()
            if (sslCtx == null) {
                _uiState.update { it.copy(statusMessage = "mTLS context unavailable for CAST_REQUEST") }
                return@launch
            }
            val sessionId = UUID.randomUUID().toString()
            val status = runCatching {
                (sslCtx.socketFactory.createSocket() as SSLSocket).use { socket ->
                    preferredNetworkProvider?.invoke(cleanIp)?.let { net ->
                        runCatching { net.bindSocket(socket) }
                    }
                    socket.connect(InetSocketAddress(cleanIp, CAST_CONTROL_PORT), 2500)
                    socket.startHandshake()
                    val writer = PrintWriter(socket.getOutputStream(), true)
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    writer.println(
                        JSONObject()
                            .put("type", "CAST_REQUEST")
                            .put("sessionId", sessionId)
                            .put("peerName", Build.MODEL)
                            .put("udpPort", CAST_RTP_PORT)
                            .toString()
                    )
                    val line = reader.readLine()
                    val resp = line?.let { runCatching { JSONObject(it) }.getOrNull() }
                    resp?.optString("type").orEmpty()
                }
            }.getOrElse { "ERROR" }

            _uiState.update { state ->
                state.copy(
                    statusMessage = when (status) {
                        "CAST_ACCEPTED" -> "Peer $cleanIp accepted screen request"
                        "CAST_DECLINE" -> "Peer $cleanIp declined screen request"
                        else -> "Unable to reach peer $cleanIp over mTLS (:8009)"
                    }
                )
            }
        }
    }

    fun stopAll() {
        stopSenderSession()
        stopReceiverServers()
        stopDiscovery()
        releaseMulticastLock()
    }

    private fun sendCastRtpFrame(
        socket: DatagramSocket,
        address: InetAddress,
        port: Int,
        frameId: Long,
        encryptedBytes: ByteArray
    ) {
        val chunkPayloadMax = 1360
        val totalChunks = ((encryptedBytes.size + chunkPayloadMax - 1) / chunkPayloadMax).coerceAtLeast(1)
        for (pktIdx in 0 until totalChunks) {
            val offset = pktIdx * chunkPayloadMax
            val len = (encryptedBytes.size - offset).coerceAtMost(chunkPayloadMax)
            val packet = ByteArray(16 + len)
            ByteBuffer.wrap(packet, 0, 16).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(CAST_RTP_MAGIC)
                putInt(frameId.toInt())
                putShort(pktIdx.toShort())
                putShort(totalChunks.toShort())
                putInt(len)
            }
            if (len > 0) {
                System.arraycopy(encryptedBytes, offset, packet, 16, len)
            }
            socket.send(DatagramPacket(packet, packet.size, address, port))
        }
    }

    private suspend fun runGoogleCastControlServer() {
        try {
            val sslCtx = resolveMutualTlsContext()
            if (sslCtx == null) {
                Log.e(TAG, "mTLS SSLContext unavailable; refusing plaintext :$CAST_CONTROL_PORT fallback")
                _uiState.update { it.copy(statusMessage = "Cast mTLS initialization failed") }
                return
            }
            val server = (sslCtx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                needClientAuth = true
                bind(InetSocketAddress(CAST_CONTROL_PORT))
            }
            castControlServerSocket = server
            while (scope.isActive) {
                val client = server.accept() as SSLSocket
                scope.launch(Dispatchers.IO) { handleGoogleCastControlClient(client) }
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun handleGoogleCastControlClient(socket: SSLSocket) {
        socket.use { client ->
            runCatching { client.startHandshake() }.onFailure { return }
            val peerCert = runCatching { client.session?.peerCertificates?.firstOrNull() as? X509Certificate }.getOrNull()
            val peerFingerprint = peerCert?.let { cert ->
                runCatching {
                    MessageDigest.getInstance("SHA-256")
                        .digest(cert.encoded)
                        .joinToString("") { "%02x".format(it) }
                }.getOrNull()
            }.orEmpty()
            val peerIp = client.inetAddress?.hostAddress.orEmpty()

            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val writer = PrintWriter(client.getOutputStream(), true)
            while (true) {
                val line = reader.readLine() ?: break
                val req = runCatching { JSONObject(line) }.getOrNull() ?: continue
                when (req.optString("type")) {
                    "CONNECT" -> {
                        writer.println(JSONObject().put("type", "CONNECTED").put("protocolVersion", 2).toString())
                    }
                    "PING" -> {
                        writer.println(JSONObject().put("type", "PONG").toString())
                    }
                    "GET_STATUS" -> {
                        writer.println(
                            JSONObject()
                                .put("type", "RECEIVER_STATUS")
                                .put("friendlyName", _uiState.value.receiverDeviceName)
                                .put("udpPort", CAST_RTP_PORT)
                                .toString()
                        )
                    }
                    "OFFER" -> {
                        val sessionId = req.optString("sessionId").ifBlank { UUID.randomUUID().toString() }
                        val peerName = req.optString("peerName").ifBlank { peerIp.ifBlank { "Cast Peer" } }
                        val ephPubB64 = req.optString("ephX25519Pub")
                        val ivB64 = req.optString("aesIvMask")
                        val senderEphPub = runCatching { Base64.decode(ephPubB64, Base64.NO_WRAP) }.getOrNull()
                        val ivMask = runCatching { Base64.decode(ivB64, Base64.NO_WRAP) }.getOrNull()
                        if (senderEphPub == null || senderEphPub.size != 32 || ivMask == null || ivMask.size != 16) {
                            writer.println(
                                JSONObject()
                                    .put("type", "CAST_DECLINE")
                                    .put("sessionId", sessionId)
                                    .put("reason", "invalid_key_exchange")
                                    .toString()
                            )
                            continue
                        }

                        val accepted = awaitPeerCastConsent(
                            PendingCastConsent(
                                sessionId = sessionId,
                                peerName = peerName,
                                peerIp = peerIp,
                                protocol = CastProtocolType.GOOGLE_CAST,
                                peerCertFingerprint = peerFingerprint,
                                requestedAtMs = System.currentTimeMillis(),
                                isPullRequest = false
                            )
                        )
                        if (!accepted) {
                            writer.println(
                                JSONObject()
                                    .put("type", "CAST_DECLINE")
                                    .put("sessionId", sessionId)
                                    .put("reason", "declined_or_timeout")
                                    .toString()
                            )
                            continue
                        }

                        val rxEph = HardenedPakeAuth.generateEphemeralKeyPair()
                        val sharedSecret = HardenedPakeAuth.computeEphemeralSharedSecret(rxEph.privateKey, senderEphPub)
                        val derivedAesKey = BlindTagGenerator.hkdfSha256(
                            ikm = sharedSecret,
                            salt = ivMask,
                            info = CAST_HKDF_INFO,
                            length = 16
                        )
                        sessionAesKey = derivedAesKey
                        sessionAesIvMask = ivMask
                        receiverStreamCipher = CastStreamCipher(derivedAesKey, ivMask)

                        writer.println(
                            JSONObject()
                                .put("type", "ANSWER")
                                .put("result", "ok")
                                .put("sessionId", sessionId)
                                .put("udpPort", CAST_RTP_PORT)
                                .put("ephX25519Pub", Base64.encodeToString(rxEph.publicKey, Base64.NO_WRAP))
                                .toString()
                        )
                        _uiState.update {
                            it.copy(
                                mode = CastOperatingMode.RECEIVER_STREAMING,
                                pendingConsent = null,
                                statusMessage = "Receiving Google Cast mTLS stream from $peerName ($peerIp)"
                            )
                        }
                    }
                    "CAST_REQUEST" -> {
                        val sessionId = req.optString("sessionId").ifBlank { UUID.randomUUID().toString() }
                        val peerName = req.optString("peerName").ifBlank { peerIp.ifBlank { "Bridge Peer" } }
                        val accepted = awaitPeerCastConsent(
                            PendingCastConsent(
                                sessionId = sessionId,
                                peerName = peerName,
                                peerIp = peerIp,
                                protocol = CastProtocolType.BRIDGE_DIRECT,
                                peerCertFingerprint = peerFingerprint,
                                requestedAtMs = System.currentTimeMillis(),
                                isPullRequest = true
                            )
                        )
                        if (accepted) {
                            writer.println(
                                JSONObject()
                                    .put("type", "CAST_ACCEPTED")
                                    .put("sessionId", sessionId)
                                    .toString()
                            )
                        } else {
                            writer.println(
                                JSONObject()
                                    .put("type", "CAST_DECLINE")
                                    .put("sessionId", sessionId)
                                    .put("reason", "declined_or_timeout")
                                    .toString()
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitPeerCastConsent(consent: PendingCastConsent): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConsentDecisions[consent.sessionId] = deferred
        _uiState.update {
            it.copy(
                mode = CastOperatingMode.AWAITING_CONSENT,
                pendingConsent = consent,
                statusMessage = if (consent.isPullRequest) {
                    "${consent.peerName} requested to view your screen"
                } else {
                    "Incoming cast request from ${consent.peerName}"
                }
            )
        }
        val decision = withTimeoutOrNull(CONSENT_TIMEOUT_MS) {
            deferred.await()
        } ?: false
        pendingConsentDecisions.remove(consent.sessionId)
        _uiState.update { state ->
            if (state.pendingConsent?.sessionId == consent.sessionId) {
                state.copy(
                    pendingConsent = null,
                    mode = if (!decision) {
                        if (state.receiverEnabled) CastOperatingMode.RECEIVER_READY else CastOperatingMode.IDLE
                    } else {
                        state.mode
                    },
                    statusMessage = if (!decision) "Cast request timed out or declined" else state.statusMessage
                )
            } else {
                state
            }
        }
        return decision
    }

    @Volatile
    private var authorizedMiracastSourceIp: String? = null

    private suspend fun runMiracastRtspControlServer() {
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(MIRACAST_RTSP_PORT))
            miracastRtspServerSocket = server
            while (scope.isActive) {
                val client = server.accept()
                scope.launch(Dispatchers.IO) { handleMiracastRtspClient(client) }
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun handleMiracastRtspClient(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        if (remoteIp.isBlank()) {
            runCatching { socket.close() }
            return
        }
        val approved = authorizedMiracastSourceIp == remoteIp || awaitPeerCastConsent(
            PendingCastConsent(
                sessionId = "miracast-$remoteIp-${System.currentTimeMillis()}",
                peerName = "Miracast ($remoteIp)",
                peerIp = remoteIp,
                protocol = CastProtocolType.MIRACAST_WFD
            )
        )
        if (!approved) {
            runCatching { socket.close() }
            return
        }
        authorizedMiracastSourceIp = remoteIp
        socket.use { client ->
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val out = client.getOutputStream()
            var cseq = 1
            while (true) {
                val requestLine = reader.readLine() ?: break
                if (requestLine.isBlank()) continue
                var contentLength = 0
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                    if (header.startsWith("CSeq:", ignoreCase = true)) {
                        cseq = header.substringAfter(":").trim().toIntOrNull() ?: cseq
                    } else if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = header.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }
                if (contentLength > 0) {
                    val bodyChars = CharArray(contentLength)
                    reader.read(bodyChars, 0, contentLength)
                }

                val response = when {
                    requestLine.startsWith("OPTIONS") -> MpegTsRtpPacketizer.buildRtspResponse(
                        cseq = cseq,
                        extraHeaders = mapOf("Public" to "org.fa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, TEARDOWN")
                    )
                    requestLine.startsWith("GET_PARAMETER") -> MpegTsRtpPacketizer.buildRtspResponse(
                        cseq = cseq,
                        body = "wfd_video_formats: 00 00 02 02 0001FFFF 1FFFFFFF 00000FFF 00 0000 0000 00 none none\r\n" +
                            "wfd_client_rtp_ports: RTP/AVP/UDP;unicast $MIRACAST_RTP_PORT 0 mode=play\r\n"
                    )
                    requestLine.startsWith("SETUP") -> MpegTsRtpPacketizer.buildRtspResponse(
                        cseq = cseq,
                        extraHeaders = mapOf(
                            "Transport" to "RTP/AVP/UDP;unicast;client_port=$MIRACAST_RTP_PORT;server_port=$MIRACAST_RTP_PORT",
                            "Session" to "BRIDGEWFD01;timeout=60"
                        )
                    )
                    requestLine.startsWith("PLAY") -> {
                        _uiState.update {
                            it.copy(
                                mode = CastOperatingMode.RECEIVER_STREAMING,
                                statusMessage = "Receiving Miracast WFD stream from ${client.inetAddress?.hostAddress}"
                            )
                        }
                        MpegTsRtpPacketizer.buildRtspResponse(cseq = cseq, extraHeaders = mapOf("Session" to "BRIDGEWFD01"))
                    }
                    else -> MpegTsRtpPacketizer.buildRtspResponse(cseq = cseq)
                }
                out.write(response.toByteArray())
                out.flush()
            }
        }
    }

    private data class ReassemblyEntry(
        val slots: Array<ByteArray?>,
        val createdAtMs: Long
    )

    private suspend fun runRtpReceiverLoop(port: Int, isMiracast: Boolean) {
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            if (isMiracast) {
                miracastRtpSocket = socket
            } else {
                castRtpSocket = socket
            }
            val buf = ByteArray(65535)
            val reassembly = LinkedHashMap<Int, ReassemblyEntry>()

            while (scope.isActive) {
                val pkt = DatagramPacket(buf, buf.size)
                socket.receive(pkt)
                if (isMiracast) {
                    val expectedIp = authorizedMiracastSourceIp
                    val actualIp = pkt.address?.hostAddress.orEmpty()
                    if (expectedIp.isNullOrBlank() || actualIp != expectedIp) continue
                }
                if (pkt.length <= 12) continue
                val copy = pkt.data.copyOfRange(0, pkt.length)
                val magic = ByteBuffer.wrap(copy, 0, 4).order(ByteOrder.BIG_ENDIAN).int

                if (!isMiracast && magic == CAST_RTP_MAGIC && copy.size >= 16) {
                    val now = System.currentTimeMillis()
                    val iter = reassembly.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if (now - entry.value.createdAtMs > REASSEMBLY_STALE_MS) {
                            iter.remove()
                        }
                    }
                    while (reassembly.size > MAX_REASSEMBLY_ENTRIES) {
                        val oldestKey = reassembly.keys.firstOrNull() ?: break
                        reassembly.remove(oldestKey)
                    }

                    val header = ByteBuffer.wrap(copy, 4, 12).order(ByteOrder.BIG_ENDIAN)
                    val frameId = header.int
                    val pktIdx = header.short.toInt() and 0xFFFF
                    val totalPkts = (header.short.toInt() and 0xFFFF).coerceAtLeast(1)
                    val payloadLen = header.int.coerceIn(0, copy.size - 16)
                    val slice = copy.copyOfRange(16, 16 + payloadLen)

                    val entry = reassembly.getOrPut(frameId) {
                        ReassemblyEntry(arrayOfNulls(totalPkts), now)
                    }
                    if (pktIdx < entry.slots.size) {
                        entry.slots[pktIdx] = slice
                    }
                    if (entry.slots.all { it != null }) {
                        reassembly.remove(frameId)
                        val totalBytes = entry.slots.sumOf { it?.size ?: 0 }
                        val merged = ByteArray(totalBytes)
                        var pos = 0
                        for (part in entry.slots) {
                            if (part != null) {
                                System.arraycopy(part, 0, merged, pos, part.size)
                                pos += part.size
                            }
                        }
                        val decrypted = receiverStreamCipher.transform(merged, frameId.toLong())
                        videoDecoder.feedAccessUnit(decrypted)
                        val rxCount = framesReceivedCounter.incrementAndGet()
                        val ackCount = rtcpAckCounter.incrementAndGet()
                        if (rxCount == 1L || now - lastReceiverUiEmitMs >= UI_TELEMETRY_THROTTLE_MS) {
                            lastReceiverUiEmitMs = now
                            _uiState.update { state ->
                                state.copy(
                                    mode = CastOperatingMode.RECEIVER_STREAMING,
                                    telemetry = state.telemetry.copy(
                                        framesReceived = rxCount,
                                        rtcpAckCount = ackCount
                                    )
                                )
                            }
                        }
                    }
                } else {
                    val nalPayload = MpegTsRtpPacketizer.depacketizeMiracastRtpToPayload(copy)
                    if (nalPayload.isNotEmpty()) {
                        videoDecoder.feedAccessUnit(nalPayload)
                        val rxCount = framesReceivedCounter.incrementAndGet()
                        val now = System.currentTimeMillis()
                        if (rxCount == 1L || now - lastReceiverUiEmitMs >= UI_TELEMETRY_THROTTLE_MS) {
                            lastReceiverUiEmitMs = now
                            _uiState.update { state ->
                                state.copy(
                                    mode = CastOperatingMode.RECEIVER_STREAMING,
                                    telemetry = state.telemetry.copy(
                                        framesReceived = rxCount
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun performGoogleCastSenderHandshake(
        targetIp: String,
        aesIvMask: ByteArray
    ): Boolean {
        val sslCtx = resolveMutualTlsContext() ?: return false
        return try {
            (sslCtx.socketFactory.createSocket() as SSLSocket).use { socket ->
                preferredNetworkProvider?.invoke(targetIp)?.let { net ->
                    runCatching { net.bindSocket(socket) }
                }
                socket.connect(InetSocketAddress(targetIp, CAST_CONTROL_PORT), 2500)
                socket.startHandshake()
                val writer = PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                writer.println(JSONObject().put("type", "CONNECT").toString())
                reader.readLine()

                val eph = HardenedPakeAuth.generateEphemeralKeyPair()
                val sessionId = UUID.randomUUID().toString()
                val offer = JSONObject()
                    .put("type", "OFFER")
                    .put("sessionId", sessionId)
                    .put("peerName", Build.MODEL)
                    .put("codec", "video/avc")
                    .put("ephX25519Pub", Base64.encodeToString(eph.publicKey, Base64.NO_WRAP))
                    .put("aesIvMask", Base64.encodeToString(aesIvMask, Base64.NO_WRAP))
                writer.println(offer.toString())

                val ansLine = reader.readLine() ?: return false
                val ans = runCatching { JSONObject(ansLine) }.getOrNull() ?: return false
                if (ans.optString("type") != "ANSWER" || ans.optString("result") != "ok") {
                    return false
                }
                val peerEphPubB64 = ans.optString("ephX25519Pub")
                val peerEphPub = runCatching { Base64.decode(peerEphPubB64, Base64.NO_WRAP) }.getOrNull()
                    ?: return false
                if (peerEphPub.size != 32) return false

                val sharedSecret = HardenedPakeAuth.computeEphemeralSharedSecret(eph.privateKey, peerEphPub)
                val derivedAesKey = BlindTagGenerator.hkdfSha256(
                    ikm = sharedSecret,
                    salt = aesIvMask,
                    info = CAST_HKDF_INFO,
                    length = 16
                )
                sessionAesKey = derivedAesKey
                senderStreamCipher = CastStreamCipher(derivedAesKey, aesIvMask)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun performMiracastRtspSenderHandshake(targetIp: String): Boolean {
        return try {
            Socket().use { socket ->
                preferredNetworkProvider?.invoke(targetIp)?.let { net ->
                    runCatching { net.bindSocket(socket) }
                }
                socket.connect(InetSocketAddress(targetIp, MIRACAST_RTSP_PORT), 1500)
                val out = socket.getOutputStream()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val setupReq = "SETUP rtsp://$targetIp/wfd1.0/streamid=0 RTSP/1.0\r\n" +
                    "CSeq: 1\r\n" +
                    "Transport: RTP/AVP/UDP;unicast;client_port=$MIRACAST_RTP_PORT\r\n\r\n"
                out.write(setupReq.toByteArray())
                out.flush()
                reader.readLine()
                val playReq = "PLAY rtsp://$targetIp/wfd1.0/streamid=0 RTSP/1.0\r\n" +
                    "CSeq: 2\r\n" +
                    "Session: BRIDGEWFD01\r\n\r\n"
                out.write(playReq.toByteArray())
                out.flush()
                val line = reader.readLine()
                line != null && line.contains("200")
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun registerGoogleCastMdnsService() {
        val mgr = nsdManager ?: return
        unregisterGoogleCastMdnsService()
        val desiredName = "Bridge-${Build.MODEL.replace(" ", "-")}-${UUID.randomUUID().toString().take(4)}"
        registeredMdnsServiceName = desiredName
        val info = NsdServiceInfo().apply {
            serviceName = desiredName
            serviceType = GOOGLE_CAST_SERVICE_TYPE
            port = CAST_CONTROL_PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                registeredMdnsServiceName = serviceInfo.serviceName
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        nsdRegistrationListener = listener
        try {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterGoogleCastMdnsService() {
        val mgr = nsdManager ?: return
        nsdRegistrationListener?.let {
            try {
                mgr.unregisterService(it)
            } catch (_: Throwable) {
            }
        }
        nsdRegistrationListener = null
        registeredMdnsServiceName = null
    }

    private fun stopReceiverServers() {
        receiverServerJob?.cancel()
        receiverServerJob = null
        rtpReceiveJob?.cancel()
        rtpReceiveJob = null
        unregisterGoogleCastMdnsService()
        pendingConsentDecisions.values.forEach { it.complete(false) }
        pendingConsentDecisions.clear()
        MpegTsRtpPacketizer.resetMiracastDepacketizer()
        try {
            castControlServerSocket?.close()
        } catch (_: Throwable) {
        }
        castControlServerSocket = null
        try {
            miracastRtspServerSocket?.close()
        } catch (_: Throwable) {
        }
        miracastRtspServerSocket = null
        try {
            castRtpSocket?.close()
        } catch (_: Throwable) {
        }
        castRtpSocket = null
        try {
            miracastRtpSocket?.close()
        } catch (_: Throwable) {
        }
        miracastRtpSocket = null
        videoDecoder.stop()
        _uiState.update { it.copy(pendingConsent = null) }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("BridgeCastMulticastLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun publishDiscoveredSinks() {
        _uiState.update { it.copy(discoveredSinks = discoveredSinkMap.values.sortedBy { s -> s.friendlyName }) }
    }

    companion object {
        private const val TAG = "UniversalCastEngine"
        const val GOOGLE_CAST_SERVICE_TYPE = "_googlecast._tcp."
        const val CAST_CONTROL_PORT = 8009
        const val CAST_RTP_PORT = 23456
        const val MIRACAST_RTSP_PORT = 7236
        const val MIRACAST_RTP_PORT = 19000
        private const val CAST_RTP_MAGIC = 0x53424353 // 'SBCS'
        private const val CONSENT_TIMEOUT_MS = 15_000L
        private const val REASSEMBLY_STALE_MS = 150L
        private const val MAX_REASSEMBLY_ENTRIES = 32
        private const val UI_TELEMETRY_THROTTLE_MS = 250L
        private val CAST_HKDF_INFO = "bridge-cast-aes128-ctr-v1".toByteArray(Charsets.UTF_8)
    }
}
