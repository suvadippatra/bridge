package com.omni.bridge.mesh

import android.content.Context
import android.net.wifi.aware.PeerHandle
import android.util.Base64
import com.omni.bridge.ControlPacket
import com.omni.bridge.PacketCodec
import com.omni.bridge.audio.ImaAdpcmCodec
import com.omni.bridge.security.BlindTagGenerator
import com.omni.bridge.security.Ed25519IdentitySigner
import com.omni.bridge.security.SymmetricChainRatchet
import com.omni.bridge.security.X25519KeyPair
import com.omni.bridge.security.X3dhProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class MeshPeerSummary(
    val deviceId: String,
    val displayName: String,
    val hasVerifiedX3dhKeys: Boolean = false,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class OfflineMeshUiState(
    val isActive: Boolean = false,
    val l2capStatus: BleL2capStatus = BleL2capStatus(),
    val nanStatus: WifiAwareNanStatus = WifiAwareNanStatus(),
    val lanBridgeActive: Boolean = false,
    val peers: List<MeshPeerSummary> = emptyList(),
    val messages: List<MeshChatMessage> = emptyList(),
    val typingPeers: List<ActiveTypingPeer> = emptyList(),
    val queuedEnvelopeCount: Int = 0,
    val verifiedPeerKeysCount: Int = 0,
    val isRecordingVoicePtt: Boolean = false,
    val statusNote: String = "Offline Mesh Ready"
)

private data class PeerMeshKeyBundle(
    val deviceId: String,
    val ed25519Pub: ByteArray,
    val x25519IdentityPub: ByteArray,
    val x25519SignedPreKeyPub: ByteArray
)

/**
 * Unified Dual-Radio Offline Mesh Coordinator combining:
 * - Pairless BLE Insecure L2CAP CoC ([BleL2capMeshTransport]) with dynamic PSM auto-connect
 * - Wi-Fi Aware NAN ([WifiAwareNanTransport]) with 255B chunking + ephemeral IPv6 NDP
 * - Existing Bridge LAN/BT/Wi-Fi Direct control link fallback
 * - Persistent Ed25519 envelope authentication ([Ed25519IdentitySigner])
 * - Asynchronous X3DH key agreement ([X3dhProtocol]) + per-sender epoch [SymmetricChainRatchet]
 * - Automatic `StoreDigest` reconciliation on every peer encounter
 * - Compressed 4-bit IMA-ADPCM encrypted voice PTT clip delivery
 */
class OfflineMeshCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val localDeviceIdProvider: () -> String,
    private val localDeviceNameProvider: () -> String,
    private val sharedMeshSecretProvider: () -> ByteArray,
    private val onSendViaBridgeTransports: (ControlPacket) -> Boolean,
    private val onL2capPsmChanged: (Int) -> Unit = {},
    private val onIncomingVoiceClipReady: ((ByteArray) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val router = OfflineMeshRouter()

    private val localEd25519KeyPair: Pair<ByteArray, ByteArray> by lazy { loadOrCreateEd25519Identity() }
    private val localX25519Identity: X25519KeyPair by lazy { loadOrCreateX25519Key(KEY_X25519_ID_PRIV, KEY_X25519_ID_PUB) }
    private val localX25519SignedPreKey: X25519KeyPair by lazy { loadOrCreateX25519Key(KEY_X25519_SPK_PRIV, KEY_X25519_SPK_PUB) }
    private val localPreKeySignature: ByteArray by lazy {
        Ed25519IdentitySigner.sign(
            privateKey = localEd25519KeyPair.first,
            data = preKeySignData(localDeviceIdProvider(), localX25519Identity.publicKey, localX25519SignedPreKey.publicKey)
        )
    }

    // Increment TX epoch on each cold launch so restarts never collide with a peer's cached ratchet index.
    private val localTxEpoch: Int by lazy {
        val next = prefs.getInt(KEY_TX_EPOCH, 0) + 1
        prefs.edit().putInt(KEY_TX_EPOCH, next).apply()
        next
    }

    private val txBroadcastRatchet: SymmetricChainRatchet by lazy {
        deriveBroadcastChainRatchet(
            originDeviceId = localDeviceIdProvider(),
            epoch = localTxEpoch,
            senderEd25519Pub = localEd25519KeyPair.second
        )
    }

    private data class OutboundX3dhSession(
        val ephemeralPubBase64: String,
        val peerIdentityPubBase64: String,
        val peerSignedPreKeyPubBase64: String,
        val ratchet: SymmetricChainRatchet
    )

    // Per-(originDeviceId|epoch) broadcast RX ratchets prevent cross-peer collision and restart desync.
    private val rxRatchetsBySenderEpoch = ConcurrentHashMap<String, SymmetricChainRatchet>()
    // Per-peer 1:1 X3DH outbound/inbound ratchets advance symmetric chain keys per message (idx = 0, 1, 2...) for forward secrecy.
    private val txX3dhSessionsByPeer = ConcurrentHashMap<String, OutboundX3dhSession>()
    private val rxX3dhRatchetsByPeerEph = ConcurrentHashMap<String, SymmetricChainRatchet>()
    private val peerKeyBundles = ConcurrentHashMap<String, PeerMeshKeyBundle>()
    private val knownPeers = ConcurrentHashMap<String, MeshPeerSummary>()
    private val lastDigestReplyMs = ConcurrentHashMap<String, Long>()
    private var hasRestoredPersistence = false

    val l2capTransport = BleL2capMeshTransport(
        context = appContext,
        scope = scope,
        linkKeyProvider = { resolveMeshSecretBytes() },
        onSealedPayloadReceived = { _, bytes -> handleRawSerializedPacket(bytes) },
        onPeerConnected = { mac -> sendStoreDigestToL2capPeer(mac) },
        ed25519KeyPairProvider = { localEd25519KeyPair }
    )

    val nanTransport = WifiAwareNanTransport(
        context = appContext,
        onNanMessageReceived = { _, bytes -> handleRawSerializedPacket(bytes) },
        onPeerDiscovered = { _, handle -> sendStoreDigestToNanPeer(handle) },
        scope = scope,
        linkKeyProvider = { resolveMeshSecretBytes() }
    )

    @Volatile
    private var activeGroupId: String? = null

    @Volatile
    private var activeGroupRootKey: ByteArray? = null

    fun setActiveGroupMeshKey(groupId: String?, groupRootKey: ByteArray?) {
        activeGroupId = groupId?.takeIf { it.isNotBlank() }
        activeGroupRootKey = groupRootKey?.takeIf { it.isNotEmpty() }?.copyOf()
        rxRatchetsBySenderEpoch.clear()
    }

    private val _state = MutableStateFlow(OfflineMeshUiState())
    val state: StateFlow<OfflineMeshUiState> = _state.asStateFlow()

    private var statusCollectorJob: Job? = null

    fun currentListeningL2capPsm(): Int = l2capTransport.status.value.listeningPsm

    fun start() {
        // Touch lazy identities early so Ed25519 + X25519 bundles are ready immediately
        localEd25519KeyPair
        localX25519Identity
        localX25519SignedPreKey
        localTxEpoch
        if (!hasRestoredPersistence) {
            hasRestoredPersistence = true
            restorePersistedMeshState()
        }

        val psm = l2capTransport.startServer()
        if (psm > 0) {
            onL2capPsmChanged(psm)
        }
        nanTransport.start()
        _state.update {
            it.copy(
                isActive = true,
                queuedEnvelopeCount = router.storedCount(),
                statusNote = if (psm > 0) "Mesh active · L2CAP PSM $psm" else "Mesh active (LAN/BT/NAN)"
            )
        }
        statusCollectorJob?.cancel()
        statusCollectorJob = scope.launch(Dispatchers.Default) {
            launch {
                l2capTransport.status.collect { l2 ->
                    _state.update { it.copy(l2capStatus = l2) }
                }
            }
            launch {
                nanTransport.status.collect { nan ->
                    _state.update { it.copy(nanStatus = nan) }
                }
            }
            launch {
                while (isActive) {
                    delay(1_000L)
                    val activeTyping = router.activeTypingPeers()
                    if (activeTyping != _state.value.typingPeers) {
                        _state.update { it.copy(typingPeers = activeTyping) }
                    }
                }
            }
        }
    }

    fun stop() {
        statusCollectorJob?.cancel()
        statusCollectorJob = null
        l2capTransport.stop()
        nanTransport.stop()
        onL2capPsmChanged(0)
        _state.update { it.copy(isActive = false, isRecordingVoicePtt = false, statusNote = "Offline Mesh stopped") }
    }

    /**
     * Called when a dedicated offline-mesh BLE L2CAP PSM is discovered (distinct from BluetoothRfcommTransport's control PSM).
     */
    fun onBleL2capPeerDiscovered(macAddress: String, psm: Int) {
        if (!_state.value.isActive || psm <= 0 || macAddress.isBlank()) return
        val localMeshPsm = currentListeningL2capPsm()
        if (localMeshPsm <= 0) return
        l2capTransport.connectToPeerPsm(macAddress, psm)
    }

    /**
     * Triggers epidemic StoreDigest reconciliation when a Bridge LAN/BT peer comes online.
     */
    fun onBridgePeerConnected(peerId: String, peerName: String = "") {
        if (peerId.isBlank() || peerId == localDeviceIdProvider()) return
        registerMeshPeer(peerId, peerName.ifBlank { peerId })
        _state.update { it.copy(lanBridgeActive = true) }
        if (!_state.value.isActive) return
        onSendViaBridgeTransports(buildStoreDigestPacket())
    }

    fun setVoicePttRecordingState(isRecording: Boolean) {
        _state.update {
            it.copy(
                isRecordingVoicePtt = isRecording,
                statusNote = if (isRecording) "Recording E2E PTT voice clip..." else it.statusNote
            )
        }
    }

    fun sendChatMessage(text: String, isVoiceNote: Boolean = false, targetDeviceId: String = "*"): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return sendEncryptedPayload(
            plaintextBytes = clean.toByteArray(Charsets.UTF_8),
            displayText = clean,
            isVoiceNote = isVoiceNote,
            voiceClipBase64 = "",
            targetDeviceId = targetDeviceId
        )
    }

    /**
     * Encrypts and dispatches a compressed 4-bit IMA-ADPCM voice PTT clip across all active mesh radios.
     */
    fun sendVoicePttClip(adpcmBytes: ByteArray, durationMs: Int, targetDeviceId: String = "*"): Boolean {
        if (adpcmBytes.isEmpty()) return false
        val adpcmB64 = Base64.encodeToString(adpcmBytes, Base64.NO_WRAP)
        val payloadString = "$VOICE_PAYLOAD_PREFIX$adpcmB64"
        val secLabel = String.format("%.1fs", (durationMs.coerceAtLeast(100) / 1000.0))
        return sendEncryptedPayload(
            plaintextBytes = payloadString.toByteArray(Charsets.UTF_8),
            displayText = "Voice PTT ($secLabel)",
            isVoiceNote = true,
            voiceClipBase64 = adpcmB64,
            targetDeviceId = targetDeviceId
        )
    }

    private fun sendEncryptedPayload(
        plaintextBytes: ByteArray,
        displayText: String,
        isVoiceNote: Boolean,
        voiceClipBase64: String,
        targetDeviceId: String
    ): Boolean {
        val localId = localDeviceIdProvider()
        val localName = localDeviceNameProvider()
        val envId = UUID.randomUUID().toString().replace("-", "").take(16)
        val createdAtMs = System.currentTimeMillis()
        val edPubB64 = Base64.encodeToString(localEd25519KeyPair.second, Base64.NO_WRAP)
        val x25519IdPubB64 = Base64.encodeToString(localX25519Identity.publicKey, Base64.NO_WRAP)

        val peerBundle = if (targetDeviceId != "*") peerKeyBundles[targetDeviceId] else null
        val useX3dh = peerBundle != null
        val ephemeralPubB64: String
        val idx: Int
        val ciphertext: ByteArray
        val epochUsed: Int

        if (peerBundle != null) {
            val remoteIdB64 = Base64.encodeToString(peerBundle.x25519IdentityPub, Base64.NO_WRAP)
            val remoteSpkB64 = Base64.encodeToString(peerBundle.x25519SignedPreKeyPub, Base64.NO_WRAP)
            val outboundSession = txX3dhSessionsByPeer.compute(targetDeviceId) { _, existing ->
                if (existing != null &&
                    existing.peerIdentityPubBase64 == remoteIdB64 &&
                    existing.peerSignedPreKeyPubBase64 == remoteSpkB64
                ) {
                    existing
                } else {
                    val eph = X3dhProtocol.generateKeyPair()
                    val x3dh = X3dhProtocol.initiatorDeriveSession(
                        localIdentityPriv = localX25519Identity.privateKey,
                        localEphemeralPriv = eph.privateKey,
                        remoteIdentityPub = peerBundle.x25519IdentityPub,
                        remoteSignedPreKeyPub = peerBundle.x25519SignedPreKeyPub
                    )
                    OutboundX3dhSession(
                        ephemeralPubBase64 = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP),
                        peerIdentityPubBase64 = remoteIdB64,
                        peerSignedPreKeyPubBase64 = remoteSpkB64,
                        ratchet = SymmetricChainRatchet(x3dh.sendChainKey)
                    )
                }
            }!!
            val enc = outboundSession.ratchet.encryptMessage(
                plaintext = plaintextBytes,
                associatedData = envId.toByteArray(Charsets.UTF_8)
            )
            idx = enc.first
            ciphertext = enc.second
            ephemeralPubB64 = outboundSession.ephemeralPubBase64
            epochUsed = localTxEpoch
        } else {
            val enc = txBroadcastRatchet.encryptMessage(
                plaintext = plaintextBytes,
                associatedData = envId.toByteArray(Charsets.UTF_8)
            )
            idx = enc.first
            ciphertext = enc.second
            ephemeralPubB64 = ""
            epochUsed = localTxEpoch
        }

        val cipherB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        val signBytes = canonicalEnvelopeSignBytes(
            envelopeId = envId,
            originDeviceId = localId,
            targetDeviceId = targetDeviceId,
            createdAtMs = createdAtMs,
            ratchetEpoch = epochUsed,
            ratchetMessageIndex = idx,
            isVoicePtt = isVoiceNote,
            isX3dhDirect = useX3dh,
            ephemeralX25519PubBase64 = ephemeralPubB64,
            payloadCiphertextBase64 = cipherB64
        )
        val signatureB64 = Base64.encodeToString(
            Ed25519IdentitySigner.sign(localEd25519KeyPair.first, signBytes),
            Base64.NO_WRAP
        )

        val stored = MeshStoredEnvelope(
            envelopeId = envId,
            originDeviceId = localId,
            originDeviceName = localName,
            targetDeviceId = targetDeviceId,
            hopsRemaining = OfflineMeshRouter.MAX_HOPS,
            createdAtMs = createdAtMs,
            ratchetMessageIndex = idx,
            payloadCiphertextBase64 = cipherB64,
            isVoicePtt = isVoiceNote,
            senderPubKeyBase64 = edPubB64,
            senderX25519PubBase64 = x25519IdPubB64,
            ephemeralX25519PubBase64 = ephemeralPubB64,
            signatureBase64 = signatureB64,
            ratchetEpoch = epochUsed,
            isX3dhDirect = useX3dh
        )
        router.ingestEnvelopeDetailed(stored)

        val packet = stored.toControlPacket()
        val deliveredCount = dispatchPacketAcrossRadios(packet)
        val delivery = if (deliveredCount > 0) MeshDeliveryStatus.DELIVERED else MeshDeliveryStatus.STORED_LOCAL

        val msg = MeshChatMessage(
            id = envId,
            senderDeviceId = localId,
            senderName = localName,
            text = displayText,
            isFromLocal = true,
            targetDeviceId = targetDeviceId,
            isEncryptedE2e = true,
            isVoiceNote = isVoiceNote,
            voiceClipBase64 = voiceClipBase64,
            hopsUsed = 0,
            deliveryStatus = delivery,
            timestampMs = createdAtMs
        )
        _state.update { current ->
            current.copy(
                messages = (current.messages + msg).takeLast(120),
                queuedEnvelopeCount = router.storedCount(),
                isRecordingVoicePtt = false,
                statusNote = if (deliveredCount > 0) "Sent E2E over $deliveredCount radio(s)" else "Queued for offline relay"
            )
        }
        persistMeshStateAsync()
        return deliveredCount > 0
    }

    fun sendTypingPulse(isTyping: Boolean) {
        val pkt = ControlPacket.TypingIndicatorPacket(
            senderDeviceId = localDeviceIdProvider(),
            senderName = localDeviceNameProvider(),
            isTyping = isTyping
        )
        dispatchPacketAcrossRadios(pkt)
    }

    fun onIncomingMeshEnvelope(packet: ControlPacket.MeshEnvelopePacket) {
        val localId = localDeviceIdProvider()
        if (packet.originDeviceId == localId) return

        // Verify Ed25519 authenticity before accepting or relaying (prevents forged/spoofed floods).
        if (!verifyEnvelopeSignature(packet)) {
            return
        }

        val stored = MeshStoredEnvelope(
            envelopeId = packet.envelopeId,
            originDeviceId = packet.originDeviceId,
            originDeviceName = packet.originDeviceName.ifBlank { packet.originDeviceId },
            targetDeviceId = packet.targetDeviceId,
            hopsRemaining = packet.hopsRemaining,
            createdAtMs = packet.createdAtMs,
            ratchetMessageIndex = packet.ratchetMessageIndex,
            payloadCiphertextBase64 = packet.payloadCiphertextBase64,
            isVoicePtt = packet.isVoicePtt,
            contentDigestSha256 = packet.contentDigestSha256,
            senderPubKeyBase64 = packet.senderPubKeyBase64,
            senderX25519PubBase64 = packet.senderX25519PubBase64,
            ephemeralX25519PubBase64 = packet.ephemeralX25519PubBase64,
            signatureBase64 = packet.signatureBase64,
            ratchetEpoch = packet.ratchetEpoch,
            isX3dhDirect = packet.isX3dhDirect
        )
        val ingest = router.ingestEnvelopeDetailed(stored)
        if (!ingest.accepted) return

        registerMeshPeer(packet.originDeviceId, packet.originDeviceName.ifBlank { packet.originDeviceId })

        val isAddressedToUs = packet.targetDeviceId == "*" || packet.targetDeviceId == localId
        if (isAddressedToUs) {
            val plaintext = decryptEnvelopePayload(packet)
            if (plaintext != null) {
                val decodedString = plaintext.toString(Charsets.UTF_8)
                val isVoicePayload = packet.isVoicePtt && decodedString.startsWith(VOICE_PAYLOAD_PREFIX)
                val voiceB64 = if (isVoicePayload) decodedString.removePrefix(VOICE_PAYLOAD_PREFIX) else ""
                val displayText = if (isVoicePayload) {
                    val adpcmBytes = runCatching { Base64.decode(voiceB64, Base64.DEFAULT) }.getOrNull()
                    if (adpcmBytes != null && adpcmBytes.isNotEmpty()) {
                        onIncomingVoiceClipReady?.invoke(adpcmBytes)
                        val durMs = ImaAdpcmCodec.estimateDurationMs(adpcmBytes.size)
                        "Voice PTT (${String.format("%.1fs", durMs.coerceAtLeast(100) / 1000.0)})"
                    } else {
                        "Voice PTT Clip"
                    }
                } else {
                    decodedString
                }

                val hopsUsed = (OfflineMeshRouter.MAX_HOPS - packet.hopsRemaining).coerceAtLeast(0)
                val msg = MeshChatMessage(
                    id = packet.envelopeId,
                    senderDeviceId = packet.originDeviceId,
                    senderName = packet.originDeviceName.ifBlank { "Mesh Peer" },
                    text = displayText,
                    isFromLocal = false,
                    targetDeviceId = packet.targetDeviceId,
                    isEncryptedE2e = true,
                    isVoiceNote = packet.isVoicePtt,
                    voiceClipBase64 = voiceB64,
                    hopsUsed = hopsUsed,
                    deliveryStatus = MeshDeliveryStatus.DELIVERED,
                    timestampMs = packet.createdAtMs
                )
                _state.update { current ->
                    current.copy(
                        messages = (current.messages + msg).distinctBy { it.id }.takeLast(120),
                        queuedEnvelopeCount = router.storedCount()
                    )
                }
            }
        } else {
            _state.update { it.copy(queuedEnvelopeCount = router.storedCount()) }
        }
        persistMeshStateAsync()

        // Epidemic store-and-forward relay to any additional peers if hops remain (final-hop already handled above!)
        val relayCopy = ingest.relayCopy
        if (relayCopy != null && relayCopy.hopsRemaining > 0) {
            dispatchPacketAcrossRadios(relayCopy.toControlPacket())
        }
    }

    fun onIncomingStoreDigest(packet: ControlPacket.MeshStoreDigestPacket) {
        val localId = localDeviceIdProvider()
        if (packet.senderDeviceId.isBlank() || packet.senderDeviceId == localId) return

        // Verify and cache peer's Ed25519 + X25519 Signed PreKey bundle for X3DH direct sessions
        if (packet.senderEd25519PubBase64.isNotBlank() &&
            packet.senderX25519PubBase64.isNotBlank() &&
            packet.senderSignedPreKeyPubBase64.isNotBlank() &&
            packet.preKeySignatureBase64.isNotBlank()
        ) {
            runCatching {
                val edPub = Base64.decode(packet.senderEd25519PubBase64, Base64.DEFAULT)
                val xIdPub = Base64.decode(packet.senderX25519PubBase64, Base64.DEFAULT)
                val spkPub = Base64.decode(packet.senderSignedPreKeyPubBase64, Base64.DEFAULT)
                val sig = Base64.decode(packet.preKeySignatureBase64, Base64.DEFAULT)
                val valid = Ed25519IdentitySigner.verify(
                    publicKey = edPub,
                    signature = sig,
                    data = preKeySignData(packet.senderDeviceId, xIdPub, spkPub)
                )
                if (valid) {
                    peerKeyBundles[packet.senderDeviceId] = PeerMeshKeyBundle(
                        deviceId = packet.senderDeviceId,
                        ed25519Pub = edPub,
                        x25519IdentityPub = xIdPub,
                        x25519SignedPreKeyPub = spkPub
                    )
                    registerMeshPeer(
                        deviceId = packet.senderDeviceId,
                        displayName = packet.senderDeviceName.ifBlank { packet.senderDeviceId },
                        hasVerifiedX3dhKeys = true
                    )
                    _state.update { it.copy(verifiedPeerKeysCount = peerKeyBundles.size) }
                }
            }
        } else {
            registerMeshPeer(
                deviceId = packet.senderDeviceId,
                displayName = packet.senderDeviceName.ifBlank { packet.senderDeviceId }
            )
        }

        val remoteKnown = packet.knownEnvelopeIds.toSet()
        val missingForRemote = router.computeEnvelopesMissingFromPeer(remoteKnown)
        missingForRemote.forEach { env ->
            dispatchPacketAcrossRadios(env.toControlPacket())
        }

        // If peer knows envelopes we don't have, reply with our StoreDigest (rate-limited to once per 3s per peer)
        val localKnown = router.currentStoreDigestIds()
        val now = System.currentTimeMillis()
        val lastReply = lastDigestReplyMs[packet.senderDeviceId] ?: 0L
        if ((remoteKnown - localKnown).isNotEmpty() && now - lastReply >= DIGEST_REPLY_COOLDOWN_MS) {
            lastDigestReplyMs[packet.senderDeviceId] = now
            dispatchPacketAcrossRadios(buildStoreDigestPacket())
        }
    }

    fun onIncomingTypingIndicator(packet: ControlPacket.TypingIndicatorPacket) {
        if (packet.senderDeviceId == localDeviceIdProvider()) return
        registerMeshPeer(packet.senderDeviceId, packet.senderName.ifBlank { packet.senderDeviceId })
        val updated = router.updateTyping(
            deviceId = packet.senderDeviceId,
            displayName = packet.senderName,
            isTyping = packet.isTyping
        )
        _state.update { it.copy(typingPeers = updated) }
    }

    fun playStoredVoiceClip(voiceClipBase64: String) {
        if (voiceClipBase64.isBlank()) return
        val bytes = runCatching { Base64.decode(voiceClipBase64, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isNotEmpty()) {
            onIncomingVoiceClipReady?.invoke(bytes)
        }
    }

    private fun handleRawSerializedPacket(bytes: ByteArray) {
        val raw = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull() ?: return
        when (val pkt = PacketCodec.decodePacket(raw)) {
            is ControlPacket.MeshEnvelopePacket -> onIncomingMeshEnvelope(pkt)
            is ControlPacket.MeshStoreDigestPacket -> onIncomingStoreDigest(pkt)
            is ControlPacket.TypingIndicatorPacket -> onIncomingTypingIndicator(pkt)
            else -> Unit
        }
    }

    private fun buildStoreDigestPacket(): ControlPacket.MeshStoreDigestPacket =
        ControlPacket.MeshStoreDigestPacket(
            senderDeviceId = localDeviceIdProvider(),
            senderDeviceName = localDeviceNameProvider(),
            knownEnvelopeIds = router.currentStoreDigestIds().toList().takeLast(MAX_DIGEST_IDS),
            senderEd25519PubBase64 = Base64.encodeToString(localEd25519KeyPair.second, Base64.NO_WRAP),
            senderX25519PubBase64 = Base64.encodeToString(localX25519Identity.publicKey, Base64.NO_WRAP),
            senderSignedPreKeyPubBase64 = Base64.encodeToString(localX25519SignedPreKey.publicKey, Base64.NO_WRAP),
            preKeySignatureBase64 = Base64.encodeToString(localPreKeySignature, Base64.NO_WRAP)
        )

    private fun sendStoreDigestToL2capPeer(peerMac: String) {
        val wire = PacketCodec.encodePacket(buildStoreDigestPacket()).toByteArray(Charsets.UTF_8)
        l2capTransport.sendPlaintextToPeer(peerMac, wire)
    }

    private fun sendStoreDigestToNanPeer(peerHandle: PeerHandle) {
        val wire = PacketCodec.encodePacket(buildStoreDigestPacket()).toByteArray(Charsets.UTF_8)
        nanTransport.sendControlPayloadToPeer(peerHandle, wire)
    }

    private fun dispatchPacketAcrossRadios(packet: ControlPacket): Int {
        var transportsSent = 0
        if (onSendViaBridgeTransports(packet)) transportsSent++
        val wireBytes = PacketCodec.encodePacket(packet).toByteArray(Charsets.UTF_8)
        if (l2capTransport.broadcastPlaintext(wireBytes) > 0) transportsSent++
        if (nanTransport.broadcastControlPayload(wireBytes) > 0) transportsSent++
        return transportsSent
    }

    private fun verifyEnvelopeSignature(packet: ControlPacket.MeshEnvelopePacket): Boolean {
        if (packet.senderPubKeyBase64.isBlank() || packet.signatureBase64.isBlank()) return false
        return runCatching {
            val pub = Base64.decode(packet.senderPubKeyBase64, Base64.DEFAULT)
            val sig = Base64.decode(packet.signatureBase64, Base64.DEFAULT)
            val signBytes = canonicalEnvelopeSignBytes(
                envelopeId = packet.envelopeId,
                originDeviceId = packet.originDeviceId,
                targetDeviceId = packet.targetDeviceId,
                createdAtMs = packet.createdAtMs,
                ratchetEpoch = packet.ratchetEpoch,
                ratchetMessageIndex = packet.ratchetMessageIndex,
                isVoicePtt = packet.isVoicePtt,
                isX3dhDirect = packet.isX3dhDirect,
                ephemeralX25519PubBase64 = packet.ephemeralX25519PubBase64,
                payloadCiphertextBase64 = packet.payloadCiphertextBase64
            )
            Ed25519IdentitySigner.verify(pub, sig, signBytes)
        }.getOrDefault(false)
    }

    private fun decryptEnvelopePayload(packet: ControlPacket.MeshEnvelopePacket): ByteArray? = runCatching {
        val ct = Base64.decode(packet.payloadCiphertextBase64, Base64.DEFAULT)
        val aad = packet.envelopeId.toByteArray(Charsets.UTF_8)
        if (packet.isX3dhDirect &&
            packet.senderX25519PubBase64.isNotBlank() &&
            packet.ephemeralX25519PubBase64.isNotBlank()
        ) {
            val cacheKey = "${packet.originDeviceId}|${packet.senderX25519PubBase64}|${packet.ephemeralX25519PubBase64}"
            val ratchet = rxX3dhRatchetsByPeerEph.getOrPut(cacheKey) {
                val remoteIdPub = Base64.decode(packet.senderX25519PubBase64, Base64.DEFAULT)
                val remoteEphPub = Base64.decode(packet.ephemeralX25519PubBase64, Base64.DEFAULT)
                val session = X3dhProtocol.responderDeriveSession(
                    localIdentityPriv = localX25519Identity.privateKey,
                    localSignedPreKeyPriv = localX25519SignedPreKey.privateKey,
                    remoteIdentityPub = remoteIdPub,
                    remoteEphemeralPub = remoteEphPub
                )
                SymmetricChainRatchet(session.recvChainKey)
            }
            return@runCatching ratchet.decryptMessage(
                index = packet.ratchetMessageIndex,
                ciphertext = ct,
                associatedData = aad
            )
        }

        val senderEdPub = Base64.decode(packet.senderPubKeyBase64, Base64.DEFAULT)
        val ratchetKey = "${packet.originDeviceId}|${packet.ratchetEpoch}"
        val rxRatchet = rxRatchetsBySenderEpoch.computeIfAbsent(ratchetKey) {
            deriveBroadcastChainRatchet(
                originDeviceId = packet.originDeviceId,
                epoch = packet.ratchetEpoch,
                senderEd25519Pub = senderEdPub
            )
        }
        rxRatchet.decryptMessage(
            index = packet.ratchetMessageIndex,
            ciphertext = ct,
            associatedData = aad
        )
    }.getOrNull()

    private fun deriveBroadcastChainRatchet(
        originDeviceId: String,
        epoch: Int,
        senderEd25519Pub: ByteArray
    ): SymmetricChainRatchet {
        val chainKey = BlindTagGenerator.hkdfSha256(
            ikm = resolveMeshSecretBytes(),
            salt = "bridge-mesh-sender-v2|$originDeviceId|$epoch".toByteArray(Charsets.UTF_8),
            info = senderEd25519Pub,
            length = 32
        )
        return SymmetricChainRatchet(chainKey)
    }

    private fun resolveMeshSecretBytes(): ByteArray {
        val provided = runCatching { sharedMeshSecretProvider() }.getOrNull()
        if (provided != null && provided.size >= 16) return provided
        val groupId = activeGroupId
        val groupRootKey = activeGroupRootKey
        if (!groupId.isNullOrBlank() && groupRootKey != null && groupRootKey.isNotEmpty()) {
            return deriveGroupMeshChannelKey(groupRootKey, groupId)
        }
        return PUBLIC_OFFLINE_MESH_CHANNEL_KEY
    }

    private fun loadOrCreateEd25519Identity(): Pair<ByteArray, ByteArray> {
        val privB64 = prefs.getString(KEY_ED25519_PRIV, null)
        val pubB64 = prefs.getString(KEY_ED25519_PUB, null)
        if (!privB64.isNullOrBlank() && !pubB64.isNullOrBlank()) {
            val priv = runCatching { Base64.decode(privB64, Base64.DEFAULT) }.getOrNull()
            val pub = runCatching { Base64.decode(pubB64, Base64.DEFAULT) }.getOrNull()
            if (priv != null && pub != null && priv.size == 32 && pub.size == 32) {
                return priv to pub
            }
        }
        val kp = Ed25519IdentitySigner.generateKeyPair()
        prefs.edit()
            .putString(KEY_ED25519_PRIV, Base64.encodeToString(kp.first, Base64.NO_WRAP))
            .putString(KEY_ED25519_PUB, Base64.encodeToString(kp.second, Base64.NO_WRAP))
            .apply()
        return kp
    }

    private fun loadOrCreateX25519Key(privPrefKey: String, pubPrefKey: String): X25519KeyPair {
        val privB64 = prefs.getString(privPrefKey, null)
        val pubB64 = prefs.getString(pubPrefKey, null)
        if (!privB64.isNullOrBlank() && !pubB64.isNullOrBlank()) {
            val priv = runCatching { Base64.decode(privB64, Base64.DEFAULT) }.getOrNull()
            val pub = runCatching { Base64.decode(pubB64, Base64.DEFAULT) }.getOrNull()
            if (priv != null && pub != null && priv.size == 32 && pub.size == 32) {
                return X25519KeyPair(priv, pub)
            }
        }
        val kp = X3dhProtocol.generateKeyPair()
        prefs.edit()
            .putString(privPrefKey, Base64.encodeToString(kp.privateKey, Base64.NO_WRAP))
            .putString(pubPrefKey, Base64.encodeToString(kp.publicKey, Base64.NO_WRAP))
            .apply()
        return kp
    }

    private fun MeshStoredEnvelope.toControlPacket(): ControlPacket.MeshEnvelopePacket =
        ControlPacket.MeshEnvelopePacket(
            envelopeId = envelopeId,
            originDeviceId = originDeviceId,
            originDeviceName = originDeviceName,
            targetDeviceId = targetDeviceId,
            hopsRemaining = hopsRemaining,
            createdAtMs = createdAtMs,
            ratchetMessageIndex = ratchetMessageIndex,
            payloadCiphertextBase64 = payloadCiphertextBase64,
            senderPubKeyBase64 = senderPubKeyBase64,
            isVoicePtt = isVoicePtt,
            contentDigestSha256 = contentDigestSha256,
            senderX25519PubBase64 = senderX25519PubBase64,
            ephemeralX25519PubBase64 = ephemeralX25519PubBase64,
            signatureBase64 = signatureBase64,
            ratchetEpoch = ratchetEpoch,
            isX3dhDirect = isX3dhDirect
        )

    private fun registerMeshPeer(
        deviceId: String,
        displayName: String,
        hasVerifiedX3dhKeys: Boolean = false
    ) {
        if (deviceId.isBlank() || deviceId == localDeviceIdProvider()) return
        val existing = knownPeers[deviceId]
        val resolvedName = displayName.takeIf { it.isNotBlank() && it != deviceId }
            ?: existing?.displayName
            ?: deviceId
        knownPeers[deviceId] = MeshPeerSummary(
            deviceId = deviceId,
            displayName = resolvedName,
            hasVerifiedX3dhKeys = hasVerifiedX3dhKeys || existing?.hasVerifiedX3dhKeys == true || peerKeyBundles.containsKey(deviceId),
            lastSeenMs = System.currentTimeMillis()
        )
        val sorted = knownPeers.values.sortedByDescending { it.lastSeenMs }
        _state.update { it.copy(peers = sorted) }
    }

    private fun persistMeshStateAsync() {
        val envelopesSnapshot = router.exportStoredEnvelopes(MAX_PERSISTED_ENVELOPES)
        val messagesSnapshot = _state.value.messages.takeLast(MAX_PERSISTED_MESSAGES)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val envArr = JSONArray()
                envelopesSnapshot.forEach { env ->
                    envArr.put(
                        JSONObject().apply {
                            put("id", env.envelopeId)
                            put("originId", env.originDeviceId)
                            put("originName", env.originDeviceName)
                            put("targetId", env.targetDeviceId)
                            put("hops", env.hopsRemaining)
                            put("ts", env.createdAtMs)
                            put("idx", env.ratchetMessageIndex)
                            put("ct", env.payloadCiphertextBase64)
                            put("voice", env.isVoicePtt)
                            put("digest", env.contentDigestSha256)
                            put("edPub", env.senderPubKeyBase64)
                            put("xPub", env.senderX25519PubBase64)
                            put("ephPub", env.ephemeralX25519PubBase64)
                            put("sig", env.signatureBase64)
                            put("epoch", env.ratchetEpoch)
                            put("x3dh", env.isX3dhDirect)
                        }
                    )
                }
                val msgArr = JSONArray()
                messagesSnapshot.forEach { m ->
                    msgArr.put(
                        JSONObject().apply {
                            put("id", m.id)
                            put("senderId", m.senderDeviceId)
                            put("senderName", m.senderName)
                            put("text", m.text)
                            put("local", m.isFromLocal)
                            put("targetId", m.targetDeviceId)
                            put("e2e", m.isEncryptedE2e)
                            put("voice", m.isVoiceNote)
                            put("voiceB64", m.voiceClipBase64)
                            put("hops", m.hopsUsed)
                            put("status", m.deliveryStatus.name)
                            put("ts", m.timestampMs)
                        }
                    )
                }
                prefs.edit()
                    .putString(KEY_STORED_ENVELOPES_JSON, envArr.toString())
                    .putString(KEY_CHAT_HISTORY_JSON, msgArr.toString())
                    .apply()
            }
        }
    }

    private fun restorePersistedMeshState() {
        runCatching {
            val envRaw = prefs.getString(KEY_STORED_ENVELOPES_JSON, null)
            if (!envRaw.isNullOrBlank()) {
                val arr = JSONArray(envRaw)
                val restored = ArrayList<MeshStoredEnvelope>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    restored += MeshStoredEnvelope(
                        envelopeId = o.optString("id"),
                        originDeviceId = o.optString("originId"),
                        originDeviceName = o.optString("originName"),
                        targetDeviceId = o.optString("targetId", "*"),
                        hopsRemaining = o.optInt("hops", 1),
                        createdAtMs = o.optLong("ts", 0L),
                        ratchetMessageIndex = o.optInt("idx", 0),
                        payloadCiphertextBase64 = o.optString("ct"),
                        isVoicePtt = o.optBoolean("voice", false),
                        contentDigestSha256 = o.optString("digest"),
                        senderPubKeyBase64 = o.optString("edPub"),
                        senderX25519PubBase64 = o.optString("xPub"),
                        ephemeralX25519PubBase64 = o.optString("ephPub"),
                        signatureBase64 = o.optString("sig"),
                        ratchetEpoch = o.optInt("epoch", 0),
                        isX3dhDirect = o.optBoolean("x3dh", false)
                    )
                }
                router.restoreStoredEnvelopes(restored)
            }

            val msgRaw = prefs.getString(KEY_CHAT_HISTORY_JSON, null)
            if (!msgRaw.isNullOrBlank()) {
                val arr = JSONArray(msgRaw)
                val restoredMessages = ArrayList<MeshChatMessage>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val status = runCatching {
                        MeshDeliveryStatus.valueOf(o.optString("status", MeshDeliveryStatus.DELIVERED.name))
                    }.getOrDefault(MeshDeliveryStatus.DELIVERED)
                    val msg = MeshChatMessage(
                        id = o.optString("id"),
                        senderDeviceId = o.optString("senderId"),
                        senderName = o.optString("senderName"),
                        text = o.optString("text"),
                        isFromLocal = o.optBoolean("local", false),
                        targetDeviceId = o.optString("targetId", "*"),
                        isEncryptedE2e = o.optBoolean("e2e", true),
                        isVoiceNote = o.optBoolean("voice", false),
                        voiceClipBase64 = o.optString("voiceB64"),
                        hopsUsed = o.optInt("hops", 0),
                        deliveryStatus = status,
                        timestampMs = o.optLong("ts", 0L)
                    )
                    if (msg.id.isNotBlank()) {
                        restoredMessages += msg
                        if (!msg.isFromLocal) {
                            registerMeshPeer(msg.senderDeviceId, msg.senderName)
                        }
                    }
                }
                if (restoredMessages.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            messages = restoredMessages.takeLast(120),
                            queuedEnvelopeCount = router.storedCount()
                        )
                    }
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "bridge_mesh_identity_v1"
        private const val KEY_ED25519_PRIV = "ed25519_priv"
        private const val KEY_ED25519_PUB = "ed25519_pub"
        private const val KEY_X25519_ID_PRIV = "x25519_id_priv"
        private const val KEY_X25519_ID_PUB = "x25519_id_pub"
        private const val KEY_X25519_SPK_PRIV = "x25519_spk_priv"
        private const val KEY_X25519_SPK_PUB = "x25519_spk_pub"
        private const val KEY_TX_EPOCH = "tx_ratchet_epoch"
        val PUBLIC_OFFLINE_MESH_CHANNEL_KEY: ByteArray =
            "bridge-offline-mesh-public-broadcast-v2".toByteArray(Charsets.UTF_8)
        private val GROUP_MESH_HKDF_INFO: ByteArray =
            "bridge-group-mesh-v1".toByteArray(Charsets.UTF_8)

        fun deriveGroupMeshChannelKey(groupRootKey: ByteArray, groupId: String): ByteArray =
            BlindTagGenerator.hkdfSha256(
                ikm = groupRootKey,
                salt = groupId.toByteArray(Charsets.UTF_8),
                info = GROUP_MESH_HKDF_INFO,
                length = 32
            )
        private const val KEY_STORED_ENVELOPES_JSON = "stored_envelopes_v1"
        private const val KEY_CHAT_HISTORY_JSON = "chat_history_v1"
        private const val VOICE_PAYLOAD_PREFIX = "VOICE_ADPCM1:"
        private const val MAX_DIGEST_IDS = 128
        private const val MAX_PERSISTED_ENVELOPES = 64
        private const val MAX_PERSISTED_MESSAGES = 80
        private const val DIGEST_REPLY_COOLDOWN_MS = 3_000L

        fun preKeySignData(deviceId: String, x25519IdPub: ByteArray, x25519SpkPub: ByteArray): ByteArray {
            val idBytes = "bridge-mesh-spk-v1|$deviceId|".toByteArray(Charsets.UTF_8)
            val out = ByteArray(idBytes.size + x25519IdPub.size + x25519SpkPub.size)
            System.arraycopy(idBytes, 0, out, 0, idBytes.size)
            System.arraycopy(x25519IdPub, 0, out, idBytes.size, x25519IdPub.size)
            System.arraycopy(x25519SpkPub, 0, out, idBytes.size + x25519IdPub.size, x25519SpkPub.size)
            return out
        }

        fun canonicalEnvelopeSignBytes(
            envelopeId: String,
            originDeviceId: String,
            targetDeviceId: String,
            createdAtMs: Long,
            ratchetEpoch: Int,
            ratchetMessageIndex: Int,
            isVoicePtt: Boolean,
            isX3dhDirect: Boolean,
            ephemeralX25519PubBase64: String,
            payloadCiphertextBase64: String
        ): ByteArray = listOf(
            "bridge-mesh-env-v2",
            envelopeId,
            originDeviceId,
            targetDeviceId,
            createdAtMs.toString(),
            ratchetEpoch.toString(),
            ratchetMessageIndex.toString(),
            isVoicePtt.toString(),
            isX3dhDirect.toString(),
            ephemeralX25519PubBase64,
            payloadCiphertextBase64
        ).joinToString("|").toByteArray(Charsets.UTF_8)
    }
}
