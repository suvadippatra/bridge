package com.omni.bridge.remote

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import com.omni.bridge.AutoBypassAccessibilityService
import com.omni.bridge.cast.HardwareVideoEncoder
import com.omni.bridge.cast.RemoteScreenHostUiState
import com.omni.bridge.clipboard.InstantDropManager
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.security.DeviceTlsKeystore
import com.omni.bridge.security.PairingChallengeAuth
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.java_websocket.SSLSocketChannel2
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.DefaultSSLWebSocketServerFactory
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ByteChannel
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext

/**
 * Dual-purpose Remote Screen Host powering both:
 * 1. Native Android-to-Android Remote Viewer (`wss://` by default on port 8765)
 * 2. Zero-Install Browser WebClient / AnyScreen (`https://<ip>:8766` serving an HTML5 WebCodecs SPA)
 *
 * Security protections:
 * - TLS (`wss://` + `https://`) enabled by default when an AndroidKeyStore [SSLContext] is available.
 * - Per-connection cert-bound HMAC-SHA256 challenge-response ([PairingChallengeAuth]) with per-IP
 *   brute-force lockout (5 failures -> 60s lockout) and challenge rotation on failure.
 * - Live [BankingAppPauseGuard] stream blanking: stops video/audio broadcast & notifies viewers
 *   whenever a banking/UPI app enters the foreground.
 * - Owner-scoped file drop teardown on disconnect / stop.
 */
