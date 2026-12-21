package com.omni.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import android.util.Base64
import com.omni.bridge.security.BlindTagGenerator
import com.omni.bridge.security.PairingChallengeAuth
import com.omni.bridge.security.XChaCha20Poly1305Engine
import com.omni.bridge.transport.CanonicalPeerResolver
import com.omni.bridge.transport.UnifiedDiscoveryArbiter
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

@Serializable
data class UdpDiscoveryBeacon(
    val magic: String = "OMNISYNC_V4",
    val deviceId: String,
    val deviceName: String,
    val tcpPort: Int = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
    val isHubRole: Boolean = true,
    val topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    val timestampMs: Long = System.currentTimeMillis(),
    val blindTagHex: String = ""
)

data class DiscoveredLanPeer(
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val tcpPort: Int = LanDiscoveryAndTcpTransport.TCP_CONTROL_PORT,
    val topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    val isHubRole: Boolean = true,
    val lastSeenEpochMs: Long = System.currentTimeMillis(),
    val blindTagHex: String = "",
    val isBlindTagVerified: Boolean = false
)

/**
 * Layer 1 LAN / Hotspot / Wi-Fi Direct TCP Transport:
 * - Mutual TLS 1.3/1.2 transport via [tlsContextProvider] (KeyStore-backed X.509 certificates).
 * - Rotating 8-byte [BlindTagGenerator] privacy tags embedded in UDP beacons & mDNS/NSD TXT records.
 * - Cert-bound [PairingChallengeAuth] challenge-response verification over TCP.
 * - Role-filtered discovery (Receiver sees Hosts/Simultaneous; Host sees Receivers/Simultaneous).
 * - Explicit 1-tap connect style: NEVER auto-connects on UDP beacon or NSD discovery;
 *   publishes available peers in [discoveredLanPeers] for explicit 1-tap connect.
 * - Deterministic TCP tie-breaking keeps the exact same socket on both devices when dual-connecting.
 */
