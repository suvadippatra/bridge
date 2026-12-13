package com.omni.bridge.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.omni.bridge.transport.RfcommFrameMux
import com.omni.bridge.transport.RfcommSessionChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID

/**
 * Companion Internet Sharing VPN & Proxy Bridge Service (Supports Android 8.0 API 26 through Android 15).
 *
 * - Exposes [pendingPrepareIntent] (`StateFlow<Intent?>`) whenever [VpnService.prepare] requires
 *   one-time user consent so `OmniSyncAppUI` can launch the Android VPN consent dialog and start
 *   the tunnel immediately upon approval.
 * - On Android 10+ (API 29+): Configures [VpnService.Builder.setHttpProxy] pointing to the Host's
 *   [InternetShareProxyServer] (`hostIp:45458`), binds [VpnService.Builder.setUnderlyingNetworks]
 *   to the active hotspot/tether [Network] (never `bindProcessToNetwork`), and runs a non-blocking
 *   TUN drain + UDP DNS relay loop on port `45460` ([InternetShareProxyServer.DNS_RELAY_UDP_PORT]).
 * - On Android 8.0–9.0 (API 26–28): Sets JVM HTTP/HTTPS proxy properties and runs a userspace
 *   TUN IPv4/UDP DNS forwarder (`startTunPacketRelayLoop`) to relay DNS lookups to `hostIp:45460`.
 * - Supports Zero-Touch encrypted [RfcommFrameMux] ([FRAME_NET_PROXY] = `0x04`) tunnel fallback
 *   when Wi-Fi/hotspot transport is unavailable.
 */
class CompanionInternetVpnService : VpnService() {

    /**
     * Optional bridge for relaying [FRAME_NET_PROXY] (`0x04`) packets over an active
     * [RfcommFrameMux] session managed by the transport layer.
     */
    interface RfcommNetProxyBridge {
        val isConnected: Boolean
        suspend fun sendProxyFrame(frameType: Byte, payload: ByteArray): Boolean
        fun setOnProxyFrameListener(listener: ((ByteArray) -> Unit)?)
    }

