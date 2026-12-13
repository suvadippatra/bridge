package com.omni.bridge.remote

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import android.view.Surface
import com.omni.bridge.cast.HardwareVideoDecoder
import com.omni.bridge.cast.RemoteScreenViewerUiState
import com.omni.bridge.security.DeviceTlsKeystore
import com.omni.bridge.security.PairingChallengeAuth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext

/**
 * Native Android-to-Android Remote Screen Viewer client connecting over TLS WebSocket (`wss://`
 * by default) to a peer's [RemoteScreenWebSocketServer].
 * - Authenticates via cert-bound HMAC-SHA256 challenge-response ([PairingChallengeAuth]) without
 *   transmitting the raw pairing code over the network.
 * - Feeds incoming H.264 NAL units (`0x00`/`0x01`/`0x02`) into [HardwareVideoDecoder] bound to a [Surface].
 * - Plays incoming 48kHz Stereo PCM (`0x11`) via low-latency [AudioTrack] and pauses audio when the
 *   host signals `privacy_paused`.
 */
class NativeRemoteViewerClient(
    private val tlsContextProvider: (() -> SSLContext?)? = null,
    private val localCertFingerprintProvider: () -> String = { "" },
    private val onRemoteClipboardReceived: (String) -> Unit = {},
    private val onTrafficRecorded: (txBytes: Long, rxBytes: Long, latencySampleMs: Float) -> Unit = { _, _, _ -> },
    private val serverCertVerifier: ((observedFingerprint: String) -> Boolean)? = null
) {
    private val _state = MutableStateFlow(RemoteScreenViewerUiState())
    val state: StateFlow<RemoteScreenViewerUiState> = _state.asStateFlow()

    private var wsClient: InternalWsClient? = null
    private var decoder: HardwareVideoDecoder? = null
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var attachedSurface: Surface? = null

    @Volatile
    private var cachedSpsPps: ByteArray = ByteArray(0)

    @Volatile
    private var hostPrivacyPaused: Boolean = false

    @Volatile
    private var audioMuted: Boolean = false

    fun openAndConnect(
        hostIp: String,
        port: Int = RemoteScreenWebSocketServer.WS_PORT,
        pairingCode: String,
        deviceName: String = hostIp,
        useTls: Boolean = true,
        expectedServerCertFingerprint: String? = null
    ) {
        disconnect(keepViewerOpen = true)
        val cleanIp = hostIp.trim()
        val cleanCode = pairingCode.trim().uppercase()
        if (cleanIp.isEmpty()) {
            _state.update { it.copy(isOpen = true, isConnected = false, statusMessage = "Host IP required") }
            return
        }

        val tlsCtx = if (useTls) tlsContextProvider?.invoke() else null
        if (tlsCtx == null) {
            _state.update {
                it.copy(
                    isOpen = true,
                    isConnected = false,
                    statusMessage = "TLS context required — cleartext ws:// disabled"
                )
            }
            return
        }
        val uri = runCatching { URI("wss://$cleanIp:$port") }.getOrNull() ?: return

        _state.value = RemoteScreenViewerUiState(
            isOpen = true,
            isConnected = false,
            targetHostIp = cleanIp,
            targetPort = port,
            targetDeviceName = deviceName,
            pairingCode = cleanCode,
            statusMessage = "Connecting to $deviceName..."
        )

        val pinnedFp = expectedServerCertFingerprint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val client = InternalWsClient(uri, cleanCode, pinnedFp)
        client.setSocketFactory(tlsCtx.socketFactory)
        wsClient = client
        runCatching { client.connect() }.onFailure { err ->
            _state.update { it.copy(isConnected = false, statusMessage = "Connect error: ${err.message}") }
        }
    }

    fun attachSurface(surface: Surface?) {
        attachedSurface = surface
        decoder?.stop()
        decoder = null
        if (surface == null) {
            return
        }
        val st = _state.value
        val dec = HardwareVideoDecoder(
            width = st.videoWidth.coerceAtLeast(320),
            height = st.videoHeight.coerceAtLeast(240)
        )
        if (dec.start(surface)) {
            decoder = dec
            if (cachedSpsPps.isNotEmpty()) {
                dec.feedAccessUnit(cachedSpsPps, isCodecConfig = true)
            }
            sendJson(JSONObject().apply { put("type", "request_keyframe") })
        }
    }

    fun setAudioMuted(muted: Boolean) {
        audioMuted = muted
        if (muted) {
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
        } else if (!hostPrivacyPaused) {
            runCatching { audioTrack?.play() }
        }
        _state.update { it.copy(isAudioMuted = muted, isAudioPlaying = !muted && !hostPrivacyPaused && audioTrack != null) }
    }

    fun disconnect(keepViewerOpen: Boolean = false) {
        runCatching { wsClient?.close() }
        wsClient = null
        decoder?.stop()
        decoder = null
        stopAudioTrack()
        cachedSpsPps = ByteArray(0)
        hostPrivacyPaused = false
        _state.update {
            it.copy(
                isOpen = keepViewerOpen,
                isConnected = false,
                isAudioPlaying = false,
                isPrivacyPaused = false,
                privacyMessage = "",
                statusMessage = if (keepViewerOpen) "Disconnected" else "Closed"
            )
        }
    }

    fun sendTap(normX: Float, normY: Float, durationMs: Long = 45L) {
        sendJson(JSONObject().apply {
            put("type", "tap")
            put("x", normX.coerceIn(0f, 1f).toDouble())
            put("y", normY.coerceIn(0f, 1f).toDouble())
            put("durationMs", durationMs)
        })
    }

    fun sendTouch(action: String, normX: Float, normY: Float) {
        sendJson(JSONObject().apply {
            put("type", "touch")
            put("action", action)
            put("x", normX.coerceIn(0f, 1f).toDouble())
            put("y", normY.coerceIn(0f, 1f).toDouble())
        })
    }

    fun sendSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 220L) {
        sendJson(JSONObject().apply {
            put("type", "swipe")
            put("x1", x1.coerceIn(0f, 1f).toDouble())
            put("y1", y1.coerceIn(0f, 1f).toDouble())
            put("x2", x2.coerceIn(0f, 1f).toDouble())
            put("y2", y2.coerceIn(0f, 1f).toDouble())
            put("durationMs", durationMs)
        })
    }

    fun sendScroll(normX: Float, normY: Float, dx: Float, dy: Float) {
        sendJson(JSONObject().apply {
            put("type", "scroll")
            put("x", normX.coerceIn(0f, 1f).toDouble())
            put("y", normY.coerceIn(0f, 1f).toDouble())
            put("dx", dx.toDouble())
            put("dy", dy.toDouble())
        })
    }

    fun sendKey(key: String) {
        sendJson(JSONObject().apply {
            put("type", "key")
            put("key", key)
        })
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        sendJson(JSONObject().apply {
            put("type", "text")
            put("value", text)
        })
    }

    fun sendClipboard(text: String) {
        if (text.isEmpty()) return
        sendJson(JSONObject().apply {
            put("type", "clipboard")
            put("text", text)
        })
    }

    fun requestKeyFrame() {
        sendJson(JSONObject().apply { put("type", "request_keyframe") })
    }

    private fun sendJson(obj: JSONObject) {
        val client = wsClient ?: return
        if (client.isOpen) {
            val payload = obj.toString()
            if (runCatching { client.send(payload) }.isSuccess) {
                onTrafficRecorded(payload.length.toLong(), 0L, 0f)
            }
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let { return it }
        return runCatching {
            val sampleRate = 48_000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3840)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            audioTrack = track
            _state.update { it.copy(isAudioPlaying = true) }
            track
        }.getOrNull()
    }

    private fun stopAudioTrack() {
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    private inner class InternalWsClient(
        uri: URI,
        private val pairingCode: String,
        private val expectedServerCertFingerprint: String?
    ) : WebSocketClient(uri) {

        @Volatile
        private var verifiedServerCertFp: String = ""

        private fun extractActualServerCertFingerprint(): String? {
            if (!hasSSLSupport()) return null
            val leaf = runCatching {
                sslSession?.peerCertificates?.firstOrNull() as? X509Certificate
            }.getOrNull() ?: return null
            return DeviceTlsKeystore.sha256Hex(leaf.encoded).lowercase()
        }

        private fun verifyPinnedServerCert(): Boolean {
            val actual = extractActualServerCertFingerprint()
            if (actual.isNullOrBlank()) {
                _state.update { it.copy(isConnected = false, statusMessage = "Missing TLS server certificate") }
                runCatching { close(4403, "Missing TLS server certificate") }
                return false
            }
            if (expectedServerCertFingerprint != null) {
                val matches = MessageDigest.isEqual(
                    actual.toByteArray(Charsets.UTF_8),
                    expectedServerCertFingerprint.toByteArray(Charsets.UTF_8)
                )
                if (!matches) {
                    _state.update { it.copy(isConnected = false, statusMessage = "Server certificate fingerprint mismatch (possible MITM)") }
                    runCatching { close(4403, "Server certificate fingerprint mismatch") }
                    return false
                }
            }
            if (serverCertVerifier != null && !serverCertVerifier.invoke(actual)) {
                _state.update { it.copy(isConnected = false, statusMessage = "Server certificate rejected by pin policy") }
                runCatching { close(4403, "Server certificate rejected") }
                return false
            }
            verifiedServerCertFp = actual
            return true
        }

        override fun onOpen(handshakedata: ServerHandshake?) {
            if (!verifyPinnedServerCert()) return
            _state.update { it.copy(statusMessage = "Waiting for security challenge...") }
        }

        override fun onMessage(message: String) {
            onTrafficRecorded(0L, message.length.toLong(), 0f)
            val json = runCatching { JSONObject(message) }.getOrNull() ?: return
            when (json.optString("type").lowercase()) {
                "hello" -> {
                    val actualServerFp = verifiedServerCertFp.ifBlank {
                        if (!verifyPinnedServerCert()) return
                        verifiedServerCertFp
                    }
                    val reportedServerFp = json.optString("serverCertFingerprint", "").trim().lowercase()
                    if (reportedServerFp.isNotEmpty() && !MessageDigest.isEqual(
                            reportedServerFp.toByteArray(Charsets.UTF_8),
                            actualServerFp.toByteArray(Charsets.UTF_8)
                        )
                    ) {
                        _state.update { it.copy(isConnected = false, statusMessage = "Server hello certificate mismatch") }
                        runCatching { close(4403, "Server hello certificate mismatch") }
                        return
                    }
                    val challengeHex = json.optString("challenge", "").trim()
                    val clientFp = localCertFingerprintProvider().ifBlank { "native-viewer-client" }
                    if (challengeHex.isNotEmpty()) {
                        val proof = PairingChallengeAuth.computeProofHex(
                            challengeHex = challengeHex,
                            clientCertFingerprint = clientFp,
                            serverCertFingerprint = actualServerFp,
                            pairingCode = pairingCode
                        )
                        sendJson(JSONObject().apply {
                            put("type", "auth")
                            put("proof", proof)
                            put("clientCertFingerprint", clientFp)
                        })
                        _state.update { it.copy(statusMessage = "Authenticating...") }
                    }
                }
                "auth_ok" -> {
                    val w = json.optInt("width", 1280).coerceAtLeast(320)
                    val h = json.optInt("height", 720).coerceAtLeast(240)
                    val paused = json.optBoolean("privacyPaused", false)
                    val pauseMsg = json.optString("message", "Privacy paused on host")
                    hostPrivacyPaused = paused
                    _state.update {
                        it.copy(
                            isConnected = true,
                            videoWidth = w,
                            videoHeight = h,
                            isPrivacyPaused = paused,
                            privacyMessage = if (paused) pauseMsg else "",
                            statusMessage = if (paused) pauseMsg else "Connected · ${w}x$h"
                        )
                    }
                    attachedSurface?.let { attachSurface(it) }
                }
                "privacy_paused" -> {
                    val paused = json.optBoolean("paused", false)
                    val pauseMsg = json.optString("message", "Stream paused while Banking/UPI app is open")
                    hostPrivacyPaused = paused
                    if (paused) {
                        runCatching { audioTrack?.pause() }
                        runCatching { audioTrack?.flush() }
                        _state.update {
                            it.copy(
                                isAudioPlaying = false,
                                isPrivacyPaused = true,
                                privacyMessage = pauseMsg,
                                statusMessage = pauseMsg
                            )
                        }
                    } else {
                        if (!audioMuted) runCatching { audioTrack?.play() }
                        _state.update {
                            it.copy(
                                isPrivacyPaused = false,
                                privacyMessage = "",
                                statusMessage = "Connected · ${it.videoWidth}x${it.videoHeight}"
                            )
                        }
                        requestKeyFrame()
                    }
                }
                "auth_error" -> {
                    _state.update {
                        it.copy(
                            isConnected = false,
                            statusMessage = json.optString("message", "Invalid pairing code")
                        )
                    }
                }
                "clipboard" -> {
                    val text = json.optString("text", "")
                    if (text.isNotEmpty()) onRemoteClipboardReceived(text)
                }
            }
        }

        override fun onMessage(bytes: ByteBuffer) {
            val rawLen = bytes.remaining().toLong()
            if (hostPrivacyPaused) return
            val frame = RemoteScreenWebSocketServer.unpackBinaryFrame(bytes) ?: return
            val payload = frame.payload
            val nowMs = System.currentTimeMillis()
            val sampleLatency = if (frame.timestampMs in 1..nowMs) {
                (nowMs - frame.timestampMs).coerceIn(2L, 350L).toFloat()
            } else {
                12f
            }
            onTrafficRecorded(0L, rawLen.coerceAtLeast(payload.size.toLong()), sampleLatency)
            val ptsUs = if (frame.timestampMs > 0L) frame.timestampMs * 1_000L else System.nanoTime() / 1_000L
            when (frame.frameType) {
                RemoteScreenWebSocketServer.FRAME_TYPE_SPS_PPS -> {
                    cachedSpsPps = payload
                    decoder?.feedAccessUnit(payload, ptsUs = ptsUs, isCodecConfig = true)
                }
                RemoteScreenWebSocketServer.FRAME_TYPE_KEYFRAME,
                RemoteScreenWebSocketServer.FRAME_TYPE_PFRAME -> {
                    if (decoder?.feedAccessUnit(payload, ptsUs = ptsUs, isCodecConfig = false) == true) {
                        _state.update { it.copy(framesDecoded = it.framesDecoded + 1L) }
                    }
                }
                RemoteScreenWebSocketServer.FRAME_TYPE_AUDIO_PCM -> {
                    if (!audioMuted) {
                        ensureAudioTrack()?.write(payload, 0, payload.size)
                    }
                }
            }
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            _state.update {
                it.copy(
                    isConnected = false,
                    statusMessage = reason?.takeIf { r -> r.isNotBlank() } ?: "Disconnected"
                )
            }
        }

        override fun onError(ex: Exception?) {
            Log.w(TAG, "Viewer socket error: ${ex?.message}")
            _state.update {
                it.copy(
                    isConnected = false,
                    statusMessage = "Connection error: ${ex?.message ?: "unknown"}"
                )
            }
        }
    }

    companion object {
        private const val TAG = "NativeRemoteViewer"
    }
}
