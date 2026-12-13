package com.omni.bridge.mesh

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.util.Log
import com.google.crypto.tink.subtle.X25519
import com.omni.bridge.security.BlindTagGenerator
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class WifiAwareNanStatus(
    val isHardwareSupported: Boolean = false,
    val isAttached: Boolean = false,
    val discoveredPeers: Int = 0,
    val hasActiveEphemeralNdp: Boolean = false,
    val statusNote: String = "Unavailable"
)

/**
 * Dual-Plane Wi-Fi Aware (NAN) Offline Mesh Transport (Android 10+ / API 29+):
 * 1. Coordination Plane: 255-byte discovery session messages (`sendMessage` / `onMessageReceived`)
 *    with transparent multi-chunk fragmentation/reassembly (up to ~7.9 KB) for StoreDigest exchange
 *    and full signed E2E JSON envelopes without dropping frames > 255 bytes.
 * 2. Ephemeral Data Plane: On-demand IPv6 NDP (`WifiAwareNetworkSpecifier`) strictly honoring
 *    the `maxNdiInterfaces == 1` hardware constraint with automatic release for large PTT voice clips.
 */
@SuppressLint("MissingPermission")
class WifiAwareNanTransport(
    private val context: Context,
    private val onNanMessageReceived: (peerHandleHash: String, payload: ByteArray) -> Unit,
    private val onPeerDiscovered: (peerHandleHash: String, peerHandle: PeerHandle) -> Unit = { _, _ -> },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val linkKeyProvider: () -> ByteArray = { ByteArray(0) }
) {
    private val hasFeature = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
    private val awareManager: WifiAwareManager? =
        if (hasFeature) context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager else null
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _status = MutableStateFlow(
        WifiAwareNanStatus(
            isHardwareSupported = hasFeature,
            statusNote = if (hasFeature) "Ready" else "Hardware NAN not supported"
        )
    )
    val status: StateFlow<WifiAwareNanStatus> = _status.asStateFlow()

    private var awareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null
    private val discoveredHandles = ConcurrentHashMap<Int, PeerHandle>()
    private val messageIdSeq = AtomicInteger(1)
    private val chunkMsgIdSeq = AtomicInteger(1)
    private val reassembler = NanChunkReassembler()
    private var activeNdpCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNdpJob: Job? = null

    fun start() {
        val manager = awareManager
        if (!hasFeature || manager == null) {
            _status.update { it.copy(isHardwareSupported = false, statusNote = "Hardware NAN not supported") }
            return
        }
        if (!manager.isAvailable) {
            _status.update { it.copy(isAttached = false, statusNote = "Enable Wi-Fi for Aware NAN") }
            return
        }
        if (awareSession != null) return

        runCatching {
            manager.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    awareSession = session
                    _status.update { it.copy(isAttached = true, statusNote = "Wi-Fi Aware attached") }
                    startPublishAndSubscribe(session)
                }

                override fun onAttachFailed() {
                    _status.update { it.copy(isAttached = false, statusNote = "NAN attach failed") }
                }
            }, null)
        }.onFailure { err ->
            Log.w(TAG, "Wi-Fi Aware attach warning: ${err.message}")
            _status.update { it.copy(isAttached = false, statusNote = "NAN permission required") }
        }
    }

    private fun startPublishAndSubscribe(session: WifiAwareSession) {
        val pubConfig = PublishConfig.Builder()
            .setServiceName(SERVICE_NAME)
            .build()
        runCatching {
            session.publish(pubConfig, object : DiscoverySessionCallback() {
                override fun onPublishStarted(s: PublishDiscoverySession) {
                    publishSession = s
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    val isNew = discoveredHandles.put(peerHandle.hashCode(), peerHandle) == null
                    _status.update { it.copy(discoveredPeers = discoveredHandles.size) }
                    val peerId = "nan-${peerHandle.hashCode()}"
                    if (isNew) onPeerDiscovered(peerId, peerHandle)
                    handleIncomingNanBytes(peerId, peerHandle, message)
                }
            }, null)
        }

        val subConfig = SubscribeConfig.Builder()
            .setServiceName(SERVICE_NAME)
            .build()
        runCatching {
            session.subscribe(subConfig, object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(s: SubscribeDiscoverySession) {
                    subscribeSession = s
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray?,
                    matchFilter: MutableList<ByteArray>?
                ) {
                    val isNew = discoveredHandles.put(peerHandle.hashCode(), peerHandle) == null
                    _status.update {
                        it.copy(
                            discoveredPeers = discoveredHandles.size,
                            statusNote = "${discoveredHandles.size} NAN peer(s)"
                        )
                    }
                    if (isNew) {
                        onPeerDiscovered("nan-${peerHandle.hashCode()}", peerHandle)
                    }
                }

                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    val isNew = discoveredHandles.put(peerHandle.hashCode(), peerHandle) == null
                    _status.update { it.copy(discoveredPeers = discoveredHandles.size) }
                    val peerId = "nan-${peerHandle.hashCode()}"
                    if (isNew) onPeerDiscovered(peerId, peerHandle)
                    handleIncomingNanBytes(peerId, peerHandle, message)
                }
            }, null)
        }
    }

    private fun handleIncomingNanBytes(peerId: String, peerHandle: PeerHandle, message: ByteArray) {
        if (message.size >= 4 && message[0] == NDP_SIGNAL_MAGIC_0 && message[1] == NDP_SIGNAL_MAGIC_1) {
            val port = ((message[2].toInt() and 0xFF) shl 8) or (message[3].toInt() and 0xFF)
            if (port > 0) {
                acceptEphemeralNdpPayload(peerId, peerHandle, port)
            }
            return
        }
        val complete = reassembler.ingest(peerId, message) ?: return
        onNanMessageReceived(peerId, complete)
    }

    /**
     * Sends a payload of arbitrary size up to [MAX_CHUNKED_CONTROL_BYTES] (~7.9 KB) over the
     * NAN Coordination Plane using transparent 255-byte fragmentation, or opens an ephemeral IPv6
     * NDP data path automatically for larger payloads (such as offline PTT voice clips).
     */
    fun sendControlPayloadToPeer(peerHandle: PeerHandle, payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        val session = subscribeSession ?: publishSession ?: return false
        if (payload.size > MAX_CHUNKED_CONTROL_BYTES) {
            return sendLargePayloadViaEphemeralNdp(peerHandle, payload)
        }
        val frames = chunkPayload(payload, chunkMsgIdSeq.getAndIncrement() and 0xFFFF)
        if (frames.isEmpty()) return false
        return runCatching {
            frames.forEach { frame ->
                session.sendMessage(peerHandle, messageIdSeq.getAndIncrement(), frame)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Broadcasts a control/chat/voice payload over Wi-Fi Aware NAN to all discovered peers.
     * Transparently chunks payloads > 255 bytes up to [MAX_CHUNKED_CONTROL_BYTES], and escalates
     * larger payloads (e.g., voice PTT clips) to an ephemeral IPv6 NDP Data Path.
     */
    fun broadcastControlPayload(payload: ByteArray): Int {
        if (payload.isEmpty()) return 0
        if (subscribeSession == null && publishSession == null) return 0
        var sent = 0
        discoveredHandles.values.forEach { handle ->
            if (sendControlPayloadToPeer(handle, payload)) sent++
        }
        return sent
    }

    /**
     * Requests a single ephemeral IPv6 Wi-Fi Aware Data Path (respecting `maxNdiInterfaces == 1`).
     */
    fun requestEphemeralDataPath(
        peerHandle: PeerHandle,
        port: Int = 0,
        onReady: (Network, WifiAwareNetworkInfo?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val session = subscribeSession ?: publishSession ?: return
        val cm = connectivityManager ?: return
        releaseEphemeralDataPath()

        runCatching {
            val specBuilder = WifiAwareNetworkSpecifier.Builder(session, peerHandle)
            if (port > 0) specBuilder.setPort(port)
            val specifier = specBuilder.build()
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(specifier)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                private var delivered = false
                private var readyNetwork: Network? = null

                override fun onAvailable(network: Network) {
                    readyNetwork = network
                    _status.update { it.copy(hasActiveEphemeralNdp = true) }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (delivered) return
                    val info = networkCapabilities.transportInfo as? WifiAwareNetworkInfo
                    delivered = true
                    onReady(readyNetwork ?: network, info)
                }

                override fun onLost(network: Network) {
                    _status.update { it.copy(hasActiveEphemeralNdp = false) }
                }
            }
            activeNdpCallback = cb
            cm.requestNetwork(req, cb, NDP_TIMEOUT_MS)
        }
    }

    private fun sendLargePayloadViaEphemeralNdp(peerHandle: PeerHandle, payload: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || payload.size > MAX_NDP_PAYLOAD_BYTES) return false
        val session = subscribeSession ?: publishSession ?: return false
        activeNdpJob?.cancel()
        activeNdpJob = scope.launch(Dispatchers.IO) {
            try {
                coroutineScope {
                    withContext(Dispatchers.IO) {
                        withTimeout(NDP_TIMEOUT_MS.toLong()) {
                            ServerSocket(0).use { server ->
                                server.soTimeout = NDP_TIMEOUT_MS
                                val port = server.localPort
                                // Signal peer with compact 4-byte NDP offer header: ['N', 'D', portHi, portLo]
                                val offer = byteArrayOf(
                                    NDP_SIGNAL_MAGIC_0,
                                    NDP_SIGNAL_MAGIC_1,
                                    ((port ushr 8) and 0xFF).toByte(),
                                    (port and 0xFF).toByte()
                                )
                                session.sendMessage(peerHandle, messageIdSeq.getAndIncrement(), offer)
                                val ndpReady = CompletableDeferred<Unit>()
                                requestEphemeralDataPath(peerHandle, port = port) { _, _ ->
                                    ndpReady.complete(Unit)
                                }
                                ndpReady.await()
                                server.accept().use { sock ->
                                    sock.soTimeout = NDP_TIMEOUT_MS
                                    val out = DataOutputStream(sock.getOutputStream())
                                    val input = DataInputStream(sock.getInputStream())
                                    val seal = establishNdpLinkSeal(
                                        input = input,
                                        out = out,
                                        isInitiator = true
                                    )
                                    val sealedPayload = seal.seal(payload)
                                    out.writeInt(sealedPayload.size)
                                    out.write(sealedPayload)
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Ephemeral NDP send closed: ${e.message}")
            } finally {
                releaseEphemeralDataPath()
            }
        }
        return true
    }

    private fun acceptEphemeralNdpPayload(peerId: String, peerHandle: PeerHandle, port: Int) {
        activeNdpJob?.cancel()
        activeNdpJob = scope.launch(Dispatchers.IO) {
            try {
                withTimeout(NDP_TIMEOUT_MS.toLong()) {
                    val readyDeferred = CompletableDeferred<Pair<Network, WifiAwareNetworkInfo?>>()
                    requestEphemeralDataPath(peerHandle, port = port) { network, info ->
                        readyDeferred.complete(network to info)
                    }
                    val (network, info) = readyDeferred.await()
                    val ipv6 = info?.peerIpv6Addr ?: return@withTimeout
                    val targetPort = info.port.takeIf { it > 0 } ?: port
                    withContext(Dispatchers.IO) {
                        network.socketFactory.createSocket(ipv6, targetPort).use { sock ->
                            sock.soTimeout = NDP_TIMEOUT_MS
                            val out = DataOutputStream(sock.getOutputStream())
                            val input = DataInputStream(sock.getInputStream())
                            val seal = establishNdpLinkSeal(
                                input = input,
                                out = out,
                                isInitiator = false
                            )
                            val len = input.readInt()
                            if (len in 1..(MAX_NDP_PAYLOAD_BYTES + NDP_SEAL_OVERHEAD_BYTES)) {
                                val sealedBuf = ByteArray(len)
                                input.readFully(sealedBuf)
                                val plaintext = seal.open(sealedBuf)
                                if (plaintext != null && plaintext.size <= MAX_NDP_PAYLOAD_BYTES) {
                                    onNanMessageReceived(peerId, plaintext)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Ephemeral NDP receive failed: ${e.message}")
            } finally {
                releaseEphemeralDataPath()
            }
        }
    }

    private fun establishNdpLinkSeal(
        input: DataInputStream,
        out: DataOutputStream,
        isInitiator: Boolean
    ): LinkSeal {
        val localSalt = ByteArray(NDP_SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val localEphPriv = X25519.generatePrivateKey()
        val localEphPub = X25519.publicFromPrivate(localEphPriv)
        val remoteSalt = ByteArray(NDP_SALT_BYTES)
        val remoteEphPub = ByteArray(NDP_X25519_PUB_BYTES)
        if (isInitiator) {
            out.write(localSalt)
            out.write(localEphPub)
            out.flush()
            input.readFully(remoteSalt)
            input.readFully(remoteEphPub)
        } else {
            input.readFully(remoteSalt)
            input.readFully(remoteEphPub)
            out.write(localSalt)
            out.write(localEphPub)
            out.flush()
        }
        val combinedSalt = ByteArray(NDP_SALT_BYTES * 2)
        if (isInitiator) {
            System.arraycopy(localSalt, 0, combinedSalt, 0, NDP_SALT_BYTES)
            System.arraycopy(remoteSalt, 0, combinedSalt, NDP_SALT_BYTES, NDP_SALT_BYTES)
        } else {
            System.arraycopy(remoteSalt, 0, combinedSalt, 0, NDP_SALT_BYTES)
            System.arraycopy(localSalt, 0, combinedSalt, NDP_SALT_BYTES, NDP_SALT_BYTES)
        }
        val sharedDh = X25519.computeSharedSecret(localEphPriv, remoteEphPub)
        val linkKey = runCatching { linkKeyProvider() }.getOrDefault(ByteArray(0))
        val ikm = if (linkKey.isNotEmpty()) {
            ByteArray(sharedDh.size + linkKey.size).also {
                System.arraycopy(sharedDh, 0, it, 0, sharedDh.size)
                System.arraycopy(linkKey, 0, it, sharedDh.size, linkKey.size)
            }
        } else {
            sharedDh
        }
        val masterKey = BlindTagGenerator.hkdfSha256(
            ikm = ikm,
            salt = combinedSalt,
            info = NDP_LINKSEAL_INFO,
            length = 32
        )
        return LinkSeal(
            masterKey = masterKey,
            role = if (isInitiator) LinkRole.INITIATOR else LinkRole.RESPONDER,
            sessionSalt = combinedSalt
        )
    }

    fun releaseEphemeralDataPath() {
        val cb = activeNdpCallback ?: return
        activeNdpCallback = null
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        _status.update { it.copy(hasActiveEphemeralNdp = false) }
    }

    fun stop() {
        activeNdpJob?.cancel()
        activeNdpJob = null
        releaseEphemeralDataPath()
        runCatching { publishSession?.close() }
        runCatching { subscribeSession?.close() }
        runCatching { awareSession?.close() }
        publishSession = null
        subscribeSession = null
        awareSession = null
        discoveredHandles.clear()
        reassembler.clear()
        _status.update {
            it.copy(
                isAttached = false,
                discoveredPeers = 0,
                hasActiveEphemeralNdp = false,
                statusNote = if (hasFeature) "Stopped" else "Hardware NAN not supported"
            )
        }
    }

    /**
     * Bounded reassembly buffer for multi-chunk NAN Coordination Plane payloads.
     */
    class NanChunkReassembler(
        private val maxInFlightMessages: Int = 32,
        private val staleMs: Long = 15_000L
    ) {
        private data class PartialMessage(
            val totalChunks: Int,
            val chunks: Array<ByteArray?>,
            var receivedCount: Int = 0,
            val createdAtMs: Long = System.currentTimeMillis()
        )

        private val partials = LinkedHashMap<String, PartialMessage>()

        @Synchronized
        fun ingest(peerId: String, rawFrame: ByteArray, nowMs: Long = System.currentTimeMillis()): ByteArray? {
            if (rawFrame.size < CHUNK_HEADER_BYTES ||
                rawFrame[0] != CHUNK_MAGIC_0 ||
                rawFrame[1] != CHUNK_MAGIC_1
            ) {
                return rawFrame
            }
            val bb = ByteBuffer.wrap(rawFrame, 2, 4).order(ByteOrder.BIG_ENDIAN)
            val msgId = bb.short.toInt() and 0xFFFF
            val chunkIdx = bb.get().toInt() and 0xFF
            val totalChunks = bb.get().toInt() and 0xFF
            if (totalChunks <= 0 || totalChunks > MAX_NAN_CHUNKS || chunkIdx >= totalChunks) return null

            val slice = rawFrame.copyOfRange(CHUNK_HEADER_BYTES, rawFrame.size)
            if (totalChunks == 1) return slice

            // Prune stale partials
            val iter = partials.entries.iterator()
            while (iter.hasNext()) {
                if (nowMs - iter.next().value.createdAtMs > staleMs) iter.remove()
            }

            val key = "$peerId:$msgId"
            val partial = partials.getOrPut(key) {
                while (partials.size >= maxInFlightMessages) {
                    val oldest = partials.keys.firstOrNull() ?: break
                    partials.remove(oldest)
                }
                PartialMessage(totalChunks = totalChunks, chunks = arrayOfNulls(totalChunks), createdAtMs = nowMs)
            }
            if (partial.totalChunks != totalChunks) return null
            if (partial.chunks[chunkIdx] == null) {
                partial.chunks[chunkIdx] = slice
                partial.receivedCount++
            }
            if (partial.receivedCount < partial.totalChunks) return null

            partials.remove(key)
            val totalLen = partial.chunks.sumOf { it?.size ?: 0 }
            val assembled = ByteArray(totalLen)
            var offset = 0
            for (c in partial.chunks) {
                val part = c ?: return null
                System.arraycopy(part, 0, assembled, offset, part.size)
                offset += part.size
            }
            return assembled
        }

        @Synchronized
        fun clear() {
            partials.clear()
        }
    }

    companion object {
        private const val TAG = "WifiAwareNan"
        private const val SERVICE_NAME = "bridge_mesh_v1"
        const val MAX_NAN_MESSAGE_BYTES = 255
        const val CHUNK_HEADER_BYTES = 6
        const val MAX_CHUNK_DATA_BYTES = MAX_NAN_MESSAGE_BYTES - CHUNK_HEADER_BYTES // 249
        const val MAX_NAN_CHUNKS = 32
        const val MAX_CHUNKED_CONTROL_BYTES = MAX_CHUNK_DATA_BYTES * MAX_NAN_CHUNKS // 7,968 bytes
        private const val MAX_NDP_PAYLOAD_BYTES = 256 * 1024
        private const val NDP_TIMEOUT_MS = 10_000
        private const val NDP_SALT_BYTES = 16
        private const val NDP_X25519_PUB_BYTES = 32
        private const val NDP_SEAL_OVERHEAD_BYTES = 64
        private val NDP_LINKSEAL_INFO = "bridge-nan-ndp-linkseal-v1".toByteArray(Charsets.UTF_8)
        private const val CHUNK_MAGIC_0: Byte = 0x4E // 'N'
        private const val CHUNK_MAGIC_1: Byte = 0x41 // 'A'
        private const val NDP_SIGNAL_MAGIC_0: Byte = 0x4E // 'N'
        private const val NDP_SIGNAL_MAGIC_1: Byte = 0x44 // 'D'

        fun chunkPayload(payload: ByteArray, msgId: Int): List<ByteArray> {
            if (payload.isEmpty() || payload.size > MAX_CHUNKED_CONTROL_BYTES) return emptyList()
            val totalChunks = (payload.size + MAX_CHUNK_DATA_BYTES - 1) / MAX_CHUNK_DATA_BYTES
            if (totalChunks > MAX_NAN_CHUNKS) return emptyList()
            val out = ArrayList<ByteArray>(totalChunks)
            var offset = 0
            for (idx in 0 until totalChunks) {
                val take = (payload.size - offset).coerceAtMost(MAX_CHUNK_DATA_BYTES)
                val frame = ByteArray(CHUNK_HEADER_BYTES + take)
                frame[0] = CHUNK_MAGIC_0
                frame[1] = CHUNK_MAGIC_1
                frame[2] = ((msgId ushr 8) and 0xFF).toByte()
                frame[3] = (msgId and 0xFF).toByte()
                frame[4] = idx.toByte()
                frame[5] = totalChunks.toByte()
                System.arraycopy(payload, offset, frame, CHUNK_HEADER_BYTES, take)
                out.add(frame)
                offset += take
            }
            return out
        }
    }
}
