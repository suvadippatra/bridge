package com.omni.bridge.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Built-in HTTP & HTTPS `CONNECT` Internet Relay Proxy Server on TCP port `45458`
 * with a companion UDP DNS Relay on port `45460` ([DNS_RELAY_UDP_PORT]).
 *
 * Allows a Host phone to share its real SIM Mobile Data (`TRANSPORT_CELLULAR`) or upstream
 * Wi-Fi (`TRANSPORT_WIFI`) internet connection with connected Receiver tablets/phones over
 * **Wi-Fi Direct (`192.168.49.1`)**, **Local-Only Hotspot**, **System Hotspot**, or
 * **Bluetooth PAN**, even when Android blocks privileged OS-level tethering.
 *
 * Every outbound socket is explicitly bound to the Host's validated, non-VPN internet-capable
 * [Network] via [Network.socketFactory] / [Network.bindSocket] and guarded against pre-DNS and
 * post-DNS SSRF / DNS-rebinding attacks.
 */
class InternetShareProxyServer(
    private val context: Context,
    val listenPort: Int = DEFAULT_PROXY_PORT,
    private val authorizedClientIpValidator: (String) -> Boolean = { ip -> isAuthorizedPeerSubnetIp(ip) },
    val dnsRelayPort: Int = DNS_RELAY_UDP_PORT,
    @Volatile var requiredAuthToken: String? = null,
    private val watchdog: TetheringAutoOffWatchdog? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    @Volatile
    var isRunning: Boolean = false
        private set

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var dnsRelaySocket: DatagramSocket? = null
    private var dnsRelayJob: Job? = null

    fun start(): Boolean {
        if (isRunning) return true
        return runCatching {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress("0.0.0.0", listenPort))
            serverSocket = server
            isRunning = true
            watchdog?.start()
            acceptJob = scope.launch {
                while (isActive && isRunning) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    client.tcpNoDelay = true
                    launch { handleProxyClient(client) }
                }
            }
            startUdpDnsRelay()
            Log.i(TAG, "InternetShareProxyServer started on 0.0.0.0:$listenPort (UDP DNS relay :$dnsRelayPort)")
            true
        }.getOrElse { e ->
            Log.w(TAG, "Failed to start InternetShareProxyServer: ${e.message}")
            isRunning = false
            false
        }
    }

    fun stop() {
        isRunning = false
        acceptJob?.cancel()
        acceptJob = null
        dnsRelayJob?.cancel()
        dnsRelayJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { dnsRelaySocket?.close() }
        dnsRelaySocket = null
        watchdog?.stop()
    }

    private fun startUdpDnsRelay() {
        dnsRelayJob?.cancel()
        runCatching { dnsRelaySocket?.close() }
        runCatching {
            val udpSocket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", dnsRelayPort))
            }
            dnsRelaySocket = udpSocket
            dnsRelayJob = scope.launch {
                val buf = ByteArray(1500)
                while (isActive && isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    runCatching { udpSocket.receive(packet) }.getOrNull() ?: break
                    val clientIp = packet.address?.hostAddress.orEmpty()
                    if (!authorizedClientIpValidator(clientIp)) {
                        Log.w(TAG, "Rejected unauthorized UDP DNS relay client IP: $clientIp")
                        continue
                    }
                    val queryPayload = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val clientAddr = packet.address
                    val clientPort = packet.port
                    watchdog?.onBytesTransferred(queryPayload.size.toLong())
                    launch {
                        forwardUdpDnsQuery(udpSocket, queryPayload, clientAddr, clientPort)
                    }
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to start UDP DNS relay on :$dnsRelayPort: ${e.message}")
        }
    }

    private fun forwardUdpDnsQuery(
        relaySocket: DatagramSocket,
        queryPayload: ByteArray,
        clientAddr: InetAddress,
        clientPort: Int
    ) {
        val upstreamNet = resolveUpstreamInternetNetwork()
        val upstreamServers = listOf("8.8.8.8", "1.1.1.1")
        for (dnsHost in upstreamServers) {
            val reply = runCatching {
                DatagramSocket().use { upstreamUdp ->
                    upstreamNet?.bindSocket(upstreamUdp)
                    upstreamUdp.soTimeout = 3_000
                    val dnsAddr = InetAddress.getByName(dnsHost)
                    upstreamUdp.send(DatagramPacket(queryPayload, queryPayload.size, dnsAddr, 53))
                    val replyBuf = ByteArray(1500)
                    val replyPkt = DatagramPacket(replyBuf, replyBuf.size)
                    upstreamUdp.receive(replyPkt)
                    replyBuf.copyOfRange(0, replyPkt.length)
                }
            }.getOrNull()
            if (reply != null && reply.isNotEmpty()) {
                watchdog?.onBytesTransferred(reply.size.toLong())
                runCatching {
                    relaySocket.send(DatagramPacket(reply, reply.size, clientAddr, clientPort))
                }
                return
            }
        }
    }

    private fun resolveUpstreamInternetNetwork(): Network? {
        val cm = connectivityManager ?: return null
        @Suppress("DEPRECATION")
        val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
        fun isValidatedNonVpnInternet(caps: NetworkCapabilities): Boolean =
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

        return networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            isValidatedNonVpnInternet(caps) && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        } ?: networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            isValidatedNonVpnInternet(caps) && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } ?: networks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
            isValidatedNonVpnInternet(caps)
        } ?: runCatching {
            cm.activeNetwork?.takeIf { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@takeIf false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
        }.getOrNull()
    }

    private fun openBoundUpstreamSocket(host: String, port: Int): Socket {
        if (isBlockedSsrfDestination(host, port)) {
            throw SecurityException("Blocked SSRF or internal proxy destination $host:$port")
        }
        val upstreamNet = resolveUpstreamInternetNetwork()
        val resolvedAddresses = runCatching {
            upstreamNet?.getAllByName(host) ?: InetAddress.getAllByName(host)
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: throw UnknownHostException("Unable to resolve host: $host")

        if (resolvedAddresses.any { isBlockedResolvedAddress(it, port) }) {
            throw SecurityException("Blocked post-DNS SSRF destination $host:$port")
        }

        val targetAddress = resolvedAddresses.first()
        val socket = upstreamNet?.socketFactory?.createSocket() ?: Socket()
        runCatching { upstreamNet?.bindSocket(socket) }
        socket.tcpNoDelay = true
        socket.soTimeout = 30_000
        socket.connect(InetSocketAddress(targetAddress, port), 10_000)
        return socket
    }

    private suspend fun handleProxyClient(clientSocket: Socket) {
        var upstreamSocket: Socket? = null
        var streamOpened = false
        try {
            val remoteIp = clientSocket.inetAddress?.hostAddress.orEmpty()
            if (!authorizedClientIpValidator(remoteIp)) {
                Log.w(TAG, "Rejected unauthorized proxy client IP: $remoteIp")
                return
            }
            clientSocket.soTimeout = 30_000
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            // Byte-by-byte header read ensures TLS ClientHello / body bytes after \r\n\r\n are never buffered away
            val headerBytes = readHttpHeaderBytes(clientIn) ?: return
            val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n", "\n").filter { it.isNotEmpty() }
            val requestLine = lines.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val targetUri = parts[1]

            val headers = mutableListOf<String>()
            var hostHeader: String? = null
            var proxyAuthHeader: String? = null
            var bridgeTokenHeader: String? = null
            var contentLength = 0L

            var hasHostHeader = false
            var isChunked = false
            for (i in 1 until lines.size) {
                val line = lines[i]
                when {
                    line.startsWith("Host:", ignoreCase = true) -> {
                        if (!hasHostHeader) {
                            hasHostHeader = true
                            hostHeader = line.substringAfter(":").trim()
                            headers.add(line)
                        }
                    }
                    line.startsWith("Proxy-Authorization:", ignoreCase = true) -> {
                        proxyAuthHeader = line.substringAfter(":").trim()
                    }
                    line.startsWith("X-Bridge-Token:", ignoreCase = true) -> {
                        bridgeTokenHeader = line.substringAfter(":").trim()
                    }
                    line.startsWith("Content-Length:", ignoreCase = true) -> {
                        contentLength = line.substringAfter(":").trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        headers.add(line)
                    }
                    line.startsWith("Transfer-Encoding:", ignoreCase = true) -> {
                        if (line.substringAfter(":").contains("chunked", ignoreCase = true)) {
                            isChunked = true
                        }
                    }
                    line.startsWith("Proxy-Connection:", ignoreCase = true) ||
                        line.startsWith("Connection:", ignoreCase = true) ||
                        line.startsWith("Keep-Alive:", ignoreCase = true) ||
                        line.startsWith("TE:", ignoreCase = true) ||
                        line.startsWith("Trailer:", ignoreCase = true) ||
                        line.startsWith("Upgrade:", ignoreCase = true) ||
                        line.startsWith("Proxy-Authenticate:", ignoreCase = true) -> Unit
                    else -> {
                        headers.add(line)
                    }
                }
            }
            if (method != "CONNECT" && isChunked) {
                clientOut.write("HTTP/1.1 501 Not Implemented\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                clientOut.flush()
                return
            }

            if (!isAuthorizedToken(bridgeTokenHeader, proxyAuthHeader)) {
                clientOut.write(
                    "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Bearer\r\n\r\n"
                        .toByteArray(StandardCharsets.ISO_8859_1)
                )
                clientOut.flush()
                return
            }

            watchdog?.onStreamOpened()
            streamOpened = true

            if (method == "CONNECT") {
                val (targetHost, targetPort) = parseHostPort(targetUri, defaultPort = 443)
                if (isBlockedSsrfDestination(targetHost, targetPort)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    clientOut.flush()
                    return
                }
                upstreamSocket = openBoundUpstreamSocket(targetHost, targetPort)

                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                clientOut.flush()

                val upIn = upstreamSocket.getInputStream()
                val upOut = upstreamSocket.getOutputStream()
                coroutineScope {
                    launch {
                        pipeStreams(clientIn, upOut)
                        runCatching { upstreamSocket.shutdownOutput() }
                    }
                    launch {
                        pipeStreams(upIn, clientOut)
                        runCatching { clientSocket.shutdownOutput() }
                    }
                }
            } else {
                val rawHostPort = hostHeader ?: targetUri.substringAfter("://").substringBefore("/")
                val (targetHost, targetPort) = parseHostPort(rawHostPort, defaultPort = 80)
                if (isBlockedSsrfDestination(targetHost, targetPort)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    clientOut.flush()
                    return
                }
                val relativePath = if (targetUri.startsWith("http://", ignoreCase = true)) {
                    "/" + targetUri.substringAfter("://").substringAfter("/", "")
                } else {
                    targetUri
                }

                upstreamSocket = openBoundUpstreamSocket(targetHost, targetPort)
                val upOut = upstreamSocket.getOutputStream()
                val upIn = upstreamSocket.getInputStream()

                val forwardedRequest = buildString {
                    append("$method $relativePath ${parts.getOrElse(2) { "HTTP/1.1" }}\r\n")
                    headers.forEach { append("$it\r\n") }
                    append("Connection: close\r\n\r\n")
                }
                upOut.write(forwardedRequest.toByteArray(StandardCharsets.ISO_8859_1))
                if (contentLength > 0L) {
                    pipeExactBytes(clientIn, upOut, contentLength)
                }
                upOut.flush()
                pipeStreams(upIn, clientOut)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Proxy security rejection: ${e.message}")
            runCatching {
                clientSocket.getOutputStream().write(
                    "HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)
                )
            }
        } catch (_: Exception) {
        } finally {
            if (streamOpened) {
                watchdog?.onStreamClosed()
            }
            runCatching { upstreamSocket?.close() }
            runCatching { clientSocket.close() }
        }
    }

    private fun constantTimeEquals(a: String?, b: String): Boolean {
        if (a.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun isAuthorizedToken(bridgeToken: String?, proxyAuth: String?): Boolean {
        val expected = requiredAuthToken?.takeIf { it.isNotBlank() } ?: return false
        if (constantTimeEquals(bridgeToken, expected)) return true
        if (proxyAuth.isNullOrBlank()) return false
        if (proxyAuth.startsWith("Bearer ", ignoreCase = true)) {
            return constantTimeEquals(proxyAuth.substring(7).trim(), expected)
        }
        if (proxyAuth.startsWith("Basic ", ignoreCase = true)) {
            val decoded = runCatching {
                String(Base64.decode(proxyAuth.substring(6).trim(), Base64.DEFAULT), StandardCharsets.UTF_8)
            }.getOrNull() ?: return false
            return constantTimeEquals(decoded, expected) || constantTimeEquals(decoded.substringAfter(":"), expected)
        }
        return false
    }


    private fun parseHostPort(rawHostPort: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = rawHostPort.trim()
        return if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx > 0) {
                val host = trimmed.substring(1, closeIdx)
                val portPart = trimmed.substring(closeIdx + 1)
                val port = if (portPart.startsWith(":")) portPart.substring(1).toIntOrNull() ?: defaultPort else defaultPort
                host to port
            } else {
                trimmed to defaultPort
            }
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0) {
                val host = trimmed.substring(0, colonIdx)
                val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
                host to port
            } else {
                trimmed to defaultPort
            }
        }
    }

    private fun pipeExactBytes(input: InputStream, output: OutputStream, byteCount: Long) {
        val buf = ByteArray(16 * 1024)
        var remaining = byteCount
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, toRead)
            if (read <= 0) break
            output.write(buf, 0, read)
            watchdog?.onBytesTransferred(read.toLong())
            remaining -= read
        }
    }

    private fun pipeStreams(input: InputStream, output: OutputStream) {
        try {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
                output.flush()
                watchdog?.onBytesTransferred(read.toLong())
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "InternetShareProxy"
        const val DEFAULT_PROXY_PORT = 45458
        const val DNS_RELAY_UDP_PORT = 45460
        private val INTERNAL_BRIDGE_PORTS = setOf(2121, 8765, 8766, 45454, 45455, 45456, 45457, 45458, 45459, 45460)

        fun isAuthorizedPeerSubnetIp(rawIp: String): Boolean {
            val ip = rawIp.trim().removePrefix("/").substringBefore('%')
            if (ip.isEmpty()) return false
            if (ip == "127.0.0.1" || ip == "::1") return true
            val normalized = if (ip.startsWith("::ffff:", ignoreCase = true)) ip.substring(7) else ip
            if (normalized.startsWith("192.168.") || normalized.startsWith("10.")) return true
            if (normalized.startsWith("172.")) {
                val secondOctet = normalized.substringAfter("172.").substringBefore('.').toIntOrNull()
                return secondOctet != null && secondOctet in 16..31
            }
            return false
        }

        fun isBlockedSsrfDestination(rawHost: String, port: Int): Boolean {
            val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
            if (host.isEmpty()) return true
            if (port <= 0 || port > 65535 || port in INTERNAL_BRIDGE_PORTS) return true
            if (host == "localhost" ||
                host == "0.0.0.0" ||
                host == "::1" ||
                host == "0:0:0:0:0:0:0:1" ||
                host.startsWith("127.") ||
                host.startsWith("169.254.") ||
                host.endsWith(".local") ||
                host.endsWith(".internal")
            ) {
                return true
            }
            return false
        }

        /**
         * Reads HTTP request headers 1 byte at a time until `\r\n\r\n` (or `\n\n`) so subsequent
         * binary bytes (such as TLS `ClientHello` or request bodies) remain untouched in [input].
         */
        internal fun readHttpHeaderBytes(input: InputStream, maxHeaderBytes: Int = 32 * 1024): ByteArray? {
            val out = ByteArrayOutputStream(512)
            var state = 0
            var prevByte = -1
            while (out.size() < maxHeaderBytes) {
                val b = input.read()
                if (b == -1) {
                    return if (out.size() > 0) out.toByteArray() else null
                }
                out.write(b)
                when {
                    state == 0 && b == '\r'.code -> state = 1
                    state == 1 && b == '\n'.code -> state = 2
                    state == 2 && b == '\r'.code -> state = 3
                    state == 3 && b == '\n'.code -> return out.toByteArray()
                    prevByte == '\n'.code && b == '\n'.code -> return out.toByteArray()
                    b == '\r'.code -> state = 1
                    else -> state = 0
                }
                prevByte = b
            }
            return null
        }

        fun isBlockedResolvedAddress(addr: InetAddress, port: Int = 443): Boolean {
            if (port <= 0 || port > 65535 || port in INTERNAL_BRIDGE_PORTS) return true
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return true
            }
            return when (addr) {
                is Inet4Address -> isBlockedIpv4Bytes(addr.address)
                is Inet6Address -> isBlockedIpv6Bytes(addr.address)
                else -> true
            }
        }

        private fun isBlockedIpv4Bytes(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return true
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return when {
                b0 == 0 -> true // 0.0.0.0/8 ("This" network)
                b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
                b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 (CGNAT RFC 6598)
                b0 == 127 -> true // 127.0.0.0/8 (Loopback)
                b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (Link-local)
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
                b0 >= 224 -> true // 224.0.0.0/4 (Multicast) & 240.0.0.0/4 (Reserved/Broadcast)
                else -> false
            }
        }

        private fun isBlockedIpv6Bytes(bytes: ByteArray): Boolean {
            if (bytes.size != 16) return true
            // Unspecified ::
            if (bytes.all { it == 0.toByte() }) return true
            // Loopback ::1
            val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
            if (isLoopback) return true

            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // Unique local addresses fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // Link-local fe80::/10
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // Multicast ff00::/8
            if (b0 == 0xFF) return true

            // IPv4-mapped IPv6 ::ffff:0:0/96
            val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() &&
                bytes[11] == 0xFF.toByte()
            if (isIpv4Mapped) {
                return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
            }
            return false
        }
    }
}
