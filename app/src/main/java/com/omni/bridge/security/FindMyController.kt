package com.omni.bridge.security

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import com.omni.bridge.ControlPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TrustTier {
    OWNER_TRUSTED,
    GROUP_TRUSTED,
    UNTRUSTED
}

enum class LocationConsentChoice(val label: String) {
    ALLOW_ONCE("Allow Once"),
    SHARE_15M("Share 15m"),
    DENY("Deny")
}

enum class BatteryBuddyAlert {
    NONE,
    LOW_BATTERY_UNDER_15,
    CHARGE_LIMIT_80,
    FULLY_CHARGED_100
}

@Serializable
data class LocationRequestPacket(
    val requestId: String = "loc-${UUID.randomUUID().toString().take(12)}",
    val requesterDeviceId: String,
    val requesterDeviceName: String = "",
    val trustTier: TrustTier = TrustTier.UNTRUSTED,
    val reason: String = "",
    val requestedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class LocationSharePacket(
    val requestId: String,
    val responderDeviceId: String,
    val targetDeviceId: String,
    val consentChoice: LocationConsentChoice,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float = 0f,
    val sharedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = sharedAtMs
)

@Serializable
data class LostModeSightingPayload(
    val lostDeviceId: String,
    val sightingDeviceId: String,
    val sightingDeviceName: String = "",
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float = 0f,
    val rssi: Int = 0,
    val observedAtMs: Long = System.currentTimeMillis()
)

/**
 * Controls Find-My privacy-preserving Lost-Mode X3DH sighting envelopes, opt-in location
 * consent (`"Allow Once"` / `"Share 15m"`), `OWNER_TRUSTED` Find My Ring + Torch Flash,
 * and Ecosystem Continuity helpers (Follow-Me Notifications & Battery Buddy).
 */
class FindMyController(
    private val context: Context,
    private val localDeviceIdProvider: () -> String = { "" },
    private val localDeviceNameProvider: () -> String = { Build.MODEL.orEmpty() }
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val pendingLocationRequests = ConcurrentHashMap<String, LocationRequestPacket>()
    private val activeTimedLocationShares = ConcurrentHashMap<String, Long>()

    private val _pendingLocationRequest = MutableStateFlow<LocationRequestPacket?>(null)
    val pendingLocationRequest: StateFlow<LocationRequestPacket?> = _pendingLocationRequest.asStateFlow()

    private val _isRinging = MutableStateFlow(false)
    val isRinging: StateFlow<Boolean> = _isRinging.asStateFlow()

    private val ringLock = Any()
    private var activeRingtone: Ringtone? = null
    private var activeMediaPlayer: MediaPlayer? = null
    private var ringAndTorchJob: Job? = null

    /**
     * Builds an E2E-encrypted Lost-Mode sighting [ControlPacket.MeshEnvelopePacket] using
     * [X3dhProtocol] + [SymmetricChainRatchet] with a hard maximum of 7 mesh hops.
     */
    fun buildLostModeSightingEnvelope(
        sighting: LostModeSightingPayload,
        ownerDeviceId: String,
        ownerIdentityPub: ByteArray,
        ownerSignedPreKeyPub: ByteArray,
        localX25519Identity: X25519KeyPair,
        localEd25519KeyPair: Pair<ByteArray, ByteArray>? = null,
        hopsRemaining: Int = MAX_LOST_MODE_HOPS
    ): ControlPacket.MeshEnvelopePacket {
        val boundedHops = hopsRemaining.coerceIn(1, MAX_LOST_MODE_HOPS)
        val envelopeId = "lost-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val createdAtMs = System.currentTimeMillis()

        val eph = X3dhProtocol.generateKeyPair()
        val x3dh = X3dhProtocol.initiatorDeriveSession(
            localIdentityPriv = localX25519Identity.privateKey,
            localEphemeralPriv = eph.privateKey,
            remoteIdentityPub = ownerIdentityPub,
            remoteSignedPreKeyPub = ownerSignedPreKeyPub
        )
        val ratchet = SymmetricChainRatchet(x3dh.sendChainKey)
        val plaintext = json.encodeToString(sighting).toByteArray(Charsets.UTF_8)
        val (msgIdx, ciphertext) = ratchet.encryptMessage(
            plaintext = plaintext,
            associatedData = envelopeId.toByteArray(Charsets.UTF_8)
        )

        val cipherB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        val ephPubB64 = Base64.encodeToString(eph.publicKey, Base64.NO_WRAP)
        val senderX25519PubB64 = Base64.encodeToString(localX25519Identity.publicKey, Base64.NO_WRAP)
        val senderEdPubB64 = localEd25519KeyPair?.let {
            Base64.encodeToString(it.second, Base64.NO_WRAP)
        }.orEmpty()
        val signatureB64 = localEd25519KeyPair?.let { (priv, _) ->
            val signBytes = canonicalSightingSignBytes(
                envelopeId = envelopeId,
                originDeviceId = sighting.sightingDeviceId,
                targetDeviceId = ownerDeviceId,
                createdAtMs = createdAtMs,
                ratchetMessageIndex = msgIdx,
                ephemeralX25519PubBase64 = ephPubB64,
                payloadCiphertextBase64 = cipherB64
            )
            Base64.encodeToString(Ed25519IdentitySigner.sign(priv, signBytes), Base64.NO_WRAP)
        }.orEmpty()

        return ControlPacket.MeshEnvelopePacket(
            envelopeId = envelopeId,
            originDeviceId = sighting.sightingDeviceId,
            originDeviceName = sighting.sightingDeviceName,
            targetDeviceId = ownerDeviceId,
            hopsRemaining = boundedHops,
            createdAtMs = createdAtMs,
            ratchetMessageIndex = msgIdx,
            payloadCiphertextBase64 = cipherB64,
            senderPubKeyBase64 = senderEdPubB64,
            senderX25519PubBase64 = senderX25519PubB64,
            ephemeralX25519PubBase64 = ephPubB64,
            signatureBase64 = signatureB64,
            ratchetEpoch = 0,
            isX3dhDirect = true
        )
    }

    /**
     * Decrypts a Lost-Mode X3DH sighting [ControlPacket.MeshEnvelopePacket] on the owner's device.
     */
    fun decryptLostModeSightingEnvelope(
        packet: ControlPacket.MeshEnvelopePacket,
        ownerIdentityPriv: ByteArray,
        ownerSignedPreKeyPriv: ByteArray
    ): LostModeSightingPayload? = runCatching {
        if (!packet.isX3dhDirect ||
            packet.senderX25519PubBase64.isBlank() ||
            packet.ephemeralX25519PubBase64.isBlank()
        ) {
            return null
        }
        val remoteIdPub = Base64.decode(packet.senderX25519PubBase64, Base64.DEFAULT)
        val remoteEphPub = Base64.decode(packet.ephemeralX25519PubBase64, Base64.DEFAULT)
        val ct = Base64.decode(packet.payloadCiphertextBase64, Base64.DEFAULT)
        val session = X3dhProtocol.responderDeriveSession(
            localIdentityPriv = ownerIdentityPriv,
            localSignedPreKeyPriv = ownerSignedPreKeyPriv,
            remoteIdentityPub = remoteIdPub,
            remoteEphemeralPub = remoteEphPub
        )
        val ratchet = SymmetricChainRatchet(session.recvChainKey)
        val plaintext = ratchet.decryptMessage(
            index = packet.ratchetMessageIndex,
            ciphertext = ct,
            associatedData = packet.envelopeId.toByteArray(Charsets.UTF_8)
        ) ?: return null
        json.decodeFromString<LostModeSightingPayload>(String(plaintext, Charsets.UTF_8))
    }.getOrNull()

    /**
     * Records an incoming opt-in [LocationRequestPacket] so the user can choose
     * `"Allow Once"`, `"Share 15m"`, or `"Deny"`.
     */
    fun onIncomingLocationRequest(request: LocationRequestPacket) {
        pendingLocationRequests[request.requestId] = request
        _pendingLocationRequest.value = request
    }

    /**
     * Evaluates user consent for a pending [LocationRequestPacket].
     * - `"Allow Once"`: emits a single-use [LocationSharePacket] without persisting timed consent.
     * - `"Share 15m"`: grants a 15-minute consent window for [LocationRequestPacket.requesterDeviceId]
     *   and emits a [LocationSharePacket] valid for 15 minutes.
     * - `"Deny"`: clears pending request and revokes any active share for the requester.
     */
    fun respondToLocationRequest(
        requestId: String,
        choice: LocationConsentChoice,
        latitude: Double? = null,
        longitude: Double? = null,
        accuracyMeters: Float = 0f,
        nowMs: Long = System.currentTimeMillis()
    ): LocationSharePacket? {
        val request = pendingLocationRequests.remove(requestId)
        if (_pendingLocationRequest.value?.requestId == requestId) {
            _pendingLocationRequest.value = pendingLocationRequests.values.maxByOrNull { it.requestedAtMs }
        }
        if (request == null) return null

        return when (choice) {
            LocationConsentChoice.DENY -> {
                activeTimedLocationShares.remove(request.requesterDeviceId)
                null
            }
            LocationConsentChoice.ALLOW_ONCE -> {
                if (latitude == null || longitude == null) return null
                activeTimedLocationShares.remove(request.requesterDeviceId)
                LocationSharePacket(
                    requestId = request.requestId,
                    responderDeviceId = localDeviceIdProvider(),
                    targetDeviceId = request.requesterDeviceId,
                    consentChoice = LocationConsentChoice.ALLOW_ONCE,
                    latitude = latitude,
                    longitude = longitude,
                    accuracyMeters = accuracyMeters,
                    sharedAtMs = nowMs,
                    expiresAtMs = nowMs
                )
            }
            LocationConsentChoice.SHARE_15M -> {
                if (latitude == null || longitude == null) return null
                val expiresAt = nowMs + SHARE_15M_DURATION_MS
                activeTimedLocationShares[request.requesterDeviceId] = expiresAt
                LocationSharePacket(
                    requestId = request.requestId,
                    responderDeviceId = localDeviceIdProvider(),
                    targetDeviceId = request.requesterDeviceId,
                    consentChoice = LocationConsentChoice.SHARE_15M,
                    latitude = latitude,
                    longitude = longitude,
                    accuracyMeters = accuracyMeters,
                    sharedAtMs = nowMs,
                    expiresAtMs = expiresAt
                )
            }
        }
    }

    fun hasActiveLocationConsent(
        requesterDeviceId: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val expiresAt = activeTimedLocationShares[requesterDeviceId] ?: return false
        if (nowMs > expiresAt) {
            activeTimedLocationShares.remove(requesterDeviceId)
            return false
        }
        return true
    }

    /**
     * Triggers a high-priority Find My Ring + Torch Flash strictly for [TrustTier.OWNER_TRUSTED] peers.
     * Uses [AudioAttributes.USAGE_ALARM] + [AudioAttributes.CONTENT_TYPE_SONIFICATION] with
     * [MediaPlayer] fallback and null-safe [CameraManager.setTorchMode].
     */
    fun triggerFindMyRingAndTorch(
        trustTier: TrustTier,
        durationMs: Long = DEFAULT_RING_DURATION_MS,
        enableTorchFlash: Boolean = true
    ): Boolean {
        if (trustTier != TrustTier.OWNER_TRUSTED) {
            Log.w(TAG, "Blocked Find My Ring + Torch request from non-OWNER_TRUSTED tier: $trustTier")
            return false
        }
        stopFindMyRingAndTorch()

        val boundedDurationMs = durationMs.coerceIn(2_000L, 60_000L)
        val alarmAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        var audioStarted = false
        synchronized(ringLock) {
            if (alarmUri != null) {
                audioStarted = runCatching {
                    val ringtone = RingtoneManager.getRingtone(appContext, alarmUri)
                    if (ringtone != null) {
                        ringtone.audioAttributes = alarmAttributes
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            ringtone.isLooping = true
                        }
                        ringtone.play()
                        activeRingtone = ringtone
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)

                if (!audioStarted) {
                    audioStarted = runCatching {
                        val player = MediaPlayer().apply {
                            setAudioAttributes(alarmAttributes)
                            setDataSource(appContext, alarmUri)
                            isLooping = true
                            prepare()
                            start()
                        }
                        activeMediaPlayer = player
                        true
                    }.getOrDefault(false)
                }
            }
        }

        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        val torchCameraId = if (enableTorchFlash) findTorchCameraId(cameraManager) else null

        _isRinging.value = audioStarted || torchCameraId != null
        ringAndTorchJob = scope.launch {
            var torchOn = false
            val endAtMs = System.currentTimeMillis() + boundedDurationMs
            try {
                while (isActive && System.currentTimeMillis() < endAtMs) {
                    if (torchCameraId != null) {
                        torchOn = !torchOn
                        setTorchSafe(cameraManager, torchCameraId, torchOn)
                    }
                    delay(TORCH_FLASH_INTERVAL_MS)
                }
            } finally {
                if (torchCameraId != null) {
                    setTorchSafe(cameraManager, torchCameraId, false)
                }
                stopAudioLocked()
                _isRinging.value = false
            }
        }

        return _isRinging.value
    }

    fun stopFindMyRingAndTorch() {
        ringAndTorchJob?.cancel()
        ringAndTorchJob = null
        stopAudioLocked()
        val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        findTorchCameraId(cameraManager)?.let { id ->
            setTorchSafe(cameraManager, id, false)
        }
        _isRinging.value = false
    }

    private fun stopAudioLocked() {
        synchronized(ringLock) {
            runCatching { activeRingtone?.stop() }
            activeRingtone = null
            runCatching {
                activeMediaPlayer?.let { mp ->
                    if (mp.isPlaying) mp.stop()
                    mp.release()
                }
            }
            activeMediaPlayer = null
        }
    }

    private fun findTorchCameraId(cameraManager: CameraManager?): String? {
        if (cameraManager == null) return null
        return runCatching {
            val ids = cameraManager.cameraIdList
            ids.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val isBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && isBack
            } ?: ids.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    private fun setTorchSafe(cameraManager: CameraManager?, cameraId: String, enabled: Boolean) {
        if (cameraManager == null) return
        runCatching {
            cameraManager.setTorchMode(cameraId, enabled)
        }
    }

    /**
     * Follow-Me Notifications helper: checks [PowerManager.isInteractive].
     * When Follow-Me is enabled and the local device screen is interactive, notification mirroring
     * to peers is suppressed; when the local screen is non-interactive, notifications mirror to peers.
     */
    fun isDeviceInteractive(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive == true
    }

    fun shouldMirrorNotificationFollowMe(
        isFollowMeEnabled: Boolean,
        isScreenInteractive: Boolean = isDeviceInteractive()
    ): Boolean {
        if (!isFollowMeEnabled) return true
        return !isScreenInteractive
    }

    /**
     * Battery Buddy helper: evaluates 80% / 100% / <15% battery alert thresholds.
     */
    fun evaluateBatteryBuddyAlert(
        batteryPct: Int,
        isCharging: Boolean,
        alertAt80Enabled: Boolean = true,
        alertAt100Enabled: Boolean = true,
        alertBelow15Enabled: Boolean = true
    ): BatteryBuddyAlert {
        val clamped = batteryPct.coerceIn(0, 100)
        return when {
            !isCharging && alertBelow15Enabled && clamped < BATTERY_LOW_THRESHOLD_PCT ->
                BatteryBuddyAlert.LOW_BATTERY_UNDER_15
            isCharging && alertAt100Enabled && clamped >= BATTERY_FULL_THRESHOLD_PCT ->
                BatteryBuddyAlert.FULLY_CHARGED_100
            isCharging && alertAt80Enabled && clamped in BATTERY_CHARGE_LIMIT_PCT until BATTERY_FULL_THRESHOLD_PCT ->
                BatteryBuddyAlert.CHARGE_LIMIT_80
            else -> BatteryBuddyAlert.NONE
        }
    }

    private fun canonicalSightingSignBytes(
        envelopeId: String,
        originDeviceId: String,
        targetDeviceId: String,
        createdAtMs: Long,
        ratchetMessageIndex: Int,
        ephemeralX25519PubBase64: String,
        payloadCiphertextBase64: String
    ): ByteArray {
        val meta = "$envelopeId|$originDeviceId|$targetDeviceId|$ephemeralX25519PubBase64|$payloadCiphertextBase64"
            .toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(12 + meta.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(createdAtMs)
            .putInt(ratchetMessageIndex)
            .put(meta)
            .array()
    }

    companion object {
        private const val TAG = "FindMyController"
        const val MAX_LOST_MODE_HOPS = 7
        const val SHARE_15M_DURATION_MS = 15L * 60L * 1000L
        const val DEFAULT_RING_DURATION_MS = 15_000L
        private const val TORCH_FLASH_INTERVAL_MS = 450L
        const val BATTERY_LOW_THRESHOLD_PCT = 15
        const val BATTERY_CHARGE_LIMIT_PCT = 80
        const val BATTERY_FULL_THRESHOLD_PCT = 100
    }
}