class LanDiscoveryAndTcpTransport(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: String,
    private val localDeviceName: String,
    private val localHandshakeProvider: (() -> ControlPacket.HandshakeHelloPacket)? = null,
    private val peerAuthVerifier: ((deviceId: String, sessionAuthToken: String) -> Boolean)? = null,
    private val isLowBatteryGatedProvider: () -> Boolean = { false },
    private val tlsContextProvider: (() -> SSLContext?)? = null,
    private val blindTagSecretProvider: (() -> ByteArray?)? = null,
    private val localCertFingerprintProvider: (() -> String)? = null,
    private val pairingSecretProvider: (() -> String)? = null,
    private val onPeerEndpointDiscovered: (peerId: String, host: String, tcpPort: Int, transport: TransportType) -> Unit,
    private val onPacketReceived: (peerId: String, packet: ControlPacket, transport: TransportType) -> Unit,
    private val onPeerDisconnected: (peerId: String, transport: TransportType) -> Unit,
    private val onSocketConnected: (peerId: String, remoteIp: String) -> Unit = { _, _ -> },
    private val onSocketConnectFailed: (peerIdOrHost: String, reason: String) -> Unit = { _, _ -> },
    private val localDeviceNameProvider: (() -> String)? = null,
    private val preferredNetworkProvider: ((host: String) -> Network?)? = null,
    private val isPeerPinnedProvider: (String) -> Boolean = { false },
    private val isPeerForgottenProvider: (String) -> Boolean = { false },
    private val customTcpPort: Int = TCP_CONTROL_PORT,
    private val inboundTlsContextProvider: (() -> SSLContext?)? = null,
    private val discoveryArbiter: UnifiedDiscoveryArbiter? = null,
    private val showAllDiscoveryRolesProvider: () -> Boolean = { true }
) {
    fun getBoundTcpPort(): Int = tcpServerSocket?.localPort?.takeIf { it > 0 } ?: customTcpPort
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val nsdResolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolvingNsd = AtomicBoolean(false)

    @Volatile
    private var lastObservedPrimaryIpv4: String? = null

    private var tcpServerSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    private var tcpAcceptJob: Job? = null
    private var udpListenJob: Job? = null
    private var udpBeaconJob: Job? = null
    private var staleLanPruneJob: Job? = null

    @Volatile
    var listeningPort: Int = customTcpPort
        private set

    private val connectionRekeyLock = Any()
    private val activeConnections = ConcurrentHashMap<String, PeerTcpConnection>()
    private val connectingHosts = ConcurrentHashMap.newKeySet<String>()
    private val discoveredLanMap = ConcurrentHashMap<String, DiscoveredLanPeer>()
    private val _discoveredLanPeers = MutableStateFlow<List<DiscoveredLanPeer>>(emptyList())
    val discoveredLanPeers: StateFlow<List<DiscoveredLanPeer>> = _discoveredLanPeers.asStateFlow()

    @Volatile
    var isHubRole: Boolean = true

    @Volatile
    var localTopologyMode: TopologyMode = TopologyMode.HOST

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    private var fastBeaconWindowUntilMs: Long = 0L

    private data class PeerTcpConnection(
        @Volatile var peerId: String,
        val remoteIp: String,
        val isInbound: Boolean,
        val socket: Socket,
        val writer: BufferedWriter,
        @Volatile var readerJob: Job? = null,
        @Volatile var isAuthenticated: Boolean = false,
        @Volatile var pendingChallengeNonceHex: String = "",
        val connectedAtMs: Long = System.currentTimeMillis(),
        @Volatile var lastActivityAtMs: Long = System.currentTimeMillis(),
        @Volatile var peerCertFingerprintSha256: String = ""
    ) {
        private val writeLock = Any()

        fun sendLine(line: String): Boolean {
            return runCatching {
                synchronized(writeLock) {
                    writer.write(line)
                    writer.newLine()
                    writer.flush()
                }
                true
            }.getOrDefault(false)
        }

        fun close() {
            readerJob?.cancel()
            runCatching { writer.close() }
            runCatching { socket.close() }
        }
    }

    fun start(
        hubMode: Boolean = true,
        topologyMode: TopologyMode = if (hubMode) TopologyMode.HOST else TopologyMode.RECEIVER
    ) {
        val roleChanged = isHubRole != hubMode || localTopologyMode != topologyMode
        isHubRole = hubMode
        localTopologyMode = topologyMode
        fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
        if (isRunning) {
            if (tcpAcceptJob?.isActive != true) startTcpServer()
            if (udpListenJob?.isActive != true) startUdpListener()
            if (staleLanPruneJob?.isActive != true) startStaleLanPeerPruner()
            if (roleChanged || registrationListener == null) {
                unregisterNsdService()
                registerNsdService()
            }
            if (discoveryListener == null) {
                startNsdDiscovery()
            }
            startUdpBeaconSender()
            publishDiscoveredLanPeers()
            return
        }
        isRunning = true
        lastObservedPrimaryIpv4 = getPrimaryLocalIpv4()
        acquireMulticastLock()
        startTcpServer()
        startUdpListener()
        startUdpBeaconSender()
        startStaleLanPeerPruner()
        registerNsdService()
        startNsdDiscovery()
        registerWifiNetworkCallback()
    }

    fun stop() {
        isRunning = false
        unregisterWifiNetworkCallback()
        unregisterNsdService()
        stopNsdDiscovery()
        nsdResolveQueue.clear()
        isResolvingNsd.set(false)
        releaseMulticastLock()

        tcpAcceptJob?.cancel()
        udpListenJob?.cancel()
        udpBeaconJob?.cancel()
        staleLanPruneJob?.cancel()
        tcpAcceptJob = null
        udpListenJob = null
        udpBeaconJob = null
        staleLanPruneJob = null

        runCatching { tcpServerSocket?.close() }
        runCatching { udpSocket?.close() }
        tcpServerSocket = null
        udpSocket = null

        connectingHosts.clear()
        discoveredLanMap.clear()
        _discoveredLanPeers.value = emptyList()
        activeConnections.values.forEach { it.close() }
        activeConnections.clear()
    }

    /**
     * Pauses active NSD discovery and periodic UDP beacons while preserving any live authenticated
     * TCP sockets and server listener so background CPU and battery stay near zero when idle.
     */
    fun pauseIdleDiscovery() {
        if (!isRunning) return
        stopNsdDiscovery()
        udpBeaconJob?.cancel()
        udpBeaconJob = null
        if (activeConnections.isEmpty()) {
            releaseMulticastLock()
        }
    }

    /**
     * Resumes NSD discovery and UDP beacons when a scan or broadcast lease is acquired.
     */
    fun resumeDiscovery() {
        if (!isRunning) return
        fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
        acquireMulticastLock()
        if (udpListenJob?.isActive != true) startUdpListener()
        if (discoveryListener == null) startNsdDiscovery()
        if (udpBeaconJob?.isActive != true) startUdpBeaconSender()
    }

    private fun startStaleLanPeerPruner() {
        staleLanPruneJob?.cancel()
        staleLanPruneJob = scope.launch {
            while (isActive && isRunning) {
                delay(LAN_STALE_PRUNE_INTERVAL_MS)
                if (discoveredLanMap.isNotEmpty()) {
                    publishDiscoveredLanPeers()
                }
            }
        }
    }

    fun updateRoleFilter(hubMode: Boolean, topologyMode: TopologyMode) {
        val roleChanged = isHubRole != hubMode || localTopologyMode != topologyMode
        isHubRole = hubMode
        localTopologyMode = topologyMode
        fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
        if (isRunning) {
            if (tcpAcceptJob?.isActive != true) startTcpServer()
            if (udpListenJob?.isActive != true) startUdpListener()
            if (roleChanged || registrationListener == null) {
                unregisterNsdService()
                registerNsdService()
            }
            if (discoveryListener == null) {
                startNsdDiscovery()
            }
            startUdpBeaconSender()
        }
        publishDiscoveredLanPeers()
    }

    private fun isRoleCompatible(remoteMode: TopologyMode): Boolean {
        if (showAllDiscoveryRolesProvider()) return true
        if (localTopologyMode == TopologyMode.SIMULTANEOUS || remoteMode == TopologyMode.SIMULTANEOUS) {
            return true
        }
        return localTopologyMode != remoteMode
    }

    fun getPeerCertFingerprint(peerIdOrIp: String): String {
        val clean = peerIdOrIp.trim()
        if (clean.isEmpty()) return ""
        val normIp = CanonicalPeerResolver.normalizeClientIp(clean)
        val conn = activeConnections[clean]
            ?: activeConnections.values.firstOrNull {
                it.peerId.equals(clean, ignoreCase = true) ||
                    (normIp.isNotBlank() && CanonicalPeerResolver.normalizeClientIp(it.remoteIp) == normIp) ||
                    (normIp.isNotBlank() && it.peerId.startsWith("lan-in-", ignoreCase = true) && it.peerId.contains(normIp))
            }
        return conn?.peerCertFingerprintSha256.orEmpty()
    }

    fun getSoleUnauthenticatedPeerCertFingerprint(): String =
        activeConnections.values
            .filter { !it.isAuthenticated && it.peerCertFingerprintSha256.isNotBlank() }
            .singleOrNull()
            ?.peerCertFingerprintSha256
            .orEmpty()

    fun getPeerIdByClientIp(rawClientIp: String): String? {
        val cleanIp = CanonicalPeerResolver.normalizeClientIp(rawClientIp)
        if (cleanIp.isEmpty()) return null
        return activeConnections.values.firstOrNull {
            it.isAuthenticated && CanonicalPeerResolver.normalizeClientIp(it.remoteIp) == cleanIp
        }?.peerId
    }

    fun markPeerAuthenticated(peerId: String) {
        val clean = peerId.trim()
        if (clean.isEmpty()) return
        activeConnections[clean]?.isAuthenticated = true
        activeConnections.values.forEach { conn ->
            if (conn.peerId.equals(clean, ignoreCase = true)) {
                conn.isAuthenticated = true
            }
        }
    }

    private fun publishDiscoveredLanPeers() {
        val cutoff = System.currentTimeMillis() - LAN_DISCOVERY_STALE_MS
        discoveredLanMap.entries.removeIf { it.value.lastSeenEpochMs < cutoff }
        _discoveredLanPeers.value = discoveredLanMap.values
            .filter { peer ->
                isRoleCompatible(peer.topologyMode) &&
                    !activeConnections.containsKey(peer.deviceId)
            }
            .sortedWith(
                compareByDescending<DiscoveredLanPeer> {
                    it.topologyMode != localTopologyMode
                }.thenBy { it.deviceName.lowercase() }
            )
    }

    suspend fun tryFastConnectToHost(
        host: String,
        port: Int = TCP_CONTROL_PORT,
        expectedPeerId: String? = null,
        timeoutMs: Int = 450
    ): Boolean = withContext(Dispatchers.IO) {
        if (host.isBlank() || isLocalAddress(host)) return@withContext false
        val normHost = CanonicalPeerResolver.normalizeClientIp(host)
        val now = System.currentTimeMillis()
        val existingById = expectedPeerId?.let { activeConnections[it] }
        if (existingById != null) {
            if (!existingById.socket.isClosed && existingById.isAuthenticated && (now - existingById.lastActivityAtMs) < STALE_SOCKET_IDLE_MS) {
                return@withContext true
            }
            if (existingById.socket.isClosed || (now - existingById.lastActivityAtMs) >= STALE_SOCKET_IDLE_MS) {
                removeConnection(existingById.peerId, expectedConn = existingById)
            }
        }
        val existingByIp = activeConnections.values.firstOrNull {
            CanonicalPeerResolver.normalizeClientIp(it.remoteIp) == normHost
        }
        if (existingByIp != null) {
            if (!existingByIp.socket.isClosed && existingByIp.isAuthenticated && (now - existingByIp.lastActivityAtMs) < STALE_SOCKET_IDLE_MS) {
                return@withContext true
            }
            if (existingByIp.socket.isClosed || (now - existingByIp.lastActivityAtMs) >= STALE_SOCKET_IDLE_MS) {
                removeConnection(existingByIp.peerId, expectedConn = existingByIp)
            }
        }

        var rawSocket: Socket? = null
        try {
            val socket = openClientSocketWithOptionalTls(host, port, timeoutMs)
            rawSocket = socket
            handleConnectedSocket(socket, fallbackPeerId = expectedPeerId ?: "lan-$host", isInbound = false)
            rawSocket = null
            true
        } catch (_: Exception) {
            runCatching { rawSocket?.close() }
            false
        }
    }

    fun connectToHost(host: String, port: Int = TCP_CONTROL_PORT, expectedPeerId: String? = null) {
        val targetId = expectedPeerId?.takeIf { it.isNotBlank() } ?: host
        if (host.isBlank() || isLocalAddress(host)) {
            onSocketConnectFailed(targetId, "Invalid or local host address")
            return
        }
        val normHost = CanonicalPeerResolver.normalizeClientIp(host)
        val now = System.currentTimeMillis()
        val existingById = expectedPeerId?.let { activeConnections[it] }
        if (existingById != null) {
            if (!existingById.socket.isClosed && existingById.isAuthenticated && (now - existingById.lastActivityAtMs) < STALE_SOCKET_IDLE_MS) {
                onSocketConnected(existingById.peerId, normHost)
                return
            }
            if (existingById.socket.isClosed || (now - existingById.lastActivityAtMs) >= STALE_SOCKET_IDLE_MS) {
                removeConnection(existingById.peerId, expectedConn = existingById)
            }
        }
        val existingByIp = activeConnections.values.firstOrNull {
            CanonicalPeerResolver.normalizeClientIp(it.remoteIp) == normHost && !it.socket.isClosed
        }
        if (existingByIp != null) {
            if (existingByIp.isAuthenticated && (now - existingByIp.lastActivityAtMs) < STALE_SOCKET_IDLE_MS) {
                onSocketConnected(existingByIp.peerId, normHost)
                return
            }
            if (!existingByIp.isAuthenticated && (now - existingByIp.connectedAtMs) < UNAUTH_PAIRING_TIMEOUT_MS) {
                onSocketConnected(existingByIp.peerId, normHost)
                return
            }
            if ((now - existingByIp.lastActivityAtMs) >= STALE_SOCKET_IDLE_MS ||
                (!existingByIp.isAuthenticated && (now - existingByIp.connectedAtMs) >= UNAUTH_PAIRING_TIMEOUT_MS)
            ) {
                removeConnection(existingByIp.peerId, expectedConn = existingByIp)
            }
        }
        if (!connectingHosts.add(normHost)) return

        scope.launch {
            var rawSocket: Socket? = null
            try {
                if (!isRunning) {
                    onSocketConnectFailed(targetId, "LAN transport is not running")
                    return@launch
                }
                val socket = withTimeoutOrNull(12_000L) {
                    withContext(Dispatchers.IO) {
                        openClientSocketWithOptionalTls(host, port, 3_000)
                    }
                }
                if (socket == null) {
                    onSocketConnectFailed(targetId, "Wi-Fi connection timed out")
                    return@launch
                }
                rawSocket = socket
                if (!isRunning) {
                    runCatching { socket.close() }
                    onSocketConnectFailed(targetId, "LAN transport stopped")
                    return@launch
                }
                handleConnectedSocket(socket, fallbackPeerId = expectedPeerId ?: "lan-$host", isInbound = false)
                rawSocket = null
            } catch (e: Exception) {
                Log.d(TAG, "TCP connect to $host:$port failed: ${e.message}")
                onSocketConnectFailed(targetId, e.message ?: "TCP connection failed")
            } finally {
                runCatching { rawSocket?.close() }
                connectingHosts.remove(normHost)
            }
        }
    }

    private fun createOutboundRawSocket(host: String): Socket {
        val preferred = preferredNetworkProvider?.invoke(host)
        if (preferred != null) {
            runCatching {
                return Socket().also { preferred.bindSocket(it) }
            }
        }
        return Socket()
    }

    private fun openClientSocketWithOptionalTls(host: String, port: Int, timeoutMs: Int): Socket {
        val baseSocket = createOutboundRawSocket(host).apply {
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(host, port), timeoutMs)
        }
        val sslCtx = tlsContextProvider?.invoke() ?: return baseSocket
        return try {
            val sslSock = sslCtx.socketFactory.createSocket(baseSocket, host, port, true) as SSLSocket
            sslSock.soTimeout = TLS_HANDSHAKE_TIMEOUT_MS
            sslSock.enabledProtocols = sslSock.supportedProtocols.filter {
                it == "TLSv1.3" || it == "TLSv1.2"
            }.toTypedArray().ifEmpty { sslSock.enabledProtocols }
            sslSock.startHandshake()
            sslSock.soTimeout = 0
            sslSock
        } catch (tlsErr: Exception) {
            runCatching { baseSocket.close() }
            Log.w(TAG, "TLS handshake to $host:$port failed (${tlsErr.message}); cleartext downgrade rejected")
            throw tlsErr
        }
    }

    private fun activeTcpCipherKey32(): ByteArray? {
        val secret = pairingSecretProvider?.invoke()?.takeIf { it.isNotBlank() } ?: return null
        return XChaCha20Poly1305Engine.deriveKey32(
            secretMaterial = secret.toByteArray(StandardCharsets.UTF_8),
            contextInfo = TCP_PACKET_SEAL_CONTEXT
        )
    }

    private fun sealLineForWire(rawJson: String, conn: PeerTcpConnection, packet: ControlPacket): String {
        // Skip redundant static-key XChaCha20 double encryption when the TCP socket is already mTLS encrypted
        if (conn.socket is SSLSocket) {
            return rawJson
        }
        if (!conn.isAuthenticated || isPairingControlPacket(packet) || packet is ControlPacket.HandshakeHelloPacket) {
            return rawJson
        }
        val key32 = activeTcpCipherKey32() ?: return rawJson
        val sealed = XChaCha20Poly1305Engine.seal(
            key32 = key32,
            plaintext = rawJson.toByteArray(StandardCharsets.UTF_8),
            associatedData = TCP_PACKET_SEAL_AAD
        )
        val encoded = Base64.encodeToString(sealed, Base64.NO_WRAP or Base64.URL_SAFE)
        return "$XCHACHA_LINE_PREFIX$encoded"
    }

    private fun openLineFromWire(rawLine: String): String? {
        if (!rawLine.startsWith(XCHACHA_LINE_PREFIX)) return rawLine
        val key32 = activeTcpCipherKey32() ?: return null
        val payloadB64 = rawLine.removePrefix(XCHACHA_LINE_PREFIX).trim()
        val sealedBytes = runCatching {
            Base64.decode(payloadB64, Base64.NO_WRAP or Base64.URL_SAFE)
        }.getOrNull() ?: return null
        val opened = XChaCha20Poly1305Engine.open(
            key32 = key32,
            sealedBytes = sealedBytes,
            associatedData = TCP_PACKET_SEAL_AAD
        ) ?: return null
        return String(opened, StandardCharsets.UTF_8)
    }

    fun sendPacket(targetPeerId: String?, packet: ControlPacket): Boolean {
        val raw = PacketCodec.encodePacket(packet)
        val isBroadcastEligible = isPairingControlPacket(packet) || packet is ControlPacket.HandshakeHelloPacket
        if (targetPeerId != null) {
            val conn = activeConnections[targetPeerId]
                ?: activeConnections.values.firstOrNull {
                    it.peerId == targetPeerId || it.remoteIp == targetPeerId.removePrefix("lan-")
                }
                ?: return false
            if (!conn.isAuthenticated && !isBroadcastEligible) return false
            val wireLine = sealLineForWire(raw, conn, packet)
            val sent = conn.sendLine(wireLine)
            if (!sent) removeConnection(conn.peerId, expectedConn = conn)
            return sent
        }
        if (activeConnections.isEmpty()) return false
        var anySent = false
        activeConnections.forEach { (id, conn) ->
            if (!conn.isAuthenticated && !isBroadcastEligible) return@forEach
            val wireLine = sealLineForWire(raw, conn, packet)
            if (conn.sendLine(wireLine)) {
                anySent = true
            } else {
                removeConnection(id, expectedConn = conn)
            }
        }
        return anySent
    }

    fun connectedPeerIds(): Set<String> = activeConnections.keys.toSet()

    fun connectedRemoteIps(): Set<String> =
        activeConnections.values.mapNotNull { conn ->
            if (!conn.isAuthenticated) return@mapNotNull null
            conn.remoteIp.takeIf { it.isNotBlank() && !it.startsWith("lan-") }
        }.toSet()

    fun activeConnectionCount(): Int = activeConnections.size

    fun hasPeer(peerId: String): Boolean = activeConnections.containsKey(peerId) ||
        activeConnections.values.any { it.peerId == peerId || it.remoteIp == peerId.removePrefix("lan-") }

    fun disconnectPeer(peerIdOrIp: String) {
        activeConnections.remove(peerIdOrIp)?.close()
        activeConnections.entries.removeIf { (_, conn) ->
            if (conn.remoteIp == peerIdOrIp || conn.peerId == peerIdOrIp) {
                conn.close()
                true
            } else {
                false
            }
        }
        publishDiscoveredLanPeers()
    }

    private fun startTcpServer() {
        tcpAcceptJob?.cancel()
        tcpAcceptJob = scope.launch {
            runCatching {
                val sslCtx = inboundTlsContextProvider?.invoke() ?: tlsContextProvider?.invoke()
                val server: ServerSocket = if (sslCtx != null) {
                    (sslCtx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                        reuseAddress = true
                        wantClientAuth = true
                        enabledProtocols = supportedProtocols.filter {
                            it == "TLSv1.3" || it == "TLSv1.2"
                        }.toTypedArray().ifEmpty { enabledProtocols }
                        bind(InetSocketAddress(customTcpPort))
                    }
                } else {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(customTcpPort))
                    }
                }
                tcpServerSocket = server
                listeningPort = server.localPort.takeIf { it > 0 } ?: customTcpPort
                while (isActive && isRunning) {
                    val client = server.accept()
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            client.tcpNoDelay = true
                            client.keepAlive = true
                            var capturedCertFp = ""
                            if (client is SSLSocket) {
                                client.soTimeout = TLS_HANDSHAKE_TIMEOUT_MS
                                client.startHandshake()
                                client.soTimeout = 0
                                capturedCertFp = extractPeerCertFingerprint(client)
                            }
                            val remoteIp = CanonicalPeerResolver.normalizeClientIp(client.inetAddress?.hostAddress)
                            handleConnectedSocket(
                                socket = client,
                                fallbackPeerId = "lan-$remoteIp",
                                isInbound = true,
                                peerCertFingerprintSha256 = capturedCertFp
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "Inbound TCP/TLS client failed handshake: ${err.message}")
                            runCatching { client.close() }
                        }
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "TCP server stopped: ${e.message}")
            }
        }
    }

    private fun extractPeerCertFingerprint(socket: Socket): String {
        if (socket !is SSLSocket) return ""
        return runCatching {
            val leaf = socket.session.peerCertificates.firstOrNull() ?: return@runCatching ""
            com.omni.bridge.security.DeviceTlsKeystore.sha256Hex(leaf.encoded)
        }.getOrDefault("")
    }

    private fun handleConnectedSocket(
        socket: Socket,
        fallbackPeerId: String,
        isInbound: Boolean,
        peerCertFingerprintSha256: String = ""
    ) {
        val remoteIp = CanonicalPeerResolver.normalizeClientIp(socket.inetAddress?.hostAddress)
            .ifBlank { fallbackPeerId }
        val resolvedFp = peerCertFingerprintSha256.ifBlank { extractPeerCertFingerprint(socket) }
        // Assign inbound sockets a unique temporary key until HandshakeHelloPacket arrives so that
        // simultaneous cross-connects do not kill each other's outbound socket before rekeyTcpConnection!
        val initialKey = if (isInbound) {
            "lan-in-$remoteIp-${System.nanoTime() and 0xFFFF}"
        } else {
            fallbackPeerId
        }
        val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(socket.inputStream, StandardCharsets.UTF_8))

        val conn = PeerTcpConnection(
            peerId = initialKey,
            remoteIp = remoteIp,
            isInbound = isInbound,
            socket = socket,
            writer = writer,
            readerJob = null,
            peerCertFingerprintSha256 = resolvedFp
        )
        val displaced = activeConnections.put(initialKey, conn)
        if (displaced != null && displaced !== conn) {
            displaced.close()
        }

        val readerJob = scope.launch {
            var currentKey = initialKey
            try {
                val firstLine = withTimeoutOrNull(HANDSHAKE_AUTH_TIMEOUT_MS) {
                    reader.readLine()
                }
                if (firstLine.isNullOrBlank()) {
                    Log.w(TAG, "Closing unauthenticated TCP socket from $remoteIp (handshake timeout)")
                    runCatching { socket.close() }
                    return@launch
                }
                currentKey = processIncomingLine(firstLine, currentKey, remoteIp, socket, conn)
                if (socket.isClosed) return@launch

                while (isActive && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    currentKey = processIncomingLine(line, currentKey, remoteIp, socket, conn)
                    if (socket.isClosed) break
                }
            } catch (e: Exception) {
                Log.d(TAG, "TCP reader closed for $currentKey: ${e.message}")
            } finally {
                removeConnection(currentKey, expectedConn = conn)
            }
        }
        conn.readerJob = readerJob

        localHandshakeProvider?.invoke()?.let { hello ->
            val outgoing = if (!conn.isAuthenticated) {
                hello.copy(capabilities = hello.capabilities.copy(sessionAuthToken = ""))
            } else {
                hello
            }
            conn.sendLine(PacketCodec.encodePacket(outgoing))
        }
        val localFp = localCertFingerprintProvider?.invoke().orEmpty()
        if (isInbound && localFp.isNotBlank() && !pairingSecretProvider?.invoke().isNullOrBlank()) {
            val nonce = PairingChallengeAuth.generateChallengeNonceHex()
            conn.pendingChallengeNonceHex = nonce
            conn.sendLine(
                PacketCodec.encodePacket(
                    ControlPacket.SecurityChallengePacket(
                        senderDeviceId = localDeviceId,
                        challengeNonceHex = nonce,
                        senderCertFingerprintSha256 = localFp
                    )
                )
            )
        }
        onSocketConnected(initialKey, remoteIp)
    }

    private fun processIncomingLine(
        line: String,
        currentKey: String,
        remoteIp: String,
        socket: Socket,
        connRef: PeerTcpConnection
    ): String {
        connRef.lastActivityAtMs = System.currentTimeMillis()
        val isSealed = line.startsWith(XCHACHA_LINE_PREFIX)
        val decodedLine = openLineFromWire(line)
        if (decodedLine == null) {
            Log.w(TAG, "Dropped tampered or undecryptable XChaCha20 TCP frame from $remoteIp")
            return currentKey
        }
        val packet = runCatching { PacketCodec.decodePacket(decodedLine) }.getOrNull() ?: return currentKey
        if (packet is ControlPacket.UnknownControlPacket) return currentKey
        if (!isSealed &&
            socket !is SSLSocket &&
            connRef.isAuthenticated &&
            activeTcpCipherKey32() != null &&
            !isPairingControlPacket(packet) &&
            packet !is ControlPacket.HandshakeHelloPacket
        ) {
            Log.w(TAG, "Dropped unsealed plaintext TCP frame on authenticated non-TLS socket from $remoteIp")
            return currentKey
        }

        // Handle cert-bound HMAC-SHA256 SecurityChallenge / SecurityProof packets transparently
        if (packet is ControlPacket.SecurityChallengePacket) {
            val localFp = localCertFingerprintProvider?.invoke().orEmpty()
            val secret = pairingSecretProvider?.invoke().orEmpty()
            if (localFp.isNotBlank() && secret.isNotBlank()) {
                val proofHex = PairingChallengeAuth.computeProofHex(
                    challengeHex = packet.challengeNonceHex,
                    clientCertFingerprint = localFp,
                    serverCertFingerprint = packet.senderCertFingerprintSha256,
                    pairingCode = secret
                )
                connRef.sendLine(
                    PacketCodec.encodePacket(
                        ControlPacket.SecurityProofPacket(
                            senderDeviceId = localDeviceId,
                            challengeNonceHex = packet.challengeNonceHex,
                            hmacProofHex = proofHex,
                            senderCertFingerprintSha256 = localFp
                        )
                    )
                )
            }
            onPacketReceived(currentKey, packet, TransportType.LAN_MDNS)
            return currentKey
        }
        if (packet is ControlPacket.SecurityProofPacket) {
            val expectedNonce = connRef.pendingChallengeNonceHex
            val localFp = localCertFingerprintProvider?.invoke().orEmpty()
            val secret = pairingSecretProvider?.invoke().orEmpty()
            if (expectedNonce.isNotBlank() && localFp.isNotBlank() && secret.isNotBlank()) {
                val certMatchesSocket = connRef.peerCertFingerprintSha256.isNotBlank() &&
                    connRef.peerCertFingerprintSha256.equals(packet.senderCertFingerprintSha256, ignoreCase = true)
                val valid = certMatchesSocket && PairingChallengeAuth.verifyProof(
                    expectedChallengeHex = expectedNonce,
                    clientCertFingerprint = packet.senderCertFingerprintSha256,
                    serverCertFingerprint = localFp,
                    pairingCode = secret,
                    submittedProofHex = packet.hmacProofHex
                )
                if (valid) {
                    connRef.pendingChallengeNonceHex = ""
                    connRef.isAuthenticated = true
                }
            }
            onPacketReceived(currentKey, packet, TransportType.LAN_MDNS)
            return currentKey
        }

        val canonicalId = when (packet) {
            is ControlPacket.HandshakeHelloPacket -> packet.deviceId
            is ControlPacket.HeartbeatPacket -> packet.state.deviceId
            else -> null
        }
        val token = when (packet) {
            is ControlPacket.HandshakeHelloPacket -> packet.capabilities.sessionAuthToken
            is ControlPacket.HeartbeatPacket -> packet.state.capabilities.sessionAuthToken
            else -> ""
        }
        val isPairingPacket = isPairingControlPacket(packet)
        val pairingPeerId = when (packet) {
            is ControlPacket.PairRequestPacket -> packet.initiatorDeviceId
            is ControlPacket.PairChallengeResponsePacket -> packet.responderDeviceId
            is ControlPacket.PairConfirmPacket -> packet.senderDeviceId
            else -> null
        }

        var updatedKey = currentKey
        if (!canonicalId.isNullOrBlank()) {
            if (isPeerForgottenProvider(canonicalId)) {
                Log.w(TAG, "Closing TCP socket from forgotten peer $canonicalId ($remoteIp)")
                runCatching { socket.close() }
                removeConnection(currentKey, expectedConn = connRef)
                return currentKey
            }
            if (socket !is SSLSocket && tlsContextProvider?.invoke() != null && isPeerPinnedProvider(canonicalId)) {
                Log.w(TAG, "Blocked plaintext TCP downgrade on fallback port for already-pinned peer $canonicalId ($remoteIp)")
                runCatching { socket.close() }
                removeConnection(currentKey, expectedConn = connRef)
                return currentKey
            }
            val allowed = peerAuthVerifier?.invoke(canonicalId, token) ?: false
            if (allowed) {
                connRef.isAuthenticated = true
                if (canonicalId != currentKey) {
                    val kept = rekeySessionAtomically(oldKey = currentKey, newKey = canonicalId, conn = connRef)
                    updatedKey = canonicalId
                    if (!kept) return updatedKey
                }
                if (remoteIp.isNotBlank() && !remoteIp.startsWith("lan-")) {
                    onPeerEndpointDiscovered(canonicalId, remoteIp, listeningPort, TransportType.LAN_MDNS)
                }
                publishDiscoveredLanPeers()
            } else if (packet is ControlPacket.HandshakeHelloPacket) {
                // First-time unpaired peer (or pairing in progress): keep socket open in pairing-only mode
                // so PairRequest -> PairChallengeResponse -> PairConfirm can complete without closing early.
                // Any non-pairing packet remains strictly blocked until connRef.isAuthenticated becomes true.
                if (canonicalId != currentKey) {
                    val kept = rekeySessionAtomically(oldKey = currentKey, newKey = canonicalId, conn = connRef)
                    updatedKey = canonicalId
                    if (!kept) return updatedKey
                }
            } else {
                Log.w(TAG, "Closing unauthenticated TCP socket from $canonicalId ($remoteIp)")
                runCatching { socket.close() }
                removeConnection(currentKey, expectedConn = connRef)
                return currentKey
            }
        } else if (isPairingPacket) {
            // Allow PairRequest / PairChallengeResponse / PairConfirm over live TCP sockets before full auth completes
            if (!pairingPeerId.isNullOrBlank()) {
                if (socket !is SSLSocket && tlsContextProvider?.invoke() != null && isPeerPinnedProvider(pairingPeerId)) {
                    Log.w(TAG, "Blocked plaintext TCP pairing downgrade for already-pinned peer $pairingPeerId ($remoteIp)")
                    runCatching { socket.close() }
                    removeConnection(currentKey, expectedConn = connRef)
                    return currentKey
                }
                if (isPeerForgottenProvider(pairingPeerId)) {
                    // Explicit QR or manual re-pair clears forgotten state on PairRequest when verified;
                    // allow PairRequest through to TransportRouter so QR token validation can run.
                    if (packet !is ControlPacket.PairRequestPacket) {
                        Log.w(TAG, "Closing pairing socket from forgotten peer $pairingPeerId ($remoteIp)")
                        runCatching { socket.close() }
                        removeConnection(currentKey, expectedConn = connRef)
                        return currentKey
                    }
                }
                if (pairingPeerId != currentKey) {
                    val kept = rekeySessionAtomically(oldKey = currentKey, newKey = pairingPeerId, conn = connRef)
                    updatedKey = pairingPeerId
                    if (!kept) return updatedKey
                }
            }
            // Keep socket quarantined (!connRef.isAuthenticated) until TransportPairingAndQrCoordinator
            // verifies session/HMAC/user Accept and explicitly calls markPeerAuthenticated(peerId).
            if (packet is ControlPacket.PairConfirmPacket && !packet.accepted && !connRef.isAuthenticated) {
                onPacketReceived(updatedKey, packet, TransportType.LAN_MDNS)
                runCatching { socket.close() }
                removeConnection(updatedKey, expectedConn = connRef)
                return updatedKey
            }
        } else if (!connRef.isAuthenticated) {
            Log.w(TAG, "Closing unauthenticated TCP socket from $remoteIp: non-pairing packet ${packet::class.simpleName} blocked")
            runCatching { socket.close() }
            removeConnection(currentKey, expectedConn = connRef)
            return currentKey
        }

        if (!connRef.isAuthenticated &&
            (System.currentTimeMillis() - connRef.connectedAtMs) > UNAUTH_PAIRING_TIMEOUT_MS
        ) {
            Log.w(TAG, "Closing timed-out unauthenticated pairing TCP socket from $remoteIp")
            runCatching { socket.close() }
            removeConnection(updatedKey, expectedConn = connRef)
            return updatedKey
        }

        onPacketReceived(updatedKey, packet, TransportType.LAN_MDNS)
        return updatedKey
    }

    private fun rekeySessionAtomically(oldKey: String, newKey: String, conn: PeerTcpConnection): Boolean =
        synchronized(connectionRekeyLock) {
            conn.peerId = newKey
            activeConnections.remove(oldKey, conn)
            val existing = activeConnections[newKey]
            if (existing != null && existing !== conn && !existing.socket.isClosed && existing.isAuthenticated) {
                if (!conn.isAuthenticated) {
                    // Never allow an unauthenticated socket to displace an already-authenticated session.
                    conn.close()
                    return@synchronized false
                }
                val now = System.currentTimeMillis()
                val isSimultaneousCrossConnect =
                    existing.isInbound != conn.isInbound && (now - existing.lastActivityAtMs) < SIMULTANEOUS_CONNECT_WINDOW_MS
                if (isSimultaneousCrossConnect) {
                    // Both sides deterministically agree: the peer with smaller deviceId keeps its OUTBOUND socket;
                    // the peer with larger deviceId keeps its INBOUND socket -> same physical TCP connection!
                    val shouldKeepInbound = localDeviceId > newKey
                    if (conn.isInbound != shouldKeepInbound) {
                        conn.close()
                        return@synchronized false
                    }
                }
            }
            val displaced = activeConnections.put(newKey, conn)
            if (displaced != null && displaced !== conn) {
                displaced.close()
            }
            true
        }

    private fun removeConnection(peerId: String, expectedConn: PeerTcpConnection? = null) {
        if (expectedConn != null) {
            val removed = activeConnections.remove(peerId, expectedConn)
            if (!removed) return
            expectedConn.close()
        } else {
            val removed = activeConnections.remove(peerId) ?: return
            removed.close()
        }
        publishDiscoveredLanPeers()
        onPeerDisconnected(peerId, TransportType.LAN_MDNS)
    }

    private fun startUdpListener() {
        udpListenJob?.cancel()
        udpListenJob = scope.launch {
            runCatching {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                }
                udpSocket = socket
                val buf = ByteArray(2048)
                while (isActive && isRunning) {
                    val dgram = DatagramPacket(buf, buf.size)
                    socket.receive(dgram)
                    val remoteHost = dgram.address?.hostAddress ?: continue
                    if (isLocalAddress(remoteHost)) continue
                    val text = String(dgram.data, dgram.offset, dgram.length, StandardCharsets.UTF_8)
                    val beacon = runCatching {
                        PacketCodec.json.decodeFromString(UdpDiscoveryBeacon.serializer(), text)
                    }.getOrNull() ?: continue
                    if (beacon.deviceId == localDeviceId) continue

                    // Explicit 1-tap connect style: publish available peer (filtered by role) without auto-connecting!
                    val existing = discoveredLanMap[beacon.deviceId]
                    val friendlyName = beacon.deviceName.trim()
                        .takeIf { it.isNotBlank() && it != beacon.deviceId && it != remoteHost }
                        ?: existing?.deviceName?.takeIf { it.isNotBlank() && it != beacon.deviceId && it != remoteHost }
                        ?: beacon.deviceName.ifBlank { "Bridge ${beacon.topologyMode.label}" }
                    discoveredLanMap[beacon.deviceId] = DiscoveredLanPeer(
                        deviceId = beacon.deviceId,
                        deviceName = friendlyName,
                        host = remoteHost,
                        tcpPort = beacon.tcpPort,
                        topologyMode = beacon.topologyMode,
                        isHubRole = beacon.isHubRole,
                        lastSeenEpochMs = System.currentTimeMillis(),
                        blindTagHex = beacon.blindTagHex,
                        isBlindTagVerified = verifyBlindTagHex(beacon.blindTagHex)
                    )
                    publishDiscoveredLanPeers()
                }
            }
        }
    }

    private fun startUdpBeaconSender() {
        udpBeaconJob?.cancel()
        udpBeaconJob = scope.launch {
            while (isActive && isRunning) {
                sendUdpDiscoveryBeaconInternal()
                val now = System.currentTimeMillis()
                val interval = when {
                    activeConnections.isNotEmpty() -> STEADY_BEACON_MS
                    isLowBatteryGatedProvider() -> IDLE_BEACON_MS
                    now < fastBeaconWindowUntilMs -> FAST_HOTSPOT_BEACON_MS
                    else -> IDLE_BEACON_MS
                }
                delay(interval)
            }
        }
    }

    fun broadcastDiscoveryBeaconOnce() {
        fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
        if (isRunning) {
            startUdpBeaconSender()
        } else {
            scope.launch {
                sendUdpDiscoveryBeaconInternal()
            }
        }
    }

    fun clearAndRescanNow() {
        val activeIds = activeConnections.keys.toSet()
        discoveredLanMap.entries.removeIf { !activeIds.contains(it.key) }
        publishDiscoveredLanPeers()
        fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
        if (isRunning) {
            stopNsdDiscovery()
            nsdResolveQueue.clear()
            isResolvingNsd.set(false)
            if (registrationListener == null) {
                registerNsdService()
            }
            startNsdDiscovery()
            startUdpBeaconSender()
            scope.launch {
                listOf(0L, 250L, 600L).forEach { waitMs ->
                    if (waitMs > 0L) delay(waitMs)
                    sendUdpDiscoveryBeaconInternal()
                }
            }
        } else {
            scope.launch {
                sendUdpDiscoveryBeaconInternal()
            }
        }
        discoveryArbiter?.markRefreshed()
    }

    fun refreshDiscoveryNow() = clearAndRescanNow()

    private fun currentBlindTagHex(): String {
        val secret = blindTagSecretProvider?.invoke()?.takeIf { it.size >= 8 } ?: return ""
        return BlindTagGenerator.computeBlindTag(secret).joinToString("") { "%02x".format(it) }
    }

    private fun verifyBlindTagHex(tagHex: String): Boolean {
        val clean = tagHex.trim()
        if (clean.length != BlindTagGenerator.TAG_BYTE_LENGTH * 2) return false
        val secret = blindTagSecretProvider?.invoke()?.takeIf { it.size >= 8 } ?: return false
        val tagBytes = runCatching {
            ByteArray(BlindTagGenerator.TAG_BYTE_LENGTH) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull() ?: return false
        return BlindTagGenerator.verifyBlindTag(secret, tagBytes)
    }

    private fun sendUdpDiscoveryBeaconInternal() {
        runCatching {
            val beacon = UdpDiscoveryBeacon(
                deviceId = localDeviceId,
                deviceName = localDeviceNameProvider?.invoke()?.ifBlank { localDeviceName } ?: localDeviceName,
                tcpPort = listeningPort,
                isHubRole = isHubRole,
                topologyMode = localTopologyMode,
                blindTagHex = currentBlindTagHex()
            )
            val bytes = PacketCodec.json.encodeToString(UdpDiscoveryBeacon.serializer(), beacon)
                .toByteArray(StandardCharsets.UTF_8)
            val sock = udpSocket ?: DatagramSocket().apply { broadcast = true }
            getBroadcastAddresses().forEach { addr ->
                runCatching {
                    sock.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(addr, UDP_DISCOVERY_PORT)))
                }
            }
            if (udpSocket == null) sock.close()
        }
    }

    private fun registerNsdService() {
        val manager = nsdManager ?: return
        val blindTag = currentBlindTagHex()
        val info = NsdServiceInfo().apply {
            serviceName = "OmniSync-$localDeviceId-${localTopologyMode.name.take(1)}"
            serviceType = NSD_SERVICE_TYPE
            port = listeningPort
            runCatching {
                setAttribute("dn", (localDeviceNameProvider?.invoke()?.ifBlank { localDeviceName } ?: localDeviceName).take(32))
                setAttribute("id", localDeviceId)
                setAttribute("role", localTopologyMode.name)
                if (blindTag.isNotBlank()) setAttribute("bt", blindTag)
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                discoveryArbiter?.updateNsdHealth(healthy = true, error = null)
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                discoveryArbiter?.updateNsdHealth(
                    healthy = false,
                    error = "Wi-Fi NSD advertise failed (code $errorCode); using UDP probe"
                )
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { err ->
                discoveryArbiter?.updateNsdHealth(
                    healthy = false,
                    error = "Wi-Fi NSD unavailable: ${err.message ?: "unknown"}"
                )
            }
    }

    private fun unregisterNsdService() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    private fun startNsdDiscovery() {
        val manager = nsdManager ?: run {
            discoveryArbiter?.updateNsdHealth(healthy = false, error = "Wi-Fi NSD service unavailable")
            return
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                discoveryArbiter?.updateNsdHealth(healthy = true, error = null)
            }
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_omnisync")) return
                if (service.serviceName.contains(localDeviceId)) return
                enqueueNsdResolve(service)
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                val lostName = service.serviceName.orEmpty()
                if (lostName.isBlank()) return
                val removed = discoveredLanMap.entries.removeIf { (deviceId, _) ->
                    lostName.contains(deviceId, ignoreCase = true)
                }
                if (removed) {
                    publishDiscoveredLanPeers()
                }
            }
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                discoveryArbiter?.updateNsdHealth(
                    healthy = false,
                    error = "Wi-Fi NSD scan failed (code $errorCode); using UDP probe"
                )
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        runCatching { manager.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { err ->
                discoveryArbiter?.updateNsdHealth(
                    healthy = false,
                    error = "Wi-Fi NSD scan error: ${err.message ?: "unknown"}"
                )
            }
    }

    private fun enqueueNsdResolve(service: NsdServiceInfo) {
        if (nsdResolveQueue.none { it.serviceName == service.serviceName }) {
            nsdResolveQueue.offer(service)
        }
        drainNextNsdResolve()
    }

    private fun drainNextNsdResolve() {
        val manager = nsdManager ?: return
        if (!isRunning) {
            nsdResolveQueue.clear()
            isResolvingNsd.set(false)
            return
        }
        if (!isResolvingNsd.compareAndSet(false, true)) return
        val next = nsdResolveQueue.poll()
        if (next == null) {
            isResolvingNsd.set(false)
            return
        }
        @Suppress("DEPRECATION")
        runCatching {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    isResolvingNsd.set(false)
                    drainNextNsdResolve()
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    try {
                        handleResolvedNsdService(resolved)
                    } finally {
                        isResolvingNsd.set(false)
                        drainNextNsdResolve()
                    }
                }
            })
        }.onFailure {
            isResolvingNsd.set(false)
            drainNextNsdResolve()
        }
    }

    private fun handleResolvedNsdService(resolved: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        val host = resolved.host?.hostAddress ?: return
        if (isLocalAddress(host)) return
        val attrs = runCatching { resolved.attributes }.getOrNull().orEmpty()
        val txtId = attrs["id"]?.let { String(it, StandardCharsets.UTF_8).trim() }?.takeIf { it.isNotBlank() }
        val txtName = attrs["dn"]?.let { String(it, StandardCharsets.UTF_8).trim() }?.takeIf { it.isNotBlank() }
        val txtRole = attrs["role"]?.let { String(it, StandardCharsets.UTF_8).trim() }
            ?.let { roleStr -> runCatching { TopologyMode.valueOf(roleStr) }.getOrNull() }

        val rawName = resolved.serviceName.removePrefix("OmniSync-")
        val parts = rawName.split("-")
        val roleTag = parts.lastOrNull()
        val parsedMode = txtRole ?: when (roleTag) {
            "H" -> TopologyMode.HOST
            "R" -> TopologyMode.RECEIVER
            "S" -> TopologyMode.SIMULTANEOUS
            else -> TopologyMode.SIMULTANEOUS
        }
        val peerId = txtId ?: if (roleTag in listOf("H", "R", "S") && parts.size >= 2) {
            parts.dropLast(1).joinToString("-")
        } else {
            rawName
        }
        if (peerId == localDeviceId) return
        val existing = discoveredLanMap[peerId]
        val resolvedFriendlyName = txtName
            ?: existing?.deviceName?.takeIf { it.isNotBlank() && it != peerId && it != host }
            ?: "Bridge ${parsedMode.label}"
        val txtBlindTag = attrs["bt"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
        discoveredLanMap[peerId] = DiscoveredLanPeer(
            deviceId = peerId,
            deviceName = resolvedFriendlyName,
            host = host,
            tcpPort = resolved.port,
            topologyMode = parsedMode,
            isHubRole = parsedMode != TopologyMode.RECEIVER,
            lastSeenEpochMs = System.currentTimeMillis(),
            blindTagHex = txtBlindTag,
            isBlindTagVerified = verifyBlindTagHex(txtBlindTag)
        )
        publishDiscoveredLanPeers()
    }

    private fun stopNsdDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }

    private fun registerWifiNetworkCallback() {
        val cm = connectivityManager ?: return
        unregisterWifiNetworkCallback()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onWifiSubnetPossiblyChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                onWifiSubnetPossiblyChanged()
            }
        }
        wifiNetworkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun unregisterWifiNetworkCallback() {
        val cb = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
    }

    private fun onWifiSubnetPossiblyChanged() {
        if (!isRunning) return
        val currentIp = getPrimaryLocalIpv4()
        if (currentIp != null && currentIp != lastObservedPrimaryIpv4) {
            lastObservedPrimaryIpv4 = currentIp
            fastBeaconWindowUntilMs = System.currentTimeMillis() + FAST_BEACON_WINDOW_MS
            scope.launch {
                unregisterNsdService()
                stopNsdDiscovery()
                nsdResolveQueue.clear()
                isResolvingNsd.set(false)
                registerNsdService()
                startNsdDiscovery()
                sendUdpDiscoveryBeaconInternal()
            }
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = wifiManager?.createMulticastLock("OmniSyncMulticastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
            multicastLock = null
        }
    }

    fun getPrimaryLocalIpv4(): String? = getLocalIpv4Addresses().firstOrNull()

    private fun isLocalAddress(host: String): Boolean {
        if (customTcpPort != TCP_CONTROL_PORT && host == "127.0.0.1") return false
        return host == "127.0.0.1" || getLocalIpv4Addresses().contains(host)
    }

    private fun getLocalIpv4Addresses(): List<String> {
        return runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { ni ->
                    if (!ni.isUp || ni.isLoopback) return@filter false
                    val name = ni.name.lowercase()
                    !name.startsWith("tun") &&
                        !name.startsWith("tap") &&
                        !name.startsWith("ppp") &&
                        !name.startsWith("rmnet") &&
                        !name.startsWith("ccmni") &&
                        !name.startsWith("dummy")
                }
                .sortedByDescending { ni ->
                    val name = ni.name.lowercase()
                    when {
                        name.startsWith("p2p") -> 4
                        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan1") -> 3
                        name.startsWith("wlan") -> 2
                        name.startsWith("eth") || name.startsWith("rndis") -> 1
                        else -> 0
                    }
                }
                .flatMap { Collections.list(it.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .filter { !it.startsWith("10.215.173.") }
        }.getOrDefault(emptyList())
    }

    private fun getBroadcastAddresses(): List<String> {
        val set = mutableSetOf("255.255.255.255", "192.168.43.255", "192.168.49.255")
        runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { ni ->
                    val name = ni.name.lowercase()
                    ni.isUp && !ni.isLoopback && !name.startsWith("tun") && !name.startsWith("rmnet") && !name.startsWith("ccmni")
                }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast?.hostAddress }
                .forEach { set.add(it) }
        }
        return set.toList()
    }

    companion object {
        private const val TAG = "LanTcpTransport"
        const val TCP_CONTROL_PORT = 45455
        const val UDP_DISCOVERY_PORT = 45454
        const val NSD_SERVICE_TYPE = "_omnisync._tcp."
        const val HANDSHAKE_AUTH_TIMEOUT_MS = 7_000L
        private const val UNAUTH_PAIRING_TIMEOUT_MS = 60_000L
        private const val TLS_HANDSHAKE_TIMEOUT_MS = 6_000
        private const val FAST_HOTSPOT_BEACON_MS = 650L
        private const val FAST_BEACON_WINDOW_MS = 20_000L
        private const val STEADY_BEACON_MS = 6_000L
        private const val IDLE_BEACON_MS = 10_000L
        private const val LAN_STALE_PRUNE_INTERVAL_MS = 3_000L
        private const val LAN_DISCOVERY_STALE_MS = 10_000L
        private const val STALE_SOCKET_IDLE_MS = 12_000L
        private const val SIMULTANEOUS_CONNECT_WINDOW_MS = 5_000L
        private const val XCHACHA_LINE_PREFIX = "XCHACHA1:"
        private const val TCP_PACKET_SEAL_CONTEXT = "bridge-lan-tcp-v1"
        private val TCP_PACKET_SEAL_AAD = "omnisync-tcp-frame-v1".toByteArray(StandardCharsets.UTF_8)

        fun isPairingControlPacket(packet: ControlPacket): Boolean =
            packet is ControlPacket.PairRequestPacket ||
                packet is ControlPacket.PairChallengeResponsePacket ||
                packet is ControlPacket.PairConfirmPacket ||
                packet is ControlPacket.SecurityChallengePacket ||
                packet is ControlPacket.SecurityProofPacket
    }
}