    private val vpnScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunRelayJob: Job? = null
    private var rfcommReadJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground("Bridge Internet Share active")
        when (intent?.action) {
            ACTION_STOP_VPN -> {
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val hostIp = intent?.getStringExtra(EXTRA_HOST_IP)?.takeIf { it.isNotBlank() } ?: "192.168.49.1"
                val proxyPort = intent?.getIntExtra(EXTRA_PROXY_PORT, InternetShareProxyServer.DEFAULT_PROXY_PORT)
                    ?: InternetShareProxyServer.DEFAULT_PROXY_PORT
                val explicitDnsPort = intent?.getIntExtra(EXTRA_DNS_RELAY_PORT, -1) ?: -1
                val dnsRelayPort = if (explicitDnsPort > 0) {
                    explicitDnsPort
                } else if (proxyPort == InternetShareProxyServer.DEFAULT_PROXY_PORT) {
                    InternetShareProxyServer.DNS_RELAY_UDP_PORT
                } else {
                    proxyPort + 2
                }
                val useRfcommFallback = intent?.getBooleanExtra(EXTRA_USE_RFCOMM_FALLBACK, false) == true ||
                    hostIp.equals(RFCOMM_HOST_SENTINEL, ignoreCase = true)
                establishProxyTunnel(hostIp, proxyPort, dnsRelayPort, useRfcommFallback)
                return START_STICKY
            }
        }
    }

    private fun ensureForeground(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Bridge Internet Share",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Companion VPN & Proxy tunnel for Bridge internet sharing"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Bridge Internet Share")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun resolveUnderlyingTetherNetwork(hostIp: String): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
        val hostPrefix = hostIp.substringBeforeLast('.', missingDelimiterValue = "")

        // 1. Prefer a non-VPN network whose LinkProperties interface/routes match the hotspot/tether link
        networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@firstOrNull false
            val lp = cm.getLinkProperties(net) ?: return@firstOrNull false
            val iface = lp.interfaceName.orEmpty().lowercase()
            val matchesIface = iface.startsWith("p2p") ||
                iface.startsWith("wlan") ||
                iface.startsWith("ap") ||
                iface.startsWith("bt-pan") ||
                iface.startsWith("rndis") ||
                iface.startsWith("eth")
            val matchesSubnet = hostPrefix.isNotEmpty() && lp.linkAddresses.any {
                it.address?.hostAddress?.startsWith("$hostPrefix.") == true
            }
            matchesSubnet || matchesIface
        }?.let { return it }

        // 2. Fallback to any non-VPN Wi-Fi / Bluetooth / Ethernet network
        return networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
        }
    }

    private fun establishProxyTunnel(
        hostIp: String,
        proxyPort: Int,
        dnsRelayPort: Int,
        useRfcommFallback: Boolean
    ) {
        stopTunnel()
        runCatching {
            if (!useRfcommFallback) {
                System.setProperty("http.proxyHost", hostIp)
                System.setProperty("http.proxyPort", proxyPort.toString())
                System.setProperty("https.proxyHost", hostIp)
                System.setProperty("https.proxyPort", proxyPort.toString())
                System.setProperty("http.nonProxyHosts", "localhost|127.0.0.1|192.168.49.*|192.168.43.*|$hostIp")
            }

            val builder = Builder()
                .setSession("Bridge Internet Share ($hostIp)")
                .setMtu(1500)
                .addAddress("10.215.173.1", 30)
                .addDnsServer("8.8.8.8")
                .addDnsServer("1.1.1.1")

            if (!useRfcommFallback) {
                resolveUnderlyingTetherNetwork(hostIp)?.let { underlyingNet ->
                    builder.setUnderlyingNetworks(arrayOf(underlyingNet))
                }
            }

            if (useRfcommFallback) {
                // Zero-Touch encrypted RFCOMM fallback routes all IPv4 traffic into tun0
                builder.addRoute("0.0.0.0", 0)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        hostIp,
                        proxyPort,
                        listOf("localhost", "127.0.0.1", "192.168.49.1", "192.168.43.1", hostIp)
                    )
                )
            } else {
                // On Android 8.0–9.0 (API 26–28), route only the virtual DNS endpoint (10.215.173.2)
                // into the TUN interface so regular LAN/Hotspot TCP sockets flow directly without blackholing.
                builder.addRoute("10.215.173.2", 32)
            }

            val pfd = builder.establish()
            vpnInterface = pfd
            _isTunnelActive.value = pfd != null
            _activeProxyEndpoint.value = if (useRfcommFallback) "rfcomm:mux" else "$hostIp:$proxyPort"
            if (pfd != null) {
                ensureForeground(
                    if (useRfcommFallback) "Encrypted RFCOMM tunnel active"
                    else "Proxy $hostIp:$proxyPort · DNS :$dnsRelayPort"
                )
                startTunPacketRelayLoop(pfd, hostIp, dnsRelayPort, useRfcommFallback)
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to establish proxy tunnel: ${e.message}")
            _isTunnelActive.value = false
        }
    }

    /**
     * Reads packets from the TUN descriptor so the kernel buffer never stalls on Android 8–15,
     * and forwards raw IPv4 UDP DNS queries (port 53) through a protected UDP socket to the
     * Host's DNS relay (`hostIp:45460`), or relays via encrypted [RfcommFrameMux] ([FRAME_NET_PROXY] = `0x04`)
     * when Zero-Touch RFCOMM fallback is active.
     */
    private fun startTunPacketRelayLoop(
        pfd: ParcelFileDescriptor,
        hostIp: String,
        dnsRelayPort: Int,
        useRfcommFallback: Boolean
    ) {
        tunRelayJob?.cancel()
        rfcommReadJob?.cancel()

        val output = FileOutputStream(pfd.fileDescriptor)
        val writeTunPacket: (ByteArray) -> Unit = { packet ->
            if (packet.isNotEmpty()) {
                synchronized(output) {
                    runCatching { output.write(packet) }
                }
            }
        }

        // Hook incoming encrypted RFCOMM net-proxy replies back into tun0
        rfcommProxyBridge?.setOnProxyFrameListener(writeTunPacket)
        encryptedRfcommChannel?.let { channel ->
            rfcommReadJob = vpnScope.launch {
                while (isActive) {
                    val frame = runCatching { RfcommFrameMux.readFrame(channel.input, channel.seal) }.getOrNull() ?: break
                    if (frame.channelUuid == NET_PROXY_CHANNEL_UUID &&
                        frame.payload.size > 1 &&
                        frame.payload[0] == FRAME_NET_PROXY
                    ) {
                        writeTunPacket(frame.payload.copyOfRange(1, frame.payload.size))
                    }
                }
            }
        }

        tunRelayJob = vpnScope.launch {
            val input = FileInputStream(pfd.fileDescriptor)
            val packetBuf = ByteArray(32767)
            while (isActive) {
                val length = runCatching { input.read(packetBuf) }.getOrDefault(-1)
                if (length <= 0) break

                if (useRfcommFallback) {
                    val rawPacket = packetBuf.copyOfRange(0, length)
                    launch { forwardPacketOverRfcomm(rawPacket) }
                    continue
                }

                // Check if IPv4 UDP packet to port 53 (DNS)
                if (length > 28) {
                    val version = (packetBuf[0].toInt() ushr 4) and 0x0F
                    val ihl = (packetBuf[0].toInt() and 0x0F) * 4
                    val protocol = packetBuf[9].toInt() and 0xFF
                    if (version == 4 && protocol == 17 && length >= ihl + 8) {
                        val dstPort = ((packetBuf[ihl + 2].toInt() and 0xFF) shl 8) or (packetBuf[ihl + 3].toInt() and 0xFF)
                        if (dstPort == 53) {
                            val udpPayloadOffset = ihl + 8
                            val udpPayloadLen = length - udpPayloadOffset
                            if (udpPayloadLen > 0) {
                                val rawPacket = packetBuf.copyOfRange(0, length)
                                val dnsPayload = packetBuf.copyOfRange(udpPayloadOffset, length)
                                val srcIp = packetBuf.copyOfRange(12, 16)
                                val dstIp = packetBuf.copyOfRange(16, 20)
                                val srcPortHi = packetBuf[ihl]
                                val srcPortLo = packetBuf[ihl + 1]
                                launch {
                                    val udpOk = runCatching {
                                        DatagramSocket().use { sock ->
                                            protect(sock)
                                            val hostAddr = InetAddress.getByName(hostIp)
                                            sock.soTimeout = 3_000
                                            sock.send(DatagramPacket(dnsPayload, dnsPayload.size, hostAddr, dnsRelayPort))
                                            val replyBuf = ByteArray(1500)
                                            val replyPkt = DatagramPacket(replyBuf, replyBuf.size)
                                            sock.receive(replyPkt)
                                            val ipv4Reply = buildIpv4UdpDnsReply(
                                                srcIp = dstIp,
                                                dstIp = srcIp,
                                                dstPortHi = srcPortHi,
                                                dstPortLo = srcPortLo,
                                                dnsReply = replyBuf.copyOfRange(0, replyPkt.length)
                                            )
                                            writeTunPacket(ipv4Reply)
                                        }
                                    }.isSuccess
                                    if (!udpOk && hasActiveRfcommTunnel()) {
                                        forwardPacketOverRfcomm(rawPacket)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hasActiveRfcommTunnel(): Boolean {
        return encryptedRfcommChannel != null || (rfcommProxyBridge?.isConnected == true)
    }

    private suspend fun forwardPacketOverRfcomm(rawPacket: ByteArray): Boolean {
        val bridge = rfcommProxyBridge
        if (bridge != null && bridge.isConnected) {
            return runCatching { bridge.sendProxyFrame(FRAME_NET_PROXY, rawPacket) }.getOrDefault(false)
        }
        val channel = encryptedRfcommChannel ?: return false
        val framedPayload = ByteArray(1 + rawPacket.size).apply {
            this[0] = FRAME_NET_PROXY
            System.arraycopy(rawPacket, 0, this, 1, rawPacket.size)
        }
        return runCatching {
            synchronized(channel.output) {
                RfcommFrameMux.writeFrame(channel.output, NET_PROXY_CHANNEL_UUID, framedPayload, channel.seal)
            }
            true
        }.getOrDefault(false)
    }

    private fun buildIpv4UdpDnsReply(
        srcIp: ByteArray,
        dstIp: ByteArray,
        dstPortHi: Byte,
        dstPortLo: Byte,
        dnsReply: ByteArray
    ): ByteArray {
        val udpLen = 8 + dnsReply.size
        val totalLen = 20 + udpLen
        val out = ByteArray(totalLen)
        out[0] = 0x45.toByte() // IPv4, IHL=5 (20 bytes)
        out[1] = 0
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[8] = 64 // TTL
        out[9] = 17 // UDP
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)

        // Compute IPv4 header checksum
        var sum = 0
        for (i in 0 until 20 step 2) {
            val word = ((out[i].toInt() and 0xFF) shl 8) or (out[i + 1].toInt() and 0xFF)
            sum += word
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        val csum = sum.inv() and 0xFFFF
        out[10] = ((csum ushr 8) and 0xFF).toByte()
        out[11] = (csum and 0xFF).toByte()

        // UDP header (source port 53)
        out[20] = 0
        out[21] = 53
        out[22] = dstPortHi
        out[23] = dstPortLo
        out[24] = ((udpLen ushr 8) and 0xFF).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        out[26] = 0
        out[27] = 0 // UDP checksum optional in IPv4
        System.arraycopy(dnsReply, 0, out, 28, dnsReply.size)
        return out
    }

    private fun stopTunnel() {
        tunRelayJob?.cancel()
        tunRelayJob = null
        rfcommReadJob?.cancel()
        rfcommReadJob = null
        rfcommProxyBridge?.setOnProxyFrameListener(null)
        runCatching {
            System.clearProperty("http.proxyHost")
            System.clearProperty("http.proxyPort")
            System.clearProperty("https.proxyHost")
            System.clearProperty("https.proxyPort")
        }
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        _isTunnelActive.value = false
        _activeProxyEndpoint.value = null
    }

    override fun onDestroy() {
        stopTunnel()
        vpnScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CompanionInternetVpn"
        private const val NOTIFICATION_ID = 45461
        private const val NOTIFICATION_CHANNEL_ID = "bridge_companion_vpn"

        const val ACTION_START_VPN = "com.omni.bridge.action.START_COMPANION_VPN"
        const val ACTION_STOP_VPN = "com.omni.bridge.action.STOP_COMPANION_VPN"
        const val EXTRA_HOST_IP = "extra_host_ip"
        const val EXTRA_PROXY_PORT = "extra_proxy_port"
        const val EXTRA_DNS_RELAY_PORT = "extra_dns_relay_port"
        const val EXTRA_USE_RFCOMM_FALLBACK = "extra_use_rfcomm_fallback"

        const val RFCOMM_HOST_SENTINEL = "rfcomm"
        const val FRAME_NET_PROXY: Byte = 0x04
        val NET_PROXY_CHANNEL_UUID: UUID = UUID.fromString("8c6e4b20-7f1a-4b1e-9d2a-010203040504")

        private val _isTunnelActive = MutableStateFlow(false)
        val isTunnelActive: StateFlow<Boolean> = _isTunnelActive.asStateFlow()

        private val _activeProxyEndpoint = MutableStateFlow<String?>(null)
        val activeProxyEndpoint: StateFlow<String?> = _activeProxyEndpoint.asStateFlow()

        private val _pendingPrepareIntent = MutableStateFlow<Intent?>(null)
        val pendingPrepareIntent: StateFlow<Intent?> = _pendingPrepareIntent.asStateFlow()

        @Volatile
        private var pendingHostIp: String = "192.168.49.1"

        @Volatile
        private var pendingProxyPort: Int = InternetShareProxyServer.DEFAULT_PROXY_PORT

        @Volatile
        private var pendingUseRfcommFallback: Boolean = false

        @Volatile
        private var encryptedRfcommChannel: RfcommSessionChannel.MultiplexedEncrypted? = null

        @Volatile
        private var rfcommProxyBridge: RfcommNetProxyBridge? = null

        fun attachEncryptedRfcommChannel(channel: RfcommSessionChannel.MultiplexedEncrypted?) {
            encryptedRfcommChannel = channel
        }

        fun setRfcommProxyBridge(bridge: RfcommNetProxyBridge?) {
            rfcommProxyBridge = bridge
        }

        fun startOrPrepare(
            context: Context,
            hostIp: String,
            proxyPort: Int = InternetShareProxyServer.DEFAULT_PROXY_PORT,
            useRfcommFallback: Boolean = false
        ): Intent? {
            pendingHostIp = hostIp
            pendingProxyPort = proxyPort
            pendingUseRfcommFallback = useRfcommFallback
            val prepareIntent = runCatching { VpnService.prepare(context) }.getOrNull()
            if (prepareIntent != null) {
                _pendingPrepareIntent.value = prepareIntent
                return prepareIntent
            }
            _pendingPrepareIntent.value = null
            val serviceIntent = Intent(context, CompanionInternetVpnService::class.java).apply {
                action = ACTION_START_VPN
                putExtra(EXTRA_HOST_IP, hostIp)
                putExtra(EXTRA_PROXY_PORT, proxyPort)
                putExtra(EXTRA_USE_RFCOMM_FALLBACK, useRfcommFallback)
            }
            startServiceCompat(context, serviceIntent)
            return null
        }

        fun onVpnConsentResult(context: Context, granted: Boolean) {
            _pendingPrepareIntent.value = null
            if (granted) {
                val serviceIntent = Intent(context, CompanionInternetVpnService::class.java).apply {
                    action = ACTION_START_VPN
                    putExtra(EXTRA_HOST_IP, pendingHostIp)
                    putExtra(EXTRA_PROXY_PORT, pendingProxyPort)
                    putExtra(EXTRA_USE_RFCOMM_FALLBACK, pendingUseRfcommFallback)
                }
                startServiceCompat(context, serviceIntent)
            }
        }

        fun stop(context: Context) {
            _pendingPrepareIntent.value = null
            val intent = Intent(context, CompanionInternetVpnService::class.java).apply {
                action = ACTION_STOP_VPN
            }
            startServiceCompat(context, intent)
        }

        private fun startServiceCompat(context: Context, intent: Intent) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