class RemoteScreenWebSocketServer(
    private val context: Context,
    private val localIpProvider: () -> String?,
    private val clipboardManager: InstantDropManager? = null,
    private val tlsContextProvider: (() -> SSLContext?)? = null,
    private val localCertFingerprintProvider: () -> String = { "" },
    private val onTrafficRecorded: (txBytes: Long, rxBytes: Long) -> Unit = { _, _ -> }
) {
    private val _state = MutableStateFlow(RemoteScreenHostUiState())
    val state: StateFlow<RemoteScreenHostUiState> = _state.asStateFlow()

    private var wsServer: InternalWsServer? = null
    private var webClientHttpServer: WebClientHttpServer? = null
    private var videoEncoder: HardwareVideoEncoder? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)

    private val authenticatedClients = Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())
    private val connectionChallenges = ConcurrentHashMap<WebSocket, String>()
    private val unauthOpenedAtMs = ConcurrentHashMap<WebSocket, Long>()
    private val failedAuthByIp = ConcurrentHashMap<String, IpAuthRateState>()
    private var authSweepExecutor: ScheduledExecutorService? = null

    private data class IpAuthRateState(
        var failedCount: Int = 0,
        var windowStartMs: Long = System.currentTimeMillis(),
        var lockedUntilMs: Long = 0L
    )

    @Volatile
    private var activePairingCode: String = generatePairingCode()

    @Volatile
    private var activeWebClientToken: String = PairingChallengeAuth.generateChallengeNonceHex(16)

    @Volatile
    private var activeWidth: Int = 1280

    @Volatile
    private var activeHeight: Int = 720

    @Volatile
    private var activeFps: Int = 30

    fun startHosting(
        mediaProjection: MediaProjection? = null,
        width: Int = 1280,
        height: Int = 720,
        fps: Int = 30,
        bitrateBps: Int = 4_000_000,
        captureInternalAudio: Boolean = true,
        enableTls: Boolean = true
    ): Boolean {
        stopHosting()
        activePairingCode = generatePairingCode()
        activeWebClientToken = PairingChallengeAuth.generateChallengeNonceHex(16)
        activeWidth = width
        activeHeight = height
        activeFps = fps

        val hostIp = localIpProvider()?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        val tlsCtx = if (enableTls) tlsContextProvider?.invoke() else null
        if (tlsCtx == null) {
            Log.e(TAG, "TLS context required; refusing cleartext ws:// or http:// downgrade")
            _state.update {
                it.copy(
                    isHosting = false,
                    isTlsEnabled = false,
                    statusMessage = "TLS context required (cleartext ws:// disabled)"
                )
            }
            return false
        }
        val wsScheme = "wss"
        val httpScheme = "https"

        val serverStarted = runCatching {
            val sslFactory = object : DefaultSSLWebSocketServerFactory(tlsCtx) {
                override fun wrapChannel(
                    channel: SocketChannel,
                    key: SelectionKey
                ): ByteChannel {
                    val engine = tlsCtx.createSSLEngine().apply {
                        useClientMode = false
                        wantClientAuth = true
                    }
                    return SSLSocketChannel2(channel, engine, exec, key)
                }
            }
            val server = InternalWsServer(InetSocketAddress(WS_PORT)).apply {
                isReuseAddr = true
                setWebSocketFactory(sslFactory)
                start()
            }
            wsServer = server
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed to start WebSocket server on $WS_PORT", err)
            false
        }

        if (!serverStarted) {
            _state.update { it.copy(isHosting = false, statusMessage = "Failed to bind port $WS_PORT") }
            return false
        }
        startAuthSweepScheduler()

        runCatching {
            val http = WebClientHttpServer(
                port = HTTP_WEBCLIENT_PORT,
                wsPort = WS_PORT,
                wsScheme = wsScheme,
                webClientTokenProvider = { activeWebClientToken },
                widthProvider = { activeWidth },
                heightProvider = { activeHeight }
            )
            http.makeSecure(tlsCtx.serverSocketFactory, null)
            http.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            webClientHttpServer = http
        }.onFailure { err ->
            Log.w(TAG, "Failed to start AnyScreen WebClient HTTPS server on $HTTP_WEBCLIENT_PORT", err)
        }

        BankingAppPauseGuard.addProjectionPauseListener(BANKING_GUARD_LISTENER_ID) { paused ->
            broadcastPrivacyPauseState(paused)
            if (!paused) {
                videoEncoder?.requestImmediateKeyFrame()
            }
        }

        var audioActive = false
        if (mediaProjection != null) {
            val encoder = HardwareVideoEncoder(
                width = width,
                height = height,
                fps = fps,
                bitrateBps = bitrateBps,
                onSpsPpsConfig = { spsPps -> broadcastBinaryFrame(FRAME_TYPE_SPS_PPS, spsPps) },
                onProjectionRevoked = { stopHosting() },
                onEncodedNalFrame = { frameBytes, ptsUs, isKeyFrame ->
                    val type = if (isKeyFrame) FRAME_TYPE_KEYFRAME else FRAME_TYPE_PFRAME
                    broadcastBinaryFrame(type, frameBytes, ptsUs / 1_000L)
                }
            )
            if (encoder.startWithMediaProjection(mediaProjection)) {
                videoEncoder = encoder
                if (captureInternalAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    audioActive = startPlaybackAudioCapture(mediaProjection)
                }
            }
        }

        val webUrl = "$httpScheme://$hostIp:$HTTP_WEBCLIENT_PORT/#token=$activeWebClientToken"
        val wsUrl = "$wsScheme://$hostIp:$WS_PORT"
        _state.value = RemoteScreenHostUiState(
            isHosting = true,
            webClientUrl = webUrl,
            wsEndpointUrl = wsUrl,
            pairingCode = activePairingCode,
            connectedClients = 0,
            isTlsEnabled = tlsCtx != null,
            audioCaptureActive = audioActive,
            fps = fps,
            resolutionLabel = "${width}x$height",
            statusMessage = if (mediaProjection != null) "Live streaming on $webUrl" else "Control server ready on $webUrl"
        )
        return true
    }

    fun stopHosting() {
        BankingAppPauseGuard.removeProjectionPauseListener(BANKING_GUARD_LISTENER_ID)
        clipboardManager?.abortAllPendingFileDrops()
        stopPlaybackAudioCapture()
        videoEncoder?.stop()
        videoEncoder = null
        authSweepExecutor?.shutdownNow()
        authSweepExecutor = null
        authenticatedClients.clear()
        connectionChallenges.clear()
        unauthOpenedAtMs.clear()
        failedAuthByIp.clear()
        runCatching { wsServer?.stop(300) }
        wsServer = null
        runCatching { webClientHttpServer?.stop() }
        webClientHttpServer = null
        _state.value = RemoteScreenHostUiState(statusMessage = "Stopped")
    }

    fun pushClipboardToConnectedClients(text: String) {
        if (text.isBlank() || BankingAppPauseGuard.isPaused.value) return
        val msg = JSONObject().apply {
            put("type", "clipboard")
            put("text", text)
        }.toString()
        val msgBytes = msg.toByteArray(Charsets.UTF_8).size.toLong()
        var sentCount = 0
        authenticatedClients.forEach { conn ->
            if (conn.isOpen && runCatching { conn.send(msg) }.isSuccess) {
                sentCount++
            }
        }
        if (sentCount > 0) {
            onTrafficRecorded(msgBytes * sentCount, 0L)
        }
    }

    fun broadcastBinaryFrame(
        frameType: Byte,
        payload: ByteArray,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (payload.isEmpty() || authenticatedClients.isEmpty()) return
        if (BankingAppPauseGuard.isPaused.value) return
        val framed = packBinaryFrame(frameType, payload, timestampMs)
        val buffer = ByteBuffer.wrap(framed)
        var sentCount = 0
        authenticatedClients.forEach { conn ->
            if (conn.isOpen) {
                if (runCatching { conn.send(buffer.duplicate()) }.isSuccess) {
                    sentCount++
                }
            }
        }
        if (sentCount > 0) {
            onTrafficRecorded(framed.size.toLong() * sentCount, 0L)
        }
    }

    private fun broadcastPrivacyPauseState(paused: Boolean) {
        val msg = JSONObject().apply {
            put("type", "privacy_paused")
            put("paused", paused)
            put("message", if (paused) BankingAppPauseGuard.STATUS_PILL_TEXT else "")
        }.toString()
        authenticatedClients.forEach { conn ->
            if (conn.isOpen) runCatching { conn.send(msg) }
        }
        _state.update { current ->
            if (!current.isHosting) current
            else current.copy(
                statusMessage = if (paused) {
                    BankingAppPauseGuard.STATUS_PILL_TEXT
                } else {
                    "Live streaming on ${current.webClientUrl}"
                }
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPlaybackAudioCapture(mediaProjection: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val sampleRate = 48_000
            val channelMask = AudioFormat.CHANNEL_IN_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(3840)

            val record = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            record.startRecording()
            audioRecord = record
            audioRunning.set(true)
            audioThread = Thread({
                val pcmChunk = ByteArray(3840) // 20ms @ 48kHz stereo 16-bit
                while (audioRunning.get()) {
                    val read = runCatching { record.read(pcmChunk, 0, pcmChunk.size) }.getOrDefault(-1)
                    if (read > 0 && authenticatedClients.isNotEmpty() && !BankingAppPauseGuard.isPaused.value) {
                        val slice = if (read == pcmChunk.size) pcmChunk else pcmChunk.copyOf(read)
                        broadcastBinaryFrame(FRAME_TYPE_AUDIO_PCM, slice)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "Bridge-RemoteAudio").apply {
                isDaemon = true
                start()
            }
            true
        }.getOrElse { err ->
            Log.w(TAG, "AudioPlaybackCapture unavailable: ${err.message}")
            false
        }
    }

    private fun stopPlaybackAudioCapture() {
        audioRunning.set(false)
        runCatching { audioThread?.join(250L) }
        audioThread = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    private fun connOwnerKey(conn: WebSocket): String = "ws_${System.identityHashCode(conn)}"

    private fun remoteIpOf(conn: WebSocket): String =
        conn.remoteSocketAddress?.address?.hostAddress ?: "unknown"

    private fun checkLockoutRemainingSec(ip: String): Long {
        val state = failedAuthByIp[ip] ?: return 0L
        val now = System.currentTimeMillis()
        synchronized(state) {
            if (state.lockedUntilMs > now) {
                return ((state.lockedUntilMs - now) / 1000L).coerceAtLeast(1L)
            }
            if (now - state.windowStartMs > AUTH_WINDOW_MS) {
                state.failedCount = 0
                state.windowStartMs = now
                state.lockedUntilMs = 0L
            }
            return 0L
        }
    }

    private fun startAuthSweepScheduler() {
        authSweepExecutor?.shutdownNow()
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "RemoteScreenWs-AuthSweep").apply { isDaemon = true }
        }
        authSweepExecutor = exec
        exec.scheduleAtFixedRate({
            val now = System.currentTimeMillis()
            unauthOpenedAtMs.entries.toList().forEach { (conn, openedAt) ->
                if (authenticatedClients.contains(conn) || !conn.isOpen) {
                    unauthOpenedAtMs.remove(conn)
                } else if ((now - openedAt) > UNAUTH_WS_TIMEOUT_MS) {
                    unauthOpenedAtMs.remove(conn)
                    connectionChallenges.remove(conn)
                    runCatching { conn.close(4408, "Authentication timeout") }
                }
            }
            pruneExpiredFailedAuth(now)
        }, 5L, 5L, TimeUnit.SECONDS)
    }

    private fun pruneExpiredFailedAuth(now: Long) {
        failedAuthByIp.entries.removeIf { (_, st) ->
            synchronized(st) {
                st.lockedUntilMs <= now && (now - st.windowStartMs) > AUTH_WINDOW_MS
            }
        }
        if (failedAuthByIp.size > MAX_TRACKED_IPS) {
            failedAuthByIp.entries
                .sortedBy { it.value.windowStartMs }
                .take(failedAuthByIp.size - MAX_TRACKED_IPS)
                .forEach { failedAuthByIp.remove(it.key) }
        }
    }

    private fun recordFailedAuth(ip: String): Long {
        val now = System.currentTimeMillis()
        if (failedAuthByIp.size >= MAX_TRACKED_IPS) {
            pruneExpiredFailedAuth(now)
        }
        val state = failedAuthByIp.computeIfAbsent(ip) { IpAuthRateState(0, now, 0L) }
        synchronized(state) {
            if (now - state.windowStartMs > AUTH_WINDOW_MS) {
                state.failedCount = 0
                state.windowStartMs = now
            }
            state.failedCount++
            if (state.failedCount >= MAX_AUTH_FAILURES) {
                state.lockedUntilMs = now + AUTH_LOCKOUT_MS
                return (AUTH_LOCKOUT_MS / 1000L)
            }
            return 0L
        }
    }

    private fun clearFailedAuth(ip: String) {
        failedAuthByIp.remove(ip)
    }

    private inner class InternalWsServer(address: InetSocketAddress) : WebSocketServer(address) {
        override fun onStart() {
            connectionLostTimeout = 15
        }

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            val challengeHex = PairingChallengeAuth.generateChallengeNonceHex(16)
            connectionChallenges[conn] = challengeHex
            unauthOpenedAtMs[conn] = System.currentTimeMillis()
            val welcome = JSONObject().apply {
                put("type", "hello")
                put("requiresAuth", true)
                put("authMode", "hmac-sha256-challenge")
                put("challenge", challengeHex)
                put("serverCertFingerprint", localCertFingerprintProvider())
                put("width", activeWidth)
                put("height", activeHeight)
                put("fps", activeFps)
                put("privacyPaused", BankingAppPauseGuard.isPaused.value)
                put("accessibilityReady", AutoBypassAccessibilityService.isConnected.value)
            }.toString()
            runCatching { conn.send(welcome) }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            authenticatedClients.remove(conn)
            connectionChallenges.remove(conn)
            unauthOpenedAtMs.remove(conn)
            clipboardManager?.abortFileDropsForOwner(connOwnerKey(conn))
            _state.update { it.copy(connectedClients = authenticatedClients.size) }
        }

        override fun onMessage(conn: WebSocket, message: String) {
            onTrafficRecorded(0L, message.length.toLong())
            val json = runCatching { JSONObject(message) }.getOrNull() ?: return
            val type = json.optString("type").lowercase().trim()

            if (type == "auth") {
                handleAuthMessage(conn, json)
                return
            }

            if (!authenticatedClients.contains(conn)) {
                runCatching {
                    conn.send(JSONObject().apply {
                        put("type", "auth_required")
                    }.toString())
                }
                return
            }

            val ownerId = connOwnerKey(conn)
            when (type) {
                "request_keyframe" -> {
                    if (!BankingAppPauseGuard.isPaused.value) {
                        videoEncoder?.requestImmediateKeyFrame()
                    }
                }
                "clipboard" -> {
                    if (BankingAppPauseGuard.isPaused.value) return
                    val clipText = json.optString("text", "")
                    if (clipText.isNotEmpty()) {
                        clipboardManager?.onExternalTextClipboardReceived(clipText, "Remote Viewer")
                    }
                }
                "file_drop_start" -> {
                    val transferId = json.optString("id")
                    val ok = clipboardManager?.handleIncomingFileDropStart(
                        transferId = transferId,
                        fileName = json.optString("name"),
                        totalChunks = json.optInt("chunks", 1),
                        expectedSha256 = json.optString("sha256", ""),
                        ownerId = ownerId
                    ) == true
                    if (!ok) {
                        runCatching {
                            conn.send(JSONObject().apply {
                                put("type", "file_drop_ack")
                                put("id", transferId)
                                put("ok", false)
                                put("error", "Rejected file drop start")
                            }.toString())
                        }
                    }
                }
                "file_drop_chunk" -> {
                    val transferId = json.optString("id")
                    val ok = clipboardManager?.handleIncomingFileDropChunk(
                        transferId = transferId,
                        chunkBase64 = json.optString("data"),
                        ownerId = ownerId
                    ) == true
                    if (!ok) {
                        runCatching {
                            conn.send(JSONObject().apply {
                                put("type", "file_drop_ack")
                                put("id", transferId)
                                put("ok", false)
                                put("error", "File chunk rejected or quota exceeded")
                            }.toString())
                        }
                    }
                }
                "file_drop_end" -> {
                    val transferId = json.optString("id")
                    val saved = clipboardManager?.handleIncomingFileDropComplete(
                        transferId = transferId,
                        ownerId = ownerId
                    )
                    runCatching {
                        conn.send(JSONObject().apply {
                            put("type", "file_drop_ack")
                            put("id", transferId)
                            put("ok", saved != null)
                            put("name", saved?.name.orEmpty())
                        }.toString())
                    }
                }
                else -> {
                    AutoBypassAccessibilityService.executeRemoteInputCommand(message)
                }
            }
        }

        private fun handleAuthMessage(conn: WebSocket, json: JSONObject) {
            val remoteIp = remoteIpOf(conn)
            val lockedSec = checkLockoutRemainingSec(remoteIp)
            if (lockedSec > 0L) {
                runCatching {
                    conn.send(JSONObject().apply {
                        put("type", "auth_error")
                        put("message", "Too many failed attempts. Retry in ${lockedSec}s")
                        put("lockedSeconds", lockedSec)
                    }.toString())
                    conn.close(4429, "Rate limited")
                }
                return
            }

            val expectedChallenge = connectionChallenges[conn]
            if (expectedChallenge.isNullOrBlank()) {
                runCatching { conn.close(4400, "Missing challenge") }
                return
            }

            val submittedProof = json.optString("proof", "").trim()
            val reportedClientFp = json.optString("clientCertFingerprint", "").trim()
            val serverCertFp = localCertFingerprintProvider()
            val actualTlsPeerFp = extractPeerCertFingerprint(conn)
            val webClientToken = json.optString("webClientToken", "").trim()
            val isAuthorizedBrowserClient = actualTlsPeerFp == null &&
                reportedClientFp.startsWith("webclient-") &&
                webClientToken.isNotEmpty() &&
                MessageDigest.isEqual(
                    webClientToken.toByteArray(Charsets.UTF_8),
                    activeWebClientToken.toByteArray(Charsets.UTF_8)
                )

            val effectiveClientFp = when {
                actualTlsPeerFp != null -> {
                    if (reportedClientFp.isNotEmpty() && !reportedClientFp.equals(actualTlsPeerFp, ignoreCase = true)) {
                        ""
                    } else {
                        actualTlsPeerFp
                    }
                }
                isAuthorizedBrowserClient -> reportedClientFp
                else -> ""
            }

            val verified = submittedProof.isNotEmpty() &&
                effectiveClientFp.isNotEmpty() &&
                PairingChallengeAuth.verifyProof(
                    expectedChallengeHex = expectedChallenge,
                    clientCertFingerprint = effectiveClientFp,
                    serverCertFingerprint = serverCertFp,
                    pairingCode = activePairingCode,
                    submittedProofHex = submittedProof
                )

            if (verified) {
                clearFailedAuth(remoteIp)
                connectionChallenges.remove(conn)
                unauthOpenedAtMs.remove(conn)
                authenticatedClients.add(conn)
                _state.update { it.copy(connectedClients = authenticatedClients.size) }
                val privacyPaused = BankingAppPauseGuard.isPaused.value
                val ok = JSONObject().apply {
                    put("type", "auth_ok")
                    put("width", activeWidth)
                    put("height", activeHeight)
                    put("fps", activeFps)
                    put("privacyPaused", privacyPaused)
                    if (privacyPaused) put("message", BankingAppPauseGuard.STATUS_PILL_TEXT)
                }.toString()
                runCatching { conn.send(ok) }
                if (!privacyPaused) {
                    val sps = videoEncoder?.getCachedSpsPps()
                    if (sps != null && sps.isNotEmpty()) {
                        val framed = packBinaryFrame(FRAME_TYPE_SPS_PPS, sps)
                        runCatching { conn.send(framed) }
                    }
                    videoEncoder?.requestImmediateKeyFrame()
                }
            } else {
                val lockoutNow = recordFailedAuth(remoteIp)
                val nextChallenge = PairingChallengeAuth.generateChallengeNonceHex(16)
                connectionChallenges[conn] = nextChallenge
                runCatching {
                    conn.send(JSONObject().apply {
                        put("type", "auth_error")
                        put(
                            "message",
                            if (lockoutNow > 0L) {
                                "Too many failed attempts. Locked for ${lockoutNow}s"
                            } else {
                                "Invalid pairing proof"
                            }
                        )
                        put("challenge", nextChallenge)
                        put("serverCertFingerprint", serverCertFp)
                    }.toString())
                    if (lockoutNow > 0L) {
                        conn.close(4429, "Too many failed attempts")
                    }
                }
            }
        }

        private fun extractPeerCertFingerprint(conn: WebSocket): String? {
            if (!conn.hasSSLSupport()) return null
            val leaf = runCatching {
                conn.sslSession?.peerCertificates?.firstOrNull() as? X509Certificate
            }.getOrNull() ?: return null
            return DeviceTlsKeystore.sha256Hex(leaf.encoded)
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            Log.w(TAG, "WebSocket server error: ${ex.message}")
            if (conn != null) {
                authenticatedClients.remove(conn)
                connectionChallenges.remove(conn)
                unauthOpenedAtMs.remove(conn)
                clipboardManager?.abortFileDropsForOwner(connOwnerKey(conn))
                _state.update { it.copy(connectedClients = authenticatedClients.size) }
            }
        }
    }

    /**
     * Serves the zero-install responsive HTML5 WebCodecs SPA (`https://<host-ip>:8766`).
     */
    private class WebClientHttpServer(
        port: Int,
        private val wsPort: Int,
        private val wsScheme: String,
        private val webClientTokenProvider: () -> String,
        private val widthProvider: () -> Int,
        private val heightProvider: () -> Int
    ) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val html = buildAnyScreenWebClientHtml(
                wsPort = wsPort,
                wsScheme = wsScheme,
                width = widthProvider(),
                height = heightProvider(),
                webClientToken = ""
            )
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
                addHeader("Content-Security-Policy", "default-src 'self' 'unsafe-inline' wss: ws:; frame-ancestors 'none'")
                addHeader("X-Frame-Options", "DENY")
                addHeader("X-Content-Type-Options", "nosniff")
                addHeader("Cache-Control", "no-store")
            }
        }
    }

    companion object {
        private const val TAG = "RemoteScreenWsServer"
        private const val BANKING_GUARD_LISTENER_ID = "remote_screen_ws_server"
        private const val MAX_AUTH_FAILURES = 5
        private const val AUTH_WINDOW_MS = 120_000L
        private const val AUTH_LOCKOUT_MS = 60_000L
        private const val UNAUTH_WS_TIMEOUT_MS = 30_000L
        private const val MAX_TRACKED_IPS = 256

        const val WS_PORT = 8765
        const val HTTP_WEBCLIENT_PORT = 8766
        const val BINARY_HEADER_SIZE = 9

        const val FRAME_TYPE_SPS_PPS: Byte = 0x00
        const val FRAME_TYPE_KEYFRAME: Byte = 0x01
        const val FRAME_TYPE_PFRAME: Byte = 0x02
        const val FRAME_TYPE_AUDIO_PCM: Byte = 0x11

        data class RemoteBinaryFrame(
            val frameType: Byte,
            val timestampMs: Long,
            val payload: ByteArray
        )

        /**
         * Encodes a Plan 11 9-byte binary media frame:
         * `[Type: 1B][TimestampMs: 4B Big-Endian][Length: 4B Big-Endian][Payload]`
         */
        fun packBinaryFrame(
            frameType: Byte,
            payload: ByteArray,
            timestampMs: Long = System.currentTimeMillis()
        ): ByteArray {
            val out = ByteArray(BINARY_HEADER_SIZE + payload.size)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
            buf.put(frameType)
            buf.putInt((timestampMs and 0xFFFFFFFFL).toInt())
            buf.putInt(payload.size)
            buf.put(payload)
            return out
        }

        /**
         * Decodes a 9-byte binary media frame from [bytes]. Returns null if truncated or invalid.
         */
        fun unpackBinaryFrame(bytes: ByteBuffer): RemoteBinaryFrame? {
            if (bytes.remaining() < BINARY_HEADER_SIZE) return null
            val dup = bytes.duplicate().order(ByteOrder.BIG_ENDIAN)
            val frameType = dup.get()
            val timestampMs = dup.int.toLong() and 0xFFFFFFFFL
            val length = dup.int
            if (length < 0 || length > dup.remaining()) return null
            val payload = ByteArray(length)
            dup.get(payload)
            return RemoteBinaryFrame(frameType, timestampMs, payload)
        }

        private const val CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

        fun generatePairingCode(length: Int = 6): String {
            val rng = SecureRandom()
            return buildString(length) {
                repeat(length) {
                    append(CODE_ALPHABET[rng.nextInt(CODE_ALPHABET.length)])
                }
            }
        }

        fun buildAnyScreenWebClientHtml(
            wsPort: Int,
            wsScheme: String,
            width: Int,
            height: Int,
            webClientToken: String = ""
        ): String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<title>Bridge AnyScreen</title>
<style>
  :root { color-scheme: dark; --bg:#0d1117; --card:#161b22; --accent:#58a6ff; --text:#e6edf3; }
  * { box-sizing:border-box; margin:0; padding:0; font-family:system-ui,-apple-system,sans-serif; }
  body { background:var(--bg); color:var(--text); height:100dvh; display:flex; flex-direction:column; overflow:hidden; }
  header { display:flex; gap:8px; align-items:center; padding:8px 12px; background:var(--card); border-bottom:1px solid #30363d; flex-wrap:wrap; }
  input, button { background:#21262d; color:var(--text); border:1px solid #30363d; border-radius:8px; padding:8px 12px; font-size:14px; }
  button { cursor:pointer; }
  button.primary { background:var(--accent); color:#0d1117; font-weight:600; border:none; }
  main { flex:1; display:flex; align-items:center; justify-content:center; position:relative; overflow:hidden; }
  canvas { max-width:100%; max-height:100%; background:#000; border-radius:10px; touch-action:none; box-shadow:0 12px 36px rgba(0,0,0,.55); }
  #dropOverlay, #privacyOverlay { position:absolute; inset:12px; border-radius:14px; display:none; align-items:center; justify-content:center; text-align:center; padding:24px; font-size:18px; }
  #dropOverlay { border:2px dashed var(--accent); background:rgba(13,17,23,.82); }
  #privacyOverlay { background:rgba(13,17,23,.96); border:1px solid #30363d; color:#f0f6fc; font-weight:600; }
  footer { display:flex; gap:8px; padding:8px 12px; background:var(--card); border-top:1px solid #30363d; justify-content:center; flex-wrap:wrap; }
  #status { margin-left:auto; font-size:12px; opacity:.85; }
</style>
</head>
<body>
<header>
  <strong>Bridge AnyScreen</strong>
  <input id="code" maxlength="8" placeholder="6-char code" style="width:128px;text-transform:uppercase" />
  <button class="primary" id="connectBtn">Connect</button>
  <input id="clipInput" placeholder="Clipboard / Type text" style="min-width:170px;flex:1" />
  <button id="sendTextBtn">Type</button>
  <button id="sendClipBtn">Sync Clip</button>
  <span id="status">Disconnected</span>
</header>
<main id="stage">
  <canvas id="screen" width="$width" height="$height"></canvas>
  <div id="dropOverlay">Drop file to transfer to phone</div>
  <div id="privacyOverlay">Stream paused while Banking/UPI app is open</div>
</main>
<footer>
  <button onclick="sendKey('back')">Back</button>
  <button onclick="sendKey('home')">Home</button>
  <button onclick="sendKey('recents')">Recents</button>
  <button onclick="sendKey('notifications')">Shade</button>
  <button onclick="sendKey('volume_down')">Vol -</button>
  <button onclick="sendKey('volume_up')">Vol +</button>
  <button onclick="sendKey('lock')">Lock</button>
  <button onclick="sendKey('screenshot')">Shot</button>
  <button id="muteBtn" onclick="toggleAudioMute()">Audio On</button>
  <button onclick="requestKeyframe()">Refresh</button>
</footer>
<script>
const canvas = document.getElementById('screen');
const ctx = canvas.getContext('2d');
const statusEl = document.getElementById('status');
const privacyOverlay = document.getElementById('privacyOverlay');
const muteBtn = document.getElementById('muteBtn');
const browserClientId = 'webclient-' + Math.random().toString(36).slice(2, 12);
const hashParams = new URLSearchParams(window.location.hash ? window.location.hash.slice(1) : '');
const webClientToken = hashParams.get('token') || '$webClientToken';
if (hashParams.has('token') && window.history && window.history.replaceState) {
  window.history.replaceState(null, '', window.location.pathname + window.location.search);
}
let ws = null, decoder = null, spsPps = null, dragging = false, ts = 0;
let audioCtx = null, audioMuted = false, nextAudioTime = 0;

function ensureWebAudio() {
  if (!audioCtx && (window.AudioContext || window.webkitAudioContext)) {
    const AC = window.AudioContext || window.webkitAudioContext;
    audioCtx = new AC({ sampleRate: 48000 });
    nextAudioTime = audioCtx.currentTime;
  }
  if (audioCtx && audioCtx.state === 'suspended') {
    audioCtx.resume().catch(() => {});
  }
}

function toggleAudioMute() {
  audioMuted = !audioMuted;
  muteBtn.textContent = audioMuted ? 'Muted' : 'Audio On';
  if (!audioMuted) ensureWebAudio();
}

function playPcm48kStereo(pcmBytes) {
  if (audioMuted || pcmBytes.byteLength < 4) return;
  ensureWebAudio();
  if (!audioCtx) return;
  const sampleCount = Math.floor(pcmBytes.byteLength / 4);
  if (sampleCount <= 0) return;
  const dv = new DataView(pcmBytes.buffer, pcmBytes.byteOffset, sampleCount * 4);
  const audioBuf = audioCtx.createBuffer(2, sampleCount, 48000);
  const left = audioBuf.getChannelData(0);
  const right = audioBuf.getChannelData(1);
  for (let i = 0; i < sampleCount; i++) {
    left[i] = dv.getInt16(i * 4, true) / 32768.0;
    right[i] = dv.getInt16(i * 4 + 2, true) / 32768.0;
  }
  const src = audioCtx.createBufferSource();
  src.buffer = audioBuf;
  src.connect(audioCtx.destination);
  const now = audioCtx.currentTime;
  if (nextAudioTime < now || nextAudioTime > now + 0.25) {
    nextAudioTime = now + 0.02;
  }
  src.start(nextAudioTime);
  nextAudioTime += audioBuf.duration;
}

function setStatus(s) { statusEl.textContent = s; }

function setPrivacyPaused(paused, message) {
  privacyOverlay.textContent = message || 'Stream paused while Banking/UPI app is open';
  privacyOverlay.style.display = paused ? 'flex' : 'none';
  if (paused) {
    ctx.fillStyle = '#000';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    setStatus('Privacy Paused');
  } else if (ws && ws.readyState === 1) {
    setStatus('Live');
  }
}

function bytesToHex(u8) {
  return Array.from(u8).map(b => b.toString(16).padStart(2, '0')).join('');
}

function sha256Fallback(data) {
  const K = [
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
  ];
  const H = [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  const bitLen = data.length * 8;
  const padLen = ((data.length + 9 + 63) >> 6) << 6;
  const buf = new Uint8Array(padLen);
  buf.set(data);
  buf[data.length] = 0x80;
  const dv = new DataView(buf.buffer);
  dv.setUint32(padLen - 8, Math.floor(bitLen / 0x100000000), false);
  dv.setUint32(padLen - 4, bitLen >>> 0, false);
  const W = new Uint32Array(64);
  for (let off = 0; off < padLen; off += 64) {
    for (let i = 0; i < 16; i++) W[i] = dv.getUint32(off + i * 4, false);
    for (let i = 16; i < 64; i++) {
      const s0 = ((W[i-15] >>> 7) | (W[i-15] << 25)) ^ ((W[i-15] >>> 18) | (W[i-15] << 14)) ^ (W[i-15] >>> 3);
      const s1 = ((W[i-2] >>> 17) | (W[i-2] << 15)) ^ ((W[i-2] >>> 19) | (W[i-2] << 13)) ^ (W[i-2] >>> 10);
      W[i] = (W[i-16] + s0 + W[i-7] + s1) >>> 0;
    }
    let [a,b,c,d,e,f,g,h] = H;
    for (let i = 0; i < 64; i++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ (~e & g);
      const t1 = (h + S1 + ch + K[i] + W[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const t2 = (S0 + maj) >>> 0;
      h = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0;
    }
    H[0]=(H[0]+a)>>>0; H[1]=(H[1]+b)>>>0; H[2]=(H[2]+c)>>>0; H[3]=(H[3]+d)>>>0;
    H[4]=(H[4]+e)>>>0; H[5]=(H[5]+f)>>>0; H[6]=(H[6]+g)>>>0; H[7]=(H[7]+h)>>>0;
  }
  const out = new Uint8Array(32);
  const odv = new DataView(out.buffer);
  for (let i = 0; i < 8; i++) odv.setUint32(i * 4, H[i], false);
  return out;
}

async function computeSha256Hex(u8) {
  if (window.crypto && window.crypto.subtle) {
    const dig = await crypto.subtle.digest('SHA-256', u8);
    return bytesToHex(new Uint8Array(dig));
  }
  return bytesToHex(sha256Fallback(u8));
}

async function computeAuthProofHex(challengeHex, clientFp, serverFp, code) {
  const enc = new TextEncoder();
  const keyBytes = enc.encode(code.trim().toUpperCase());
  const payload = [
    (challengeHex || '').trim().toLowerCase(),
    (clientFp || '').trim().toLowerCase(),
    (serverFp || '').trim().toLowerCase(),
    'bridge-cert-bound-v1'
  ].join('|');
  const msgBytes = enc.encode(payload);
  if (window.crypto && window.crypto.subtle) {
    const key = await crypto.subtle.importKey('raw', keyBytes, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
    const sig = await crypto.subtle.sign('HMAC', key, msgBytes);
    return bytesToHex(new Uint8Array(sig));
  }
  const blockKey = keyBytes.length > 64 ? sha256Fallback(keyBytes) : keyBytes;
  const kPad = new Uint8Array(64);
  kPad.set(blockKey);
  const ipad = new Uint8Array(64 + msgBytes.length);
  const opad = new Uint8Array(64 + 32);
  for (let i = 0; i < 64; i++) { ipad[i] = kPad[i] ^ 0x36; opad[i] = kPad[i] ^ 0x5c; }
  ipad.set(msgBytes, 64);
  opad.set(sha256Fallback(ipad), 64);
  return bytesToHex(sha256Fallback(opad));
}

function initDecoder() {
  if (!('VideoDecoder' in window)) {
    setStatus('WebCodecs unavailable (HTTPS required)');
    return;
  }
  if (decoder) { try { decoder.close(); } catch(e){} }
  decoder = new VideoDecoder({
    output: frame => {
      if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
        canvas.width = frame.displayWidth;
        canvas.height = frame.displayHeight;
      }
      ctx.drawImage(frame, 0, 0, canvas.width, canvas.height);
      frame.close();
    },
    error: e => setStatus('Decode error: ' + e.message)
  });
  decoder.configure({ codec: 'avc1.42E01E', optimizeForLatency: true, avc: { format: 'annexb' } });
}

function connect() {
  const code = document.getElementById('code').value.trim().toUpperCase();
  if (!code) { setStatus('Enter pairing code'); return; }
  if (!webClientToken) { setStatus('Open full QR/copied link (missing #token=)'); return; }
  const host = window.location.hostname || '127.0.0.1';
  ws = new WebSocket('$wsScheme://' + host + ':$wsPort');
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => {
    setStatus('Handshaking...');
    initDecoder();
  };
  ws.onclose = () => { setPrivacyPaused(false, ''); setStatus('Disconnected'); };
  ws.onerror = () => setStatus('Socket error');
  ws.onmessage = async ev => {
    if (typeof ev.data === 'string') {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'hello') {
        const proof = await computeAuthProofHex(msg.challenge, browserClientId, msg.serverCertFingerprint || '', code);
        sendJson({ type: 'auth', proof, clientCertFingerprint: browserClientId, webClientToken });
      } else if (msg.type === 'auth_ok') {
        setStatus(msg.privacyPaused ? 'Privacy Paused' : 'Live');
        setPrivacyPaused(!!msg.privacyPaused, msg.message || '');
      } else if (msg.type === 'auth_error') {
        setStatus(msg.message || 'Auth failed');
      } else if (msg.type === 'privacy_paused') {
        setPrivacyPaused(!!msg.paused, msg.message || '');
      } else if (msg.type === 'clipboard' && msg.text) {
        document.getElementById('clipInput').value = msg.text;
        navigator.clipboard?.writeText(msg.text).catch(()=>{});
      } else if (msg.type === 'file_drop_ack') {
        setStatus(msg.ok ? ('Saved ' + msg.name) : (msg.error || 'File drop rejected'));
      }
      return;
    }
    const u8 = new Uint8Array(ev.data);
    if (u8.length < 9) return;
    const dv = new DataView(ev.data);
    const type = u8[0];
    const frameTsMs = dv.getUint32(1, false);
    const bodyLen = dv.getUint32(5, false);
    if (9 + bodyLen > u8.length) return;
    const body = u8.subarray(9, 9 + bodyLen);
    if (type === 0x00) {
      spsPps = body.slice();
      return;
    }
    if (type === 0x11) {
      playPcm48kStereo(body);
      return;
    }
    if ((type === 0x01 || type === 0x02) && decoder && decoder.state === 'configured') {
      let data = body;
      if (type === 0x01 && spsPps && spsPps.length > 0) {
        const merged = new Uint8Array(spsPps.length + body.length);
        merged.set(spsPps, 0);
        merged.set(body, spsPps.length);
        data = merged;
      }
      ts = frameTsMs > 0 ? frameTsMs * 1000 : (ts + 33333);
      try {
        decoder.decode(new EncodedVideoChunk({
          type: type === 0x01 ? 'key' : 'delta',
          timestamp: ts,
          data
        }));
      } catch (e) {}
    }
  };
}

function sendJson(obj) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj)); }
function sendKey(key) { sendJson({ type: 'key', key }); }
function requestKeyframe() { sendJson({ type: 'request_keyframe' }); }

function normCoords(e) {
  const r = canvas.getBoundingClientRect();
  return {
    x: Math.max(0, Math.min(1, (e.clientX - r.left) / r.width)),
    y: Math.max(0, Math.min(1, (e.clientY - r.top) / r.height))
  };
}

canvas.addEventListener('pointerdown', e => {
  dragging = true;
  canvas.setPointerCapture(e.pointerId);
  const p = normCoords(e);
  sendJson({ type: 'touch', action: 'down', x: p.x, y: p.y });
});
canvas.addEventListener('pointermove', e => {
  if (!dragging) return;
  const p = normCoords(e);
  sendJson({ type: 'touch', action: 'move', x: p.x, y: p.y });
});
canvas.addEventListener('pointerup', e => {
  if (!dragging) return;
  dragging = false;
  const p = normCoords(e);
  sendJson({ type: 'touch', action: 'up', x: p.x, y: p.y });
});
canvas.addEventListener('pointercancel', e => {
  if (!dragging) return;
  dragging = false;
  const p = normCoords(e);
  sendJson({ type: 'touch', action: 'cancel', x: p.x, y: p.y });
});
canvas.addEventListener('wheel', e => {
  e.preventDefault();
  const p = normCoords(e);
  sendJson({ type: 'scroll', x: p.x, y: p.y, dx: -e.deltaX, dy: -e.deltaY });
}, { passive: false });

document.getElementById('connectBtn').onclick = connect;
document.getElementById('sendTextBtn').onclick = () => {
  const el = document.getElementById('clipInput');
  if (el.value) { sendJson({ type: 'text', value: el.value }); el.value = ''; }
};
document.getElementById('sendClipBtn').onclick = () => {
  const el = document.getElementById('clipInput');
  if (el.value) sendJson({ type: 'clipboard', text: el.value });
};

const stage = document.getElementById('stage');
const overlay = document.getElementById('dropOverlay');
stage.addEventListener('dragover', e => { e.preventDefault(); overlay.style.display = 'flex'; });
stage.addEventListener('dragleave', () => { overlay.style.display = 'none'; });
stage.addEventListener('drop', async e => {
  e.preventDefault();
  overlay.style.display = 'none';
  const file = e.dataTransfer.files?.[0];
  if (!file || !ws || ws.readyState !== 1) return;
  const buf = new Uint8Array(await file.arrayBuffer());
  const sha256 = await computeSha256Hex(buf);
  const chunkSize = 65536;
  const totalChunks = Math.max(1, Math.ceil(buf.length / chunkSize));
  const id = Math.random().toString(36).slice(2, 10);
  sendJson({ type: 'file_drop_start', id, name: file.name, chunks: totalChunks, sha256 });
  for (let i = 0; i < buf.length; i += chunkSize) {
    const slice = buf.subarray(i, i + chunkSize);
    let bin = '';
    for (let j = 0; j < slice.length; j++) bin += String.fromCharCode(slice[j]);
    sendJson({ type: 'file_drop_chunk', id, data: btoa(bin) });
  }
  sendJson({ type: 'file_drop_end', id });
  setStatus('Sent ' + file.name);
});
</script>
</body>
</html>
        """.trimIndent()
    }
}
