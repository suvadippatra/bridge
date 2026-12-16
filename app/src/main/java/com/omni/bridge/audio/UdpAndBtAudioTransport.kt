package com.omni.bridge.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.wifi.WifiManager
import com.omni.bridge.AudioEngineState
import com.omni.bridge.AudioTransportMode
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PeerClockSyncResult
import com.omni.bridge.TimestampedAudioFrame
import com.omni.bridge.TransportType
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import com.omni.bridge.security.PasswordStreamCrypto
import com.omni.bridge.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages NTP 5-ping clock synchronization, UDP Multicast (`239.255.45.56:45456` with
 * `WifiManager.MulticastLock` acquisition/release) / Unicast transport, Bluetooth RFCOMM
 * 16kHz Mono fallback streaming, Packet-Loss Concealment (PLC), and jitter-buffer `AudioTrack` playout.
 */
class UdpAndBtAudioTransport(
    private val context: Context,
    private val localDeviceId: String,
    private val scope: CoroutineScope,
    private val routerProvider: () -> TransportRouter?,
    private val groupCoordinatorProvider: () -> StudioGroupCoordinator,
    private val stateReader: () -> AudioEngineState,
    private val stateUpdater: (AudioEngineState.() -> AudioEngineState) -> Unit,
    private val onLocalBtFrameObserver: ((ByteArray) -> Unit)? = null
) {
    val clockSyncController = AudioClockSyncController(routerProvider, stateUpdater)
    val perDeviceOffsetsMs: ConcurrentHashMap<String, Long> get() = clockSyncController.perDeviceOffsetsMs

    private val receiverJitterQueue = PriorityQueue<TimestampedAudioFrame>()
    private val jitterFrameSignal = Channel<Unit>(Channel.CONFLATED)
    private val cachedInetAddresses = ConcurrentHashMap<String, InetAddress>()
    val mixerRuntimeState = SpatialMixer.MixerRuntimeState()
    private val jitterLock = Any()
    private val txFramesCounter = AtomicLong(0L)
    private val rxFramesCounter = AtomicLong(0L)

    internal fun getTxFramesCount(): Long = txFramesCounter.get()
    internal fun getRxFramesCount(): Long = rxFramesCounter.get()

    @Volatile
    private var sessionLinkSeal: LinkSeal? = null

    @Volatile
    private var passwordStreamSessionId: String = ""

    @Volatile
    private var passwordStreamKey: ByteArray? = null

    private val encryptedAudioSeq = AtomicLong(1L)

    fun configurePasswordAudioKey(sessionId: String, key32: ByteArray?) {
        passwordStreamSessionId = if (key32 != null && key32.size == 32) sessionId else ""
        passwordStreamKey = key32?.copyOf()
    }

    private var udpTxSocket: DatagramSocket? = null
    private var udpRxSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var receiverTrack: AudioTrack? = null

    private var udpReceiverJob: Job? = null
    private var btReceiverJob: Job? = null
    private var receiverPlayoutJob: Job? = null

    fun getSyncedTimeMs(): Long = clockSyncController.getSyncedTimeMs()

    fun getPerDeviceOffsetMs(deviceId: String): Long = clockSyncController.getPerDeviceOffsetMs(deviceId)

    fun setReceiverTrackVolume(volume: Float) {
        runCatching { receiverTrack?.setVolume(volume) }
    }

    /**
     * Configures or clears the session [LinkSeal] used to AEAD-encrypt UDP `:45456` audio datagrams.
     */
    fun setSessionLinkSeal(seal: LinkSeal?) {
        sessionLinkSeal = seal
    }

    /**
     * Derives and activates a directional [LinkSeal] from [masterKey] for UDP `:45456` audio datagrams,
     * or clears encryption if [masterKey] is null or empty.
     */
    fun configureSessionLinkSealKey(
        masterKey: ByteArray?,
        role: LinkRole = LinkRole.INITIATOR,
        sessionSalt: ByteArray = DEFAULT_UDP_SEAL_SALT,
        preferredCipher: LinkCipherSuite = LinkCipherSuite.AES_256_GCM
    ) {
        sessionLinkSeal = if (masterKey == null || masterKey.isEmpty()) {
            null
        } else {
            LinkSeal(
                masterKey = masterKey,
                role = role,
                sessionSalt = sessionSalt,
                preferredCipher = preferredCipher
            )
        }
    }

    private fun resolveActivePasswordStream(): Pair<String, ByteArray>? {
        val localKey = passwordStreamKey
        val localSid = passwordStreamSessionId
        if (localKey != null && localKey.size == 32 && localSid.isNotBlank()) {
            return localSid to localKey
        }
        return routerProvider()?.tempNearbyEngine?.getActivePasswordStreamKey()
    }

    private fun sealUdpPacketIfConfigured(plainBytes: ByteArray): ByteArray? {
        val pw = resolveActivePasswordStream()
        if (pw != null) {
            return PasswordStreamCrypto.sealAudioFrame(
                derivedKey = pw.second,
                sessionId = pw.first,
                frameSequence = encryptedAudioSeq.getAndIncrement(),
                plainFrame = plainBytes
            )
        }
        val seal = sessionLinkSeal ?: return plainBytes
        return runCatching { seal.seal(plainBytes, UDP_AUDIO_SEAL_AAD) }.getOrNull()
    }

    fun openTxSocket() {
        runCatching { udpTxSocket?.close() }
        udpTxSocket = DatagramSocket().apply {
            broadcast = true
            reuseAddress = true
            runCatching { trafficClass = 0xB8 }
        }
    }

    fun closeTxSocket() {
        runCatching { udpTxSocket?.close() }
        udpTxSocket = null
    }

    fun setMasterSpeakerDelayMs(delayMs: Long) = clockSyncController.setMasterSpeakerDelayMs(delayMs)

    fun setActionDelayMs(delayMs: Long) = clockSyncController.setActionDelayMs(delayMs)

    fun setPerDeviceAcousticOffsetMs(deviceId: String, offsetMs: Long) =
        clockSyncController.setPerDeviceAcousticOffsetMs(deviceId, offsetMs)

    fun applyCalibrationSettings(
        actionDelayMs: Long,
        masterSpeakerDelayMs: Long,
        perDeviceOffsetMap: Map<String, Long>
    ) = clockSyncController.applyCalibrationSettings(actionDelayMs, masterSpeakerDelayMs, perDeviceOffsetMap)

    suspend fun syncClocksWithPeers(pingCount: Int = MultiSpeakerAudioEngine.NTP_PING_COUNT): Map<String, PeerClockSyncResult> =
        clockSyncController.syncClocksWithPeers(pingCount)

    fun applyMeasuredClockOffset(offsetMs: Long, rttMs: Long = 0L) =
        clockSyncController.applyMeasuredClockOffset(offsetMs, rttMs)

    fun broadcastCapturedAudioFrame(
        basePlayAtSyncedMs: Long,
        sequence: Int,
        pcm48kStereoBytes: ByteArray
    ) {
        val router = routerProvider()
        val coordinator = groupCoordinatorProvider()
        val allowedTargets = coordinator.resolveActiveBroadcastTargetIds()
        val isPasswordGroup = stateReader().isGroupPasswordProtected
        val tempState = router?.tempNearbyEngine?.state?.value
        val isTempBroadcasting = tempState?.isBroadcasting == true
        val isTempLocked = tempState?.passcodeEnabled == true
        val tempGuestIps = if (isTempBroadcasting) {
            router?.tempNearbyEngine?.getVerifiedTempGuestIps().orEmpty()
        } else {
            emptySet()
        }

        // Strictly block unjoined peers when password protection is enabled (unless Temp Broadcast is active)!
        if (isPasswordGroup && allowedTargets.isEmpty() && !isTempBroadcasting) {
            return
        }
        val peers = router?.peers?.value.orEmpty().filter { peer ->
            allowedTargets.contains(peer.deviceId) &&
                !coordinator.mutedGroupMembers.contains(peer.deviceId)
        }
        val wifiPeers = peers.filter {
            !it.ipAddress.isNullOrBlank() && it.activeTransport != TransportType.BLUETOOTH_RFCOMM
        }
        val sock = udpTxSocket

        if (sock != null && (wifiPeers.isNotEmpty() || tempGuestIps.isNotEmpty() || (!isPasswordGroup && !isTempLocked && (router?.health?.value?.localIpv4 != null || isTempBroadcasting)))) {
            if (wifiPeers.isNotEmpty() || tempGuestIps.isNotEmpty()) {
                for (peer in wifiPeers) {
                    val host = peer.ipAddress ?: continue
                    val peerOffset = perDeviceOffsetsMs[peer.deviceId] ?: 0L
                    val plainPacketBytes = MultiSpeakerAudioEngine.encodeWireAudioFrame(
                        playAtSyncedTimestampMs = basePlayAtSyncedMs + peerOffset,
                        sequence = sequence,
                        pcmBytes = pcm48kStereoBytes
                    )
                    val packetBytes = sealUdpPacketIfConfigured(plainPacketBytes) ?: continue
                    runCatching {
                        val dp = DatagramPacket(
                            packetBytes,
                            packetBytes.size,
                            cachedInetAddresses.getOrPut(host) { InetAddress.getByName(host) },
                            MultiSpeakerAudioEngine.UDP_AUDIO_PORT
                        )
                        sock.send(dp)
                    }
                }
                val peerIpSet = wifiPeers.mapNotNull { it.ipAddress }.toSet()
                val activeTempPw = router?.tempNearbyEngine?.getActivePasswordStreamKey()
                for (guestIp in tempGuestIps) {
                    if (peerIpSet.contains(guestIp)) continue
                    val plainPacketBytes = MultiSpeakerAudioEngine.encodeWireAudioFrame(
                        playAtSyncedTimestampMs = basePlayAtSyncedMs,
                        sequence = sequence,
                        pcmBytes = pcm48kStereoBytes
                    )
                    // Zero plaintext leakage: when password lock is enabled, ALWAYS AEAD-encrypt guest UDP frames
                    val guestPacketBytes = when {
                        isTempLocked -> {
                            val (sid, key) = activeTempPw ?: continue
                            PasswordStreamCrypto.sealAudioFrame(
                                derivedKey = key,
                                sessionId = sid,
                                frameSequence = encryptedAudioSeq.getAndIncrement(),
                                plainFrame = plainPacketBytes
                            )
                        }
                        else -> plainPacketBytes
                    }
                    runCatching {
                        val dp = DatagramPacket(
                            guestPacketBytes,
                            guestPacketBytes.size,
                            cachedInetAddresses.getOrPut(guestIp) { InetAddress.getByName(guestIp) },
                            MultiSpeakerAudioEngine.UDP_AUDIO_PORT
                        )
                        sock.send(dp)
                    }
                }
            } else if (!isPasswordGroup && !isTempLocked) {
                val plainPacketBytes = MultiSpeakerAudioEngine.encodeWireAudioFrame(
                    playAtSyncedTimestampMs = basePlayAtSyncedMs,
                    sequence = sequence,
                    pcmBytes = pcm48kStereoBytes
                )
                val packetBytes = if (isTempBroadcasting) {
                    plainPacketBytes
                } else {
                    sealUdpPacketIfConfigured(plainPacketBytes)
                }
                if (packetBytes != null) {
                    runCatching {
                        val group = cachedInetAddresses.getOrPut(MultiSpeakerAudioEngine.UDP_AUDIO_MULTICAST_GROUP) {
                            InetAddress.getByName(MultiSpeakerAudioEngine.UDP_AUDIO_MULTICAST_GROUP)
                        }
                        sock.send(DatagramPacket(packetBytes, packetBytes.size, group, MultiSpeakerAudioEngine.UDP_AUDIO_PORT))
                    }
                }
            }
            val txCount = txFramesCounter.incrementAndGet()
            if (txCount % 100L == 0L) {
                stateUpdater {
                    copy(txFramesSent = txCount, activeTransportMode = AudioTransportMode.WIFI_UDP_PCM48)
                }
            }
            return
        }

        if (router != null && router.getActiveBtAudioStreams().isNotEmpty()) {
            val btPeer = peers.firstOrNull { it.activeTransport == TransportType.BLUETOOTH_RFCOMM }
            if (isPasswordGroup && btPeer == null) return
            val peerOffset = btPeer?.let { perDeviceOffsetsMs[it.deviceId] } ?: 0L
            val downsampledMono16k = MultiSpeakerAudioEngine.downsample48kStereoTo16kMono(pcm48kStereoBytes)
            val activePw = resolveActivePasswordStream()
            val payloadPcm = if (activePw != null) {
                PasswordStreamCrypto.sealAudioFrame(
                    derivedKey = activePw.second,
                    sessionId = activePw.first,
                    frameSequence = encryptedAudioSeq.getAndIncrement(),
                    plainFrame = downsampledMono16k
                )
            } else {
                downsampledMono16k
            }
            val btPayload = MultiSpeakerAudioEngine.encodeBluetoothStreamFrame(
                playAtSyncedTimestampMs = basePlayAtSyncedMs + peerOffset,
                sequence = sequence,
                pcmBytes = payloadPcm
            )
            if (router.sendBtAudioFrame(btPayload, allowedTargets)) {
                val txCount = txFramesCounter.incrementAndGet()
                if (txCount % 100L == 0L) {
                    stateUpdater {
                        copy(txFramesSent = txCount, activeTransportMode = AudioTransportMode.BLUETOOTH_RFCOMM_MONO16)
                    }
                }
            }
        }
    }

    /**
     * Transmits an already-resampled 16 kHz mono PCM16 frame for Android 8+ Bluetooth Speaker Mode
     * directly over the active Bluetooth RFCOMM audio stream (AEAD-encrypted when password locked).
     */
    fun sendBluetoothSpeakerMono16kFrame(
        basePlayAtSyncedMs: Long,
        sequence: Int,
        mono16kPcmBytes: ByteArray
    ): Boolean {
        val activePw = resolveActivePasswordStream()
        val payloadPcm = if (activePw != null) {
            PasswordStreamCrypto.sealAudioFrame(
                derivedKey = activePw.second,
                sessionId = activePw.first,
                frameSequence = encryptedAudioSeq.getAndIncrement(),
                plainFrame = mono16kPcmBytes
            )
        } else {
            mono16kPcmBytes
        }
        val btPayload = MultiSpeakerAudioEngine.encodeBluetoothStreamFrame(
            playAtSyncedTimestampMs = basePlayAtSyncedMs,
            sequence = sequence,
            pcmBytes = payloadPcm
        )
        onLocalBtFrameObserver?.invoke(btPayload)
        val router = routerProvider() ?: return onLocalBtFrameObserver != null
        val coordinator = groupCoordinatorProvider()
        val allowedTargets = coordinator.resolveActiveBroadcastTargetIds()
        val isPasswordGroup = stateReader().isGroupPasswordProtected
        if (isPasswordGroup && allowedTargets.isEmpty()) return false
        val sent = router.sendBtAudioFrame(btPayload, allowedTargets)
        if (sent) {
            val txCount = txFramesCounter.incrementAndGet()
            if (txCount % 50L == 0L) {
                stateUpdater {
                    copy(txFramesSent = txCount, activeTransportMode = AudioTransportMode.BLUETOOTH_RFCOMM_MONO16)
                }
            }
        }
        return sent
    }

    fun startSecondaryReceiver(engineEnabled: Boolean) {
        if (!engineEnabled) return
        if (udpReceiverJob?.isActive != true) {
            startUdpAudioReceiver()
        }
        if (receiverPlayoutJob?.isActive != true) {
            startReceiverJitterPlayoutLoop()
        }
        routerProvider()?.getActiveBtAudioStreams()?.entries?.firstOrNull()?.let { (peerKey, pair) ->
            if (btReceiverJob?.isActive != true) {
                startBluetoothAudioReceiver(peerKey, pair.first)
            }
        }
        stateUpdater {
            copy(
                isReceiving = true,
                activeTransportMode = resolveActiveTransportMode(),
                statusMessage = "Listening for multi-speaker audio on UDP :${MultiSpeakerAudioEngine.UDP_AUDIO_PORT} & BT RFCOMM"
            )
        }
    }

    fun stopReceiverPipeline() {
        udpReceiverJob?.cancel()
        btReceiverJob?.cancel()
        receiverPlayoutJob?.cancel()
        udpReceiverJob = null
        btReceiverJob = null
        receiverPlayoutJob = null

        runCatching { udpRxSocket?.close() }
        udpRxSocket = null
        releaseMulticastLock()

        runCatching { receiverTrack?.stop() }
        runCatching { receiverTrack?.release() }
        receiverTrack = null

        synchronized(jitterLock) {
            receiverJitterQueue.clear()
        }

        stateUpdater {
            copy(
                isReceiving = false,
                jitterQueueDepth = 0,
                activeTransportMode = if (isCapturing) activeTransportMode else AudioTransportMode.IDLE,
                statusMessage = "Secondary receiver stopped"
            )
        }
    }

    fun startBluetoothAudioReceiver(peerKey: String, inputStream: InputStream) {
        btReceiverJob?.cancel()
        btReceiverJob = scope.launch(Dispatchers.IO) {
            val dataIn = DataInputStream(BufferedInputStream(inputStream))
            val btDecoder = OpusOrAdpcmAudioCodec(
                sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_BT_HZ,
                channelCount = 1
            ).apply { startDecoder() }
            try {
                runCatching {
                    while (isActive) {
                        val playAtMs = try {
                            dataIn.readLong()
                        } catch (_: EOFException) {
                            break
                        }
                        val seq = dataIn.readInt()
                        val pcmLen = dataIn.readInt()
                        if (pcmLen <= 0 || pcmLen > MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO * 2) break
                        val rawPcm = ByteArray(pcmLen)
                        dataIn.readFully(rawPcm)

                        val activePw = resolveActivePasswordStream()
                        val decryptedOrRaw = if (rawPcm.isNotEmpty() && rawPcm[0] == PasswordStreamCrypto.AUDIO_FRAME_WIRE_TAG) {
                            val (sid, key) = activePw ?: continue
                            PasswordStreamCrypto.openAudioFrame(key, sid, rawPcm) ?: continue
                        } else if (activePw != null) {
                            // Drop unencrypted frames when password encryption is active
                            continue
                        } else {
                            rawPcm
                        }

                        val pcm = if (OpusOrAdpcmAudioCodec.isCompressedWireFrame(decryptedOrRaw)) {
                            btDecoder.decodeFrame(decryptedOrRaw)
                        } else {
                            decryptedOrRaw
                        }
                        if (pcm.isEmpty()) continue

                        val frame = TimestampedAudioFrame(
                            playAtSyncedTimestampMs = playAtMs,
                            sequence = seq,
                            pcmBytes = pcm,
                            sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_BT_HZ,
                            channelCount = 1
                        )
                        enqueueReceivedAudioFrame(frame, AudioTransportMode.BLUETOOTH_RFCOMM_MONO16)
                    }
                }
            } finally {
                btDecoder.releaseDecoder()
            }
        }
    }

    fun enqueueReceivedAudioFrame(
        frame: TimestampedAudioFrame,
        mode: AudioTransportMode = AudioTransportMode.WIFI_UDP_PCM48
    ) {
        val localOffset = perDeviceOffsetsMs[localDeviceId] ?: 0L
        val adjusted = if (localOffset != 0L) {
            frame.copy(playAtSyncedTimestampMs = frame.playAtSyncedTimestampMs + localOffset)
        } else {
            frame
        }
        val depth = synchronized(jitterLock) {
            if (receiverJitterQueue.size >= MultiSpeakerAudioEngine.MAX_JITTER_QUEUE_FRAMES) {
                receiverJitterQueue.poll()
            }
            receiverJitterQueue.offer(adjusted)
            receiverJitterQueue.size
        }
        jitterFrameSignal.trySend(Unit)
        stateUpdater {
            copy(jitterQueueDepth = depth, activeTransportMode = mode)
        }
    }

    fun isMulticastLockHeld(): Boolean = multicastLock?.isHeld == true

    private fun acquireMulticastLock() {
        runCatching {
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wifiMgr.createMulticastLock("BridgeAudioMulticast").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }
    }

    private fun startUdpAudioReceiver() {
        udpReceiverJob?.cancel()
        udpReceiverJob = scope.launch(Dispatchers.IO) {
            acquireMulticastLock()
            try {
                runCatching {
                    val socket = MulticastSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(MultiSpeakerAudioEngine.UDP_AUDIO_PORT))
                    }
                    runCatching {
                        socket.joinGroup(InetAddress.getByName(MultiSpeakerAudioEngine.UDP_AUDIO_MULTICAST_GROUP))
                    }
                    udpRxSocket = socket

                    val rxBuf = ByteArray(MultiSpeakerAudioEngine.AUDIO_HEADER_BYTES + MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO + 128)
                    while (isActive) {
                        val packet = DatagramPacket(rxBuf, rxBuf.size)
                        socket.receive(packet)
                        val activePw = resolveActivePasswordStream()
                        val seal = sessionLinkSeal
                        val isPwTagged = packet.length > 0 && packet.data[packet.offset] == PasswordStreamCrypto.AUDIO_FRAME_WIRE_TAG
                        val decoded = when {
                            activePw != null -> {
                                val raw = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                                val plain = PasswordStreamCrypto.openAudioFrame(activePw.second, activePw.first, raw) ?: continue
                                MultiSpeakerAudioEngine.decodeWireAudioFrame(
                                    buffer = plain,
                                    offset = 0,
                                    length = plain.size,
                                    sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                                    channelCount = 2
                                )
                            }
                            isPwTagged -> continue
                            seal != null -> {
                                val raw = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                                val plain = seal.open(raw, UDP_AUDIO_SEAL_AAD) ?: continue
                                MultiSpeakerAudioEngine.decodeWireAudioFrame(
                                    buffer = plain,
                                    offset = 0,
                                    length = plain.size,
                                    sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                                    channelCount = 2
                                )
                            }
                            else -> {
                                MultiSpeakerAudioEngine.decodeWireAudioFrame(
                                    buffer = packet.data,
                                    offset = packet.offset,
                                    length = packet.length,
                                    sampleRateHz = MultiSpeakerAudioEngine.SAMPLE_RATE_WIFI_HZ,
                                    channelCount = 2
                                )
                            }
                        } ?: continue
                        enqueueReceivedAudioFrame(decoded, AudioTransportMode.WIFI_UDP_PCM48)
                    }
                }
            } finally {
                releaseMulticastLock()
            }
        }
    }

    private fun startReceiverJitterPlayoutLoop() {
        receiverPlayoutJob?.cancel()
        receiverPlayoutJob = scope.launch(Dispatchers.IO) {
            var activeSampleRate = 0
            var activeChannels = 0
            var lastPlayedBytes: ByteArray? = null
            var lastPlayedLength = 0
            var plcOutBuffer = ByteArray(MultiSpeakerAudioEngine.PCM_FRAME_BYTES_48K_STEREO)
            val coordinator = groupCoordinatorProvider()

            while (isActive) {
                val head = synchronized(jitterLock) { receiverJitterQueue.peek() }
                if (head == null) {
                    jitterFrameSignal.receive()
                    continue
                }

                val nowSynced = getSyncedTimeMs()
                val deltaMs = head.playAtSyncedTimestampMs - nowSynced

                if (deltaMs < -MultiSpeakerAudioEngine.DRIFT_THRESHOLD_MS) {
                    val dropped = synchronized(jitterLock) { receiverJitterQueue.poll() }
                    if (dropped != null) {
                        // Packet-Loss Concealment (PLC): play attenuated (-6dB) last frame to prevent clicks
                        val plcSource = lastPlayedBytes
                        if (plcSource != null && lastPlayedLength > 0 && receiverTrack != null && !coordinator.isLocalMuted()) {
                            if (plcOutBuffer.size < lastPlayedLength) {
                                plcOutBuffer = ByteArray(lastPlayedLength)
                            }
                            SpatialMixer.attenuateFrameForPlcInto(plcSource, lastPlayedLength, plcOutBuffer)
                            receiverTrack?.write(plcOutBuffer, 0, lastPlayedLength)
                            lastPlayedBytes = null
                            lastPlayedLength = 0
                        }
                        stateUpdater {
                            copy(
                                rxLateFramesDropped = rxLateFramesDropped + 1L,
                                jitterQueueDepth = synchronized(jitterLock) { receiverJitterQueue.size },
                                lastDriftCorrectionMs = deltaMs
                            )
                        }
                    }
                    continue
                }

                if (deltaMs > 4L) {
                    withTimeoutOrNull((deltaMs - 2L).coerceIn(1L, 10L)) { jitterFrameSignal.receive() }
                    continue
                }

                val frameToPlay = synchronized(jitterLock) { receiverJitterQueue.poll() } ?: continue
                if (receiverTrack == null ||
                    activeSampleRate != frameToPlay.sampleRateHz ||
                    activeChannels != frameToPlay.channelCount
                ) {
                    runCatching { receiverTrack?.stop() }
                    runCatching { receiverTrack?.release() }
                    val mask = if (frameToPlay.channelCount == 1) {
                        AudioFormat.CHANNEL_OUT_MONO
                    } else {
                        AudioFormat.CHANNEL_OUT_STEREO
                    }
                    receiverTrack = createLowLatencyAudioTrack(
                        sampleRateHz = frameToPlay.sampleRateHz,
                        channelOutMask = mask,
                        frameBytes = frameToPlay.pcmBytes.size
                    ).also {
                        it.setVolume(if (coordinator.isLocalMuted()) 0f else 1f)
                        it.play()
                    }
                    activeSampleRate = frameToPlay.sampleRateHz
                    activeChannels = frameToPlay.channelCount
                }

                val localConfig = coordinator.getLocalSpeakerConfig()
                mixerRuntimeState.eqPreset = stateReader().audioEqPreset
                if (!localConfig.isMuted && !coordinator.isLocalMuted()) {
                    val frameLen = frameToPlay.pcmBytes.size
                    val mixedBytes = SpatialMixer.processPcm16FrameInto(
                        pcmBytes = frameToPlay.pcmBytes,
                        length = frameLen,
                        channelCount = frameToPlay.channelCount,
                        config = localConfig,
                        runtimeState = mixerRuntimeState
                    )
                    lastPlayedBytes = mixedBytes
                    lastPlayedLength = frameLen
                    receiverTrack?.write(mixedBytes, 0, frameLen)
                }
                val played = rxFramesCounter.incrementAndGet()
                if (played % 100L == 0L) {
                    stateUpdater {
                        copy(
                            rxFramesPlayed = played,
                            jitterQueueDepth = synchronized(jitterLock) { receiverJitterQueue.size },
                            lastDriftCorrectionMs = deltaMs
                        )
                    }
                }
            }
        }
    }

    fun createLowLatencyAudioTrack(
        sampleRateHz: Int,
        channelOutMask: Int,
        frameBytes: Int
    ): AudioTrack {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(channelOutMask)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            channelOutMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 4)

        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    fun resolveActiveTransportMode(): AudioTransportMode {
        val router = routerProvider() ?: return AudioTransportMode.IDLE
        val peers = router.peers.value
        return when {
            peers.any { !it.ipAddress.isNullOrBlank() } -> AudioTransportMode.WIFI_UDP_PCM48
            peers.any { it.activeTransport == TransportType.BLUETOOTH_RFCOMM } ||
                router.getActiveBtAudioStreams().isNotEmpty() -> AudioTransportMode.BLUETOOTH_RFCOMM_MONO16
            else -> AudioTransportMode.WIFI_UDP_PCM48
        }
    }

    fun release() {
        stopReceiverPipeline()
        closeTxSocket()
    }

    companion object {
        private val UDP_AUDIO_SEAL_AAD = "bridge-udp-audio-45456".toByteArray(Charsets.UTF_8)
        private val DEFAULT_UDP_SEAL_SALT = "bridge-udp-audio-v1".toByteArray(Charsets.UTF_8)
    }
}
