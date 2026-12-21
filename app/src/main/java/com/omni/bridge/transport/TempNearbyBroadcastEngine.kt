package com.omni.bridge.transport

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.ControlPacket
import com.omni.bridge.MainActivity
import com.omni.bridge.MultiSpeakerAudioEngine
import com.omni.bridge.PacketCodec
import com.omni.bridge.R
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.WifiDirectQrPairingManager
import com.omni.bridge.WifiDirectTempBroadcastRecord
import com.omni.bridge.WifiDirectTransport
import com.omni.bridge.security.PasswordStreamCrypto
import com.omni.bridge.ui.theme.NotificationThemeResolver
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TempBroadcastKind(val label: String) {
    SYNC_PLAY("Sync Play"),
    AUDIO_SHARE("Audio Share"),
    STUDIO_GROUP("Studio Group"),
    QUICK_SHARE("Quick Share"),
    CAST_STREAM("Cast Display")
}

@Serializable
data class TempNearbyBeaconPacket(
    val magic: String = MAGIC_HEADER,
    val sessionId: String,
    val senderDeviceId: String,
    val senderName: String,
    val kind: TempBroadcastKind = TempBroadcastKind.AUDIO_SHARE,
    val title: String = "",
    val hostIp: String = "",
    val controlPort: Int = 45454,
    val audioUdpPort: Int = 45456,
    val quickShareUrl: String = "",
    val hostCertFingerprint: String = "",
    val requiresPasscode: Boolean = false,
    val passcodeSalt: String = "",
    val passcodeDigestHex: String = "",
    val challengeNonceHex: String = "",
    val memberCount: Int = 1,
    val timestampMs: Long = System.currentTimeMillis()
) {
    companion object {
        const val MAGIC_HEADER = "BRIDGE_TEMP_V1"
    }
}

@Serializable
internal data class TempGuestControlSignal(
    val magic: String = MAGIC,
    val type: String,
    val sessionId: String,
    val senderDeviceId: String,
    val senderName: String = "",
    val passcodeProofHex: String = "",
    val tempStreamGrant: String = "",
    val packetPayloadJson: String = "",
    val encryptedPayloadBase64: String = "",
    val passcodeSalt: String = "",
    val challengeNonceHex: String = "",
    val hostDeviceId: String = ""
) {
    companion object {
        const val MAGIC = "BRIDGE_TEMP_CTRL_V1"
        const val TYPE_HELLO = "HELLO"
        const val TYPE_AUTH_CHALLENGE = "AUTH_CHALLENGE"
        const val TYPE_JOIN = "JOIN"
        const val TYPE_PING = "PING"
        const val TYPE_LEAVE = "LEAVE"
        const val TYPE_WELCOME = "WELCOME"
        const val TYPE_RELAY = "RELAY"
    }
}

data class DiscoveredTempBroadcast(
    val sessionId: String,
    val senderDeviceId: String,
    val senderName: String,
    val kind: TempBroadcastKind,
    val title: String,
    val hostIp: String,
    val controlPort: Int,
    val audioUdpPort: Int,
    val quickShareUrl: String,
    val hostCertFingerprint: String = "",
    val requiresPasscode: Boolean,
    val passcodeSalt: String,
    val passcodeDigestHex: String,
    val challengeNonceHex: String = "",
    val memberCount: Int,
    val sourceChannel: String,
    val lastSeenMs: Long,
    val rssiDbm: Int = -55,
    val wifiDirectSsid: String = "",
    val wifiDirectPassphrase: String = "",
    val wifiDirectPeerAddress: String = ""
)

data class ActiveTempGuestSession(
    val sessionId: String,
    val hostDeviceId: String,
    val hostName: String,
    val hostIp: String,
    val kind: TempBroadcastKind,
    val title: String,
    val quickShareUrl: String = "",
    val tempStreamGrant: String = "",
    val joinedAtMs: Long = System.currentTimeMillis()
)

data class TempNearbyUiState(
    val isBroadcasting: Boolean = false,
    val isReceiving: Boolean = false,
    val isJoiningDirectGroup: Boolean = false,
    val broadcastKind: TempBroadcastKind = TempBroadcastKind.AUDIO_SHARE,
    val broadcastTitle: String = "",
    val passcodeEnabled: Boolean = false,
    val passcode: String = "",
    val activeSessionId: String = "",
    val discoveredBroadcasts: List<DiscoveredTempBroadcast> = emptyList(),
    val activeGuestSession: ActiveTempGuestSession? = null,
    val connectedGuestCount: Int = 0,
    val statusNote: String = ""
)

/**
 * Privacy sandbox enforcing that temporary nearby Studio / Quick Share guests
 * NEVER receive calls, contacts, SMS, mirrored notifications, clipboard, or private files.
 */
object TempPrivacySandbox {
    fun isPacketAllowedForTempGuest(packet: ControlPacket): Boolean = when (packet) {
        is ControlPacket.ClockPingPong,
        is ControlPacket.MediaSyncCommand,
        is ControlPacket.StudioGroupInvitePacket,
        is ControlPacket.StudioGroupJoinResponsePacket,
        is ControlPacket.StudioGroupUpdatePacket,
        is ControlPacket.StudioSpeakerConfigCommand,
        is ControlPacket.StudioMemberMuteCommand,
        is ControlPacket.QuickShareOfferPacket,
        is ControlPacket.HeartbeatPacket -> true
        else -> false
    }
}

/**
 * Salted SHA-256 passcode verifier for protected Temp Nearby Broadcasts.
 */
object TempBroadcastPasscodeVerifier {
    private val secureRandom = SecureRandom()

    fun generateSaltHex(): String {
        val bytes = ByteArray(8)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computeDigestHex(salt: String, passcode: String): String {
        val normalized = passcode.trim()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$salt:$normalized".toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verify(candidatePasscode: String, salt: String, expectedDigestHex: String): Boolean {
        if (expectedDigestHex.isBlank()) return true
        if (candidatePasscode.isBlank()) return false
        val computed = computeDigestHex(salt, candidatePasscode)
        return MessageDigest.isEqual(
            computed.toByteArray(StandardCharsets.UTF_8),
            expectedDigestHex.lowercase().toByteArray(StandardCharsets.UTF_8)
        )
    }
}

/**
 * Battery-safe opt-in Temporary Nearby Broadcast & Discovery Engine (Auracast-style):
 * - Both Broadcast (send signal) and Receive (listen) default to OFF to prevent idle battery drain.
 * - Emits compact UDP LAN/Hotspot beacons + optional BLE proximity advertisement when enabled.
 * - Notifies opt-in receivers with an interactive "Broadcast Available" notification.
 * - Enforces optional passcode verification and strict privacy isolation (no calls/contacts/SMS).
 */
class TempNearbyBroadcastEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceId: String,
    private val localDeviceNameProvider: () -> String,
    private val localIpv4Provider: () -> String,
    private val quickShareUrlProvider: () -> String = { "" },
    private val activeMemberCountProvider: () -> Int = { 1 },
    private val isLowBatteryGatedProvider: () -> Boolean = { false },
    private val localCertFingerprintProvider: () -> String = { "" },
    private val wifiDirectTransport: WifiDirectTransport? = null,
    private val qrPairingManager: WifiDirectQrPairingManager? = null,
    private val onPinTempHostCert: (hostId: String, hostName: String, certFp: String) -> Unit = { _, _, _ -> },
    private val onAllowedControlPacketReceived: (senderDeviceId: String, packet: ControlPacket) -> Unit = { _, _ -> },
    private val discoveryArbiter: UnifiedDiscoveryArbiter? = null,
    private val canonicalPeerResolver: CanonicalPeerResolver? = null
) {
    private data class VerifiedTempGuest(
        val deviceId: String,
        val ipAddress: String,
        val lastSeenMs: Long,
        val verifiedProofHex: String = ""
    )

    private val _state = MutableStateFlow(TempNearbyUiState())
    val state: StateFlow<TempNearbyUiState> = _state.asStateFlow()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredTempBroadcast>()
    private val notifiedSessionIds = ConcurrentHashMap.newKeySet<String>()
    private val verifiedGuestsByIp = ConcurrentHashMap<String, VerifiedTempGuest>()

    private var broadcastJob: Job? = null
    private var receiveSocket: DatagramSocket? = null
    private var receiveJob: Job? = null
    private var hostControlSocket: DatagramSocket? = null
    private var hostControlJob: Job? = null
    private var guestControlSocket: DatagramSocket? = null
    private var guestControlJob: Job? = null
    private var guestKeepaliveJob: Job? = null
    private var pruneJob: Job? = null
    private var idleAutoOffJob: Job? = null
    private var wifiDirectCollectorJob: Job? = null
    private var wifiDirectRefreshJob: Job? = null

    private var bleAdvertiser: BluetoothLeAdvertiser? = null
    private var bleAdvertiseCallback: AdvertiseCallback? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bleScanCallback: ScanCallback? = null

    @Volatile
    private var currentSalt: String = ""
    @Volatile
    private var pendingGuestPasscode: String = ""
    @Volatile
    private var hasSwappedBleForQuickShare: Boolean = false
    private var pendingCredentialWaitJob: Job? = null
    @Volatile
    private var currentChallengeNonceHex: String = ""
    private val guestChallengeNoncesByDevice = ConcurrentHashMap<String, Pair<String, Long>>()
    @Volatile
    private var currentHostStreamKey: ByteArray? = null
    @Volatile
    private var currentGuestStreamKey: ByteArray? = null
    @Volatile
    private var currentStreamGrant: String = ""
    @Volatile
    private var currentGuestPasscodeProofHex: String = ""
    @Volatile
    private var currentWifiDirectSsid: String = ""
    @Volatile
    private var currentWifiDirectPassphrase: String = ""
    @Volatile
    private var joinedGuestViaDirectGroup: Boolean = false

    fun getActivePasswordStreamKey(): Pair<String, ByteArray>? {
        val snap = _state.value
        val hostKey = currentHostStreamKey
        if (snap.isBroadcasting && snap.passcodeEnabled && hostKey != null && snap.activeSessionId.isNotBlank()) {
            return snap.activeSessionId to hostKey
        }
        val guestKey = currentGuestStreamKey
        val guestSession = snap.activeGuestSession
        if (guestSession != null && guestKey != null && guestSession.sessionId.isNotBlank()) {
            return guestSession.sessionId to guestKey
        }
        return null
    }

    private fun bindToActiveDirectNetworkIfNeeded(hostIp: String, sock: DatagramSocket) {
        val activeNet = qrPairingManager?.activeWifiDirectNetwork ?: return
        if (hostIp.startsWith("192.168.49.") || hostIp.isBlank()) {
            runCatching { activeNet.bindSocket(sock) }
        }
    }

    fun getVerifiedTempGuestIps(): Set<String> {
        val now = System.currentTimeMillis()
        verifiedGuestsByIp.entries.removeIf { now - it.value.lastSeenMs > GUEST_TTL_MS }
        return verifiedGuestsByIp.keys.toSet()
    }

    fun isValidTempStreamGrant(candidate: String?): Boolean {
        val expected = currentStreamGrant
        val cleanCandidate = candidate?.trim().orEmpty()
        if (!_state.value.isBroadcasting || expected.isBlank() || cleanCandidate.isBlank()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            cleanCandidate.toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun startBroadcast(
        kind: TempBroadcastKind,
        title: String = "",
        passcode: String = ""
    ) {
        if (isLowBatteryGatedProvider()) {
            _state.update { it.copy(statusNote = "Paused by Low-Battery Gate") }
            return
        }
        val cleanPasscode = passcode.trim()
        val locked = cleanPasscode.isNotEmpty()
        val sessionId = "temp-${localDeviceId.take(8)}-${PasswordStreamCrypto.generateRandomHex(8)}"
        currentSalt = if (locked) PasswordStreamCrypto.generateRandomHex(16) else ""
        currentChallengeNonceHex = if (locked) PasswordStreamCrypto.generateChallengeNonceHex() else ""
        guestChallengeNoncesByDevice.clear()
        currentHostStreamKey = if (locked) {
            PasswordStreamCrypto.deriveStreamKey(cleanPasscode, currentSalt, sessionId)
        } else {
            null
        }
        currentStreamGrant = PasswordStreamCrypto.generateRandomHex(16)
        verifiedGuestsByIp.clear()

        val resolvedTitle = title.trim().ifBlank { kind.label }
        _state.update {
            it.copy(
                isBroadcasting = true,
                broadcastKind = kind,
                broadcastTitle = resolvedTitle,
                passcodeEnabled = locked,
                passcode = "",
                activeSessionId = sessionId,
                connectedGuestCount = 0,
                statusNote = if (locked) "Broadcasting ${kind.label} (Locked)" else "Broadcasting ${kind.label}"
            )
        }

        startHostControlRelayLoop()
        startUdpBroadcastLoop()
        startBleTempAdvertising(kind, locked)
        startWifiDirectTempAdvertising(sessionId, kind, resolvedTitle, locked)
        scheduleIdleAutoOff()
    }

    fun updateBroadcastMetadata(kind: TempBroadcastKind? = null, title: String? = null) {
        if (!_state.value.isBroadcasting) return
        _state.update {
            it.copy(
                broadcastKind = kind ?: it.broadcastKind,
                broadcastTitle = title?.trim()?.ifBlank { (kind ?: it.broadcastKind).label } ?: it.broadcastTitle
            )
        }
        val current = _state.value
        if (current.isBroadcasting && current.activeSessionId.isNotBlank()) {
            registerTempDnsSdRecord(
                sessionId = current.activeSessionId,
                kind = current.broadcastKind,
                title = current.broadcastTitle,
                locked = current.passcodeEnabled,
                ssid = currentWifiDirectSsid,
                passphrase = currentWifiDirectPassphrase
            )
        }
    }

    fun stopBroadcast() {
        broadcastJob?.cancel()
        broadcastJob = null
        hostControlJob?.cancel()
        hostControlJob = null
        runCatching { hostControlSocket?.close() }
        hostControlSocket = null
        stopBleTempAdvertising()
        wifiDirectTransport?.clearTempNearbyDnsSdService()
        currentSalt = ""
        currentChallengeNonceHex = ""
        guestChallengeNoncesByDevice.clear()
        currentHostStreamKey = null
        currentStreamGrant = ""
        currentWifiDirectSsid = ""
        currentWifiDirectPassphrase = ""
        verifiedGuestsByIp.clear()
        _state.update {
            it.copy(
                isBroadcasting = false,
                activeSessionId = "",
                connectedGuestCount = 0,
                statusNote = if (it.isReceiving) "Listening via BLE, Wi-Fi Direct & LAN" else ""
            )
        }
        if (!_state.value.isReceiving) {
            idleAutoOffJob?.cancel()
            idleAutoOffJob = null
        }
    }

    fun setReceivingEnabled(enabled: Boolean) {
        if (enabled) {
            if (isLowBatteryGatedProvider()) {
                _state.update { it.copy(statusNote = "Paused by Low-Battery Gate") }
                return
            }
            if (_state.value.isReceiving) return
            _state.update {
                it.copy(
                    isReceiving = true,
                    statusNote = "Listening via BLE, Wi-Fi Direct & LAN"
                )
            }
            startUdpReceiveLoop()
            startBleTempScanning()
            startWifiDirectTempDiscovery()
            startStalePruneLoop()
            scheduleIdleAutoOff()
        } else {
            stopReceiving()
        }
    }

    fun stopReceiving() {
        receiveJob?.cancel()
        receiveJob = null
        pruneJob?.cancel()
        pruneJob = null
        wifiDirectCollectorJob?.cancel()
        wifiDirectCollectorJob = null
        wifiDirectRefreshJob?.cancel()
        wifiDirectRefreshJob = null
        runCatching { receiveSocket?.close() }
        receiveSocket = null
        stopBleTempScanning()
        discoveredMap.clear()
        notifiedSessionIds.clear()
        cancelAvailableNotification()
        _state.update {
            it.copy(
                isReceiving = false,
                discoveredBroadcasts = emptyList(),
                statusNote = if (it.isBroadcasting) "Broadcasting ${it.broadcastKind.label}" else ""
            )
        }
        if (!_state.value.isBroadcasting) {
            idleAutoOffJob?.cancel()
            idleAutoOffJob = null
        }
    }

    fun joinDiscoveredBroadcast(
        broadcast: DiscoveredTempBroadcast,
        enteredPasscode: String = "",
        onProgress: (com.omni.bridge.ConnectAttemptStage, String) -> Unit = { _, _ -> }
    ): Result<ActiveTempGuestSession> {
        if (broadcast.requiresPasscode) {
            if (enteredPasscode.trim().isEmpty()) {
                return Result.failure(IllegalArgumentException("Passcode required"))
            }
            if (broadcast.passcodeSalt.isNotBlank() && broadcast.passcodeDigestHex.isNotBlank()) {
                val legacyValid = TempBroadcastPasscodeVerifier.verify(
                    candidatePasscode = enteredPasscode,
                    salt = broadcast.passcodeSalt,
                    expectedDigestHex = broadcast.passcodeDigestHex
                )
                if (!legacyValid) {
                    return Result.failure(IllegalArgumentException("Incorrect passcode"))
                }
            }
        }
        pendingGuestPasscode = if (broadcast.requiresPasscode) enteredPasscode.trim() else ""
        if (broadcast.requiresPasscode && broadcast.passcodeSalt.isNotBlank()) {
            currentGuestStreamKey = PasswordStreamCrypto.deriveStreamKey(
                passcode = enteredPasscode,
                saltHex = broadcast.passcodeSalt,
                sessionId = broadcast.sessionId
            )
            currentGuestPasscodeProofHex = ""
        } else {
            currentGuestStreamKey = null
            currentGuestPasscodeProofHex = ""
        }
        if (broadcast.hostCertFingerprint.isNotBlank()) {
            runCatching {
                onPinTempHostCert(broadcast.senderDeviceId, broadcast.senderName, broadcast.hostCertFingerprint)
            }
        }
        val localIpNorm = CanonicalPeerResolver.normalizeClientIp(localIpv4Provider())
        val hostIpNorm = CanonicalPeerResolver.normalizeClientIp(broadcast.hostIp)
        val sameLanSubnet = localIpNorm.count { it == '.' } == 3 &&
            hostIpNorm.count { it == '.' } == 3 &&
            localIpNorm.substringBeforeLast('.') == hostIpNorm.substringBeforeLast('.')
        val needsDirectJoin = broadcast.wifiDirectSsid.isNotBlank() &&
            broadcast.wifiDirectPassphrase.length >= 8 &&
            (hostIpNorm.isBlank() || hostIpNorm.startsWith("192.168.49.") || !sameLanSubnet)
        val targetHostIp = if (needsDirectJoin && !hostIpNorm.startsWith("192.168.49.")) {
            "192.168.49.1"
        } else {
            hostIpNorm.ifBlank { if (needsDirectJoin) "192.168.49.1" else "" }
        }
        if (!needsDirectJoin && targetHostIp.isBlank()) {
            if (!_state.value.isReceiving && wifiDirectTransport == null) {
                return Result.failure(
                    IllegalStateException("Host link details not available yet — enable Receive Nearby and retry")
                )
            }
            pendingCredentialWaitJob?.cancel()
            onProgress(com.omni.bridge.ConnectAttemptStage.RESOLVING, "Waiting for ${broadcast.senderName} link details...")
            wifiDirectTransport?.discoverPeers()
            _state.update {
                it.copy(
                    isJoiningDirectGroup = true,
                    statusNote = "Waiting for Wi-Fi Direct or LAN details from ${broadcast.senderName}..."
                )
            }
            val pendingGuest = ActiveTempGuestSession(
                sessionId = broadcast.sessionId,
                hostDeviceId = broadcast.senderDeviceId,
                hostName = broadcast.senderName,
                hostIp = "",
                kind = broadcast.kind,
                title = broadcast.title,
                quickShareUrl = broadcast.quickShareUrl
            )
            _state.update { it.copy(activeGuestSession = pendingGuest) }
            pendingCredentialWaitJob = scope.launch(Dispatchers.IO) {
                val deadline = System.currentTimeMillis() + 8_000L
                var resolved: DiscoveredTempBroadcast? = null
                while (isActive && System.currentTimeMillis() < deadline) {
                    delay(250L)
                    if (_state.value.activeGuestSession?.sessionId != broadcast.sessionId) return@launch
                    val latest = discoveredMap[broadcast.sessionId]
                    val hasReadyDirect = latest != null && latest.wifiDirectSsid.isNotBlank() && latest.wifiDirectPassphrase.length >= 8
                    val hasReadyIp = latest != null && latest.hostIp.isNotBlank()
                    if (hasReadyDirect || hasReadyIp) {
                        resolved = latest
                        break
                    }
                }
                if (!isActive || _state.value.activeGuestSession?.sessionId != broadcast.sessionId) return@launch
                if (resolved != null) {
                    joinDiscoveredBroadcast(resolved, enteredPasscode, onProgress)
                } else {
                    _state.update { st ->
                        st.copy(
                            activeGuestSession = if (st.activeGuestSession?.sessionId == broadcast.sessionId) null else st.activeGuestSession,
                            isJoiningDirectGroup = false,
                            statusNote = "Could not fetch link details from ${broadcast.senderName} — tap Retry"
                        )
                    }
                    onProgress(
                        com.omni.bridge.ConnectAttemptStage.FAILED,
                        "Could not fetch link details from ${broadcast.senderName}"
                    )
                }
            }
            return Result.success(pendingGuest)
        }
        pendingCredentialWaitJob?.cancel()
        val guest = ActiveTempGuestSession(
            sessionId = broadcast.sessionId,
            hostDeviceId = broadcast.senderDeviceId,
            hostName = broadcast.senderName,
            hostIp = targetHostIp,
            kind = broadcast.kind,
            title = broadcast.title,
            quickShareUrl = broadcast.quickShareUrl
        )
        joinedGuestViaDirectGroup = needsDirectJoin
        _state.update {
            it.copy(
                activeGuestSession = guest,
                isJoiningDirectGroup = needsDirectJoin,
                statusNote = if (needsDirectJoin) {
                    "Joining ${broadcast.senderName} via Wi-Fi Direct..."
                } else {
                    "Joined ${broadcast.senderName} (${broadcast.kind.label})"
                }
            )
        }
        cancelAvailableNotification()
        if (needsDirectJoin) {
            onProgress(com.omni.bridge.ConnectAttemptStage.JOINING_LINK, "Joining ${broadcast.senderName} Wi-Fi Direct")
            val payload = ControlPacket.QrPairingPayload(
                deviceId = broadcast.senderDeviceId,
                deviceName = broadcast.senderName,
                wifiDirectSsid = broadcast.wifiDirectSsid,
                wifiDirectPassphrase = broadcast.wifiDirectPassphrase,
                groupOwnerIp = targetHostIp.ifBlank { "192.168.49.1" },
                controlPort = broadcast.controlPort
            )
            val onDirectJoined: (String) -> Unit = { resolvedIp ->
                val finalIp = resolvedIp.ifBlank { "192.168.49.1" }
                _state.update { st ->
                    val updatedGuest = st.activeGuestSession?.let { cur ->
                        if (cur.sessionId == broadcast.sessionId) cur.copy(hostIp = finalIp) else cur
                    }
                    st.copy(
                        activeGuestSession = updatedGuest,
                        isJoiningDirectGroup = false,
                        statusNote = "Joined ${broadcast.senderName} (${broadcast.kind.label})"
                    )
                }
                onProgress(
                    if (broadcast.requiresPasscode) com.omni.bridge.ConnectAttemptStage.AUTH_VERIFY
                    else com.omni.bridge.ConnectAttemptStage.CONNECTING,
                    if (broadcast.requiresPasscode) "Verifying passcode..." else "Opening session..."
                )
                startGuestControlRelayLoop(broadcast.copy(hostIp = finalIp), onProgress)
            }
            val onDirectJoinFailed: (String) -> Unit = { reason ->
                joinedGuestViaDirectGroup = false
                val msg = reason.ifBlank { "Wi-Fi Direct join timed out — tap Join to retry" }
                _state.update { st ->
                    st.copy(
                        activeGuestSession = if (st.activeGuestSession?.sessionId == broadcast.sessionId) null else st.activeGuestSession,
                        isJoiningDirectGroup = false,
                        statusNote = msg
                    )
                }
                onProgress(com.omni.bridge.ConnectAttemptStage.FAILED, msg)
            }
            val qrMgr = qrPairingManager
            val wfd = wifiDirectTransport
            if (qrMgr != null) {
                qrMgr.joinScannedWifiDirectGroup(
                    payload = payload,
                    onGroupJoined = { goIp, _ -> onDirectJoined(goIp) },
                    onFailed = { reason -> onDirectJoinFailed(reason) },
                    onProgress = { msg -> onProgress(com.omni.bridge.ConnectAttemptStage.JOINING_LINK, msg) }
                )
            } else if (wfd != null) {
                wfd.start()
                wfd.joinGroupViaP2pConfig(broadcast.wifiDirectSsid, broadcast.wifiDirectPassphrase) { joined ->
                    if (joined) {
                        onDirectJoined(wfd.status.value.groupOwnerIp ?: "192.168.49.1")
                    } else {
                        onDirectJoinFailed("Wi-Fi Direct join timed out — tap Join to retry")
                    }
                }
            } else {
                onDirectJoined(targetHostIp)
            }
        } else if (targetHostIp.isNotBlank()) {
            onProgress(
                if (broadcast.requiresPasscode) com.omni.bridge.ConnectAttemptStage.AUTH_VERIFY
                else com.omni.bridge.ConnectAttemptStage.CONNECTING,
                if (broadcast.requiresPasscode) "Verifying passcode..." else "Joining ${broadcast.senderName}..."
            )
            startGuestControlRelayLoop(broadcast.copy(hostIp = targetHostIp), onProgress)
        }
        return Result.success(guest)
    }

    fun clearAndRefreshDiscovery() {
        val now = System.currentTimeMillis()
        discoveredMap.entries.removeIf { (_, entry) ->
            entry.sourceChannel != "LAN" || (now - entry.lastSeenMs) > 4_000L
        }
        notifiedSessionIds.retainAll(discoveredMap.keys)
        publishDiscoveredList()
        if (_state.value.isReceiving) {
            wifiDirectTransport?.clearAndDiscoverPeers()
            stopBleTempScanning()
            startBleTempScanning()
        }
    }

    fun leaveGuestSession() {
        val active = _state.value.activeGuestSession
        if (active != null && active.hostIp.isNotBlank()) {
            sendGuestControlSignal(
                hostIp = active.hostIp,
                signal = TempGuestControlSignal(
                    type = TempGuestControlSignal.TYPE_LEAVE,
                    sessionId = active.sessionId,
                    senderDeviceId = localDeviceId,
                    senderName = localDeviceNameProvider()
                )
            )
        }
        pendingCredentialWaitJob?.cancel()
        pendingCredentialWaitJob = null
        guestKeepaliveJob?.cancel()
        guestKeepaliveJob = null
        guestControlJob?.cancel()
        guestControlJob = null
        runCatching { guestControlSocket?.close() }
        guestControlSocket = null
        currentGuestPasscodeProofHex = ""
        currentGuestStreamKey = null
        pendingGuestPasscode = ""
        if (joinedGuestViaDirectGroup) {
            joinedGuestViaDirectGroup = false
            qrPairingManager?.releaseClientWifiDirectCallback()
        }
        _state.update {
            it.copy(
                activeGuestSession = null,
                isJoiningDirectGroup = false,
                statusNote = if (it.isReceiving) "Listening via BLE, Wi-Fi Direct & LAN" else ""
            )
        }
    }

    fun dismissDiscoveredBroadcast(sessionId: String) {
        discoveredMap.remove(sessionId)
        publishDiscoveredList()
    }

    fun stopAll() {
        stopBroadcast()
        stopReceiving()
        leaveGuestSession()
    }

    fun relayControlPacketToTempGuests(packet: ControlPacket) {
        val snapshot = _state.value
        if (!snapshot.isBroadcasting) return
        if (!TempPrivacySandbox.isPacketAllowedForTempGuest(packet)) return
        val guestIps = getVerifiedTempGuestIps()
        if (guestIps.isEmpty()) return
        val encodedPacket = PacketCodec.encodePacket(packet)
        val hostKey = currentHostStreamKey
        val signal = if (snapshot.passcodeEnabled && hostKey != null) {
            val sealed = PasswordStreamCrypto.sealEnvelopeBase64(
                derivedKey = hostKey,
                sessionId = snapshot.activeSessionId,
                aadContext = "temp-relay",
                plaintext = encodedPacket.toByteArray(StandardCharsets.UTF_8)
            )
            TempGuestControlSignal(
                type = TempGuestControlSignal.TYPE_RELAY,
                sessionId = snapshot.activeSessionId,
                senderDeviceId = localDeviceId,
                senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                packetPayloadJson = "",
                encryptedPayloadBase64 = sealed
            )
        } else {
            TempGuestControlSignal(
                type = TempGuestControlSignal.TYPE_RELAY,
                sessionId = snapshot.activeSessionId,
                senderDeviceId = localDeviceId,
                senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                packetPayloadJson = encodedPacket
            )
        }
        val bytes = PacketCodec.json.encodeToString(signal).toByteArray(StandardCharsets.UTF_8)
        scope.launch(Dispatchers.IO) {
            val sock = hostControlSocket ?: return@launch
            guestIps.forEach { ip ->
                runCatching {
                    sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), TEMP_CONTROL_UDP_PORT))
                }
            }
        }
    }

    internal fun handleIncomingTempRelayEnvelopeForTest(
        expectedHostId: String,
        rawSignalJson: String
    ): ControlPacket? {
        val signal = runCatching {
            PacketCodec.json.decodeFromString<TempGuestControlSignal>(rawSignalJson)
        }.getOrNull() ?: return null
        if (signal.magic != TempGuestControlSignal.MAGIC ||
            signal.type != TempGuestControlSignal.TYPE_RELAY ||
            !signal.senderDeviceId.equals(expectedHostId, ignoreCase = true)
        ) {
            return null
        }
        val payloadJson = if (signal.encryptedPayloadBase64.isNotBlank()) {
            val key = currentGuestStreamKey ?: currentHostStreamKey ?: return null
            val plain = PasswordStreamCrypto.openEnvelopeBase64(
                derivedKey = key,
                sessionId = signal.sessionId,
                aadContext = "temp-relay",
                sealedBase64 = signal.encryptedPayloadBase64
            ) ?: return null
            String(plain, StandardCharsets.UTF_8)
        } else {
            signal.packetPayloadJson
        }
        val packet = PacketCodec.decodePacket(payloadJson)
        if (!TempPrivacySandbox.isPacketAllowedForTempGuest(packet)) return null
        return packet
    }

    private fun scheduleIdleAutoOff() {
        idleAutoOffJob?.cancel()
        idleAutoOffJob = scope.launch(Dispatchers.IO) {
            delay(IDLE_AUTO_OFF_MS)
            val current = _state.value
            if (current.activeGuestSession == null) {
                if (current.isBroadcasting) stopBroadcast()
                if (current.isReceiving) stopReceiving()
            }
        }
    }

    private fun startUdpBroadcastLoop() {
        broadcastJob?.cancel()
        broadcastJob = scope.launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { broadcast = true }
                while (isActive && _state.value.isBroadcasting) {
                    val snapshot = _state.value
                    val hostIp = localIpv4Provider().trim()
                        .ifBlank { resolvePrimaryIpv4() }
                        .ifBlank { if (currentWifiDirectSsid.isNotBlank()) "192.168.49.1" else "" }
                    // Zero-leakage cleartext beacon: when password-locked, emit ONLY notification metadata,
                    // random salt, and challenge nonce—never passcode hashes or protected Quick Share URLs!
                    val beacon = TempNearbyBeaconPacket(
                        sessionId = snapshot.activeSessionId,
                        senderDeviceId = localDeviceId,
                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                        kind = snapshot.broadcastKind,
                        title = snapshot.broadcastTitle,
                        hostIp = hostIp,
                        controlPort = TEMP_CONTROL_UDP_PORT,
                        audioUdpPort = 45456,
                        quickShareUrl = if (!snapshot.passcodeEnabled && snapshot.broadcastKind == TempBroadcastKind.QUICK_SHARE) {
                            quickShareUrlProvider()
                        } else {
                            ""
                        },
                        hostCertFingerprint = localCertFingerprintProvider(),
                        requiresPasscode = snapshot.passcodeEnabled,
                        passcodeSalt = currentSalt,
                        passcodeDigestHex = "",
                        challengeNonceHex = currentChallengeNonceHex,
                        memberCount = (activeMemberCountProvider() + getVerifiedTempGuestIps().size).coerceAtLeast(1),
                        timestampMs = System.currentTimeMillis()
                    )
                    val bytes = PacketCodec.json.encodeToString(beacon).toByteArray(StandardCharsets.UTF_8)
                    val targets = collectBroadcastAddresses()
                    targets.forEach { target ->
                        runCatching {
                            socket.send(DatagramPacket(bytes, bytes.size, target, TEMP_BEACON_UDP_PORT))
                        }
                    }
                    delay(BEACON_INTERVAL_MS)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Temp UDP broadcast loop stopped: ${t.message}")
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun startHostControlRelayLoop() {
        hostControlJob?.cancel()
        runCatching { hostControlSocket?.close() }
        hostControlJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TEMP_CONTROL_UDP_PORT))
                    soTimeout = 3_000
                }
                hostControlSocket = sock
                val buf = ByteArray(16_384)
                while (isActive && _state.value.isBroadcasting) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val senderIp = pkt.address?.hostAddress.orEmpty()
                        if (senderIp.isBlank()) continue
                        val jsonText = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                        val signal = runCatching {
                            PacketCodec.json.decodeFromString<TempGuestControlSignal>(jsonText)
                        }.getOrNull() ?: continue
                        if (signal.magic != TempGuestControlSignal.MAGIC) continue
                        val snapshot = _state.value
                        if (signal.sessionId != snapshot.activeSessionId) continue
                        when (signal.type) {
                            TempGuestControlSignal.TYPE_HELLO -> {
                                val nowMs = System.currentTimeMillis()
                                val issuedNonce = if (snapshot.passcodeEnabled) {
                                    guestChallengeNoncesByDevice.entries.removeIf { nowMs - it.value.second > 60_000L }
                                    if (guestChallengeNoncesByDevice.size >= 64) {
                                        val oldestKey = guestChallengeNoncesByDevice.entries
                                            .minByOrNull { it.value.second }?.key
                                        if (oldestKey != null) {
                                            guestChallengeNoncesByDevice.remove(oldestKey)
                                        }
                                    }
                                    PasswordStreamCrypto.generateChallengeNonceHex().also { nonce ->
                                        if (signal.senderDeviceId.isNotBlank()) {
                                            guestChallengeNoncesByDevice[signal.senderDeviceId] = nonce to nowMs
                                        }
                                    }
                                } else ""
                                val challenge = TempGuestControlSignal(
                                    type = TempGuestControlSignal.TYPE_AUTH_CHALLENGE,
                                    sessionId = snapshot.activeSessionId,
                                    senderDeviceId = localDeviceId,
                                    senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                    passcodeSalt = currentSalt,
                                    challengeNonceHex = issuedNonce,
                                    hostDeviceId = localDeviceId
                                )
                                val challengeBytes = PacketCodec.json.encodeToString(challenge).toByteArray(StandardCharsets.UTF_8)
                                runCatching {
                                    sock.send(DatagramPacket(challengeBytes, challengeBytes.size, pkt.address, pkt.port))
                                }
                            }
                            TempGuestControlSignal.TYPE_JOIN, TempGuestControlSignal.TYPE_PING -> {
                                val hostKey = currentHostStreamKey
                                val nowMs = System.currentTimeMillis()
                                val existingGuest = verifiedGuestsByIp[senderIp]
                                val existingSessionValid = signal.type == TempGuestControlSignal.TYPE_PING &&
                                    existingGuest != null &&
                                    (nowMs - existingGuest.lastSeenMs) <= GUEST_TTL_MS &&
                                    existingGuest.deviceId == signal.senderDeviceId &&
                                    existingGuest.verifiedProofHex.isNotBlank() &&
                                    MessageDigest.isEqual(
                                        existingGuest.verifiedProofHex.lowercase().toByteArray(StandardCharsets.UTF_8),
                                        signal.passcodeProofHex.trim().lowercase().toByteArray(StandardCharsets.UTF_8)
                                    )
                                val cachedEntry = guestChallengeNoncesByDevice[signal.senderDeviceId]
                                if (cachedEntry != null && nowMs - cachedEntry.second > 60_000L) {
                                    guestChallengeNoncesByDevice.remove(signal.senderDeviceId, cachedEntry)
                                }
                                val expectedNonce = cachedEntry
                                    ?.takeIf { nowMs - it.second <= 60_000L }
                                    ?.first
                                    ?.takeIf { it.isNotBlank() }
                                    .orEmpty()
                                val authOk = !snapshot.passcodeEnabled || existingSessionValid || (
                                    hostKey != null &&
                                        expectedNonce.isNotBlank() &&
                                        PasswordStreamCrypto.verifyChallengeProof(
                                            derivedKey = hostKey,
                                            sessionId = snapshot.activeSessionId,
                                            challengeNonceHex = expectedNonce,
                                            senderDeviceId = signal.senderDeviceId,
                                            providedProofHex = signal.passcodeProofHex
                                        )
                                    )
                                if (!authOk) continue
                                verifiedGuestsByIp[senderIp] = VerifiedTempGuest(
                                    deviceId = signal.senderDeviceId,
                                    ipAddress = senderIp,
                                    lastSeenMs = nowMs,
                                    verifiedProofHex = signal.passcodeProofHex.trim().lowercase()
                                )
                                _state.update { it.copy(connectedGuestCount = verifiedGuestsByIp.size) }
                                if (signal.type == TempGuestControlSignal.TYPE_JOIN) {
                                    val protectedUrl = if (snapshot.broadcastKind == TempBroadcastKind.QUICK_SHARE) {
                                        quickShareUrlProvider()
                                    } else ""
                                    val welcome = if (snapshot.passcodeEnabled && hostKey != null) {
                                        val secretJson = org.json.JSONObject()
                                            .put("tempStreamGrant", currentStreamGrant)
                                            .put("quickShareUrl", protectedUrl)
                                            .toString()
                                        TempGuestControlSignal(
                                            type = TempGuestControlSignal.TYPE_WELCOME,
                                            sessionId = snapshot.activeSessionId,
                                            senderDeviceId = localDeviceId,
                                            senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                            tempStreamGrant = "",
                                            encryptedPayloadBase64 = PasswordStreamCrypto.sealEnvelopeBase64(
                                                derivedKey = hostKey,
                                                sessionId = snapshot.activeSessionId,
                                                aadContext = "temp-welcome",
                                                plaintext = secretJson.toByteArray(StandardCharsets.UTF_8)
                                            )
                                        )
                                    } else {
                                        TempGuestControlSignal(
                                            type = TempGuestControlSignal.TYPE_WELCOME,
                                            sessionId = snapshot.activeSessionId,
                                            senderDeviceId = localDeviceId,
                                            senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                            tempStreamGrant = currentStreamGrant
                                        )
                                    }
                                    val welcomeBytes = PacketCodec.json.encodeToString(welcome).toByteArray(StandardCharsets.UTF_8)
                                    runCatching {
                                        sock.send(DatagramPacket(welcomeBytes, welcomeBytes.size, pkt.address, pkt.port))
                                    }
                                }
                            }
                            TempGuestControlSignal.TYPE_LEAVE -> {
                                verifiedGuestsByIp.remove(senderIp)
                                _state.update { it.copy(connectedGuestCount = verifiedGuestsByIp.size) }
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        val now = System.currentTimeMillis()
                        if (verifiedGuestsByIp.entries.removeIf { now - it.value.lastSeenMs > GUEST_TTL_MS }) {
                            _state.update { it.copy(connectedGuestCount = verifiedGuestsByIp.size) }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Temp Host control relay loop stopped: ${t.message}")
            } finally {
                runCatching { hostControlSocket?.close() }
                hostControlSocket = null
            }
        }
    }

    private fun startGuestControlRelayLoop(
        broadcast: DiscoveredTempBroadcast,
        onProgress: (com.omni.bridge.ConnectAttemptStage, String) -> Unit = { _, _ -> }
    ) {
        guestControlJob?.cancel()
        guestKeepaliveJob?.cancel()
        runCatching { guestControlSocket?.close() }
        guestControlJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket().apply { soTimeout = 3_000 }
                bindToActiveDirectNetworkIfNeeded(broadcast.hostIp, sock)
                guestControlSocket = sock
                val hostAddr = InetAddress.getByName(broadcast.hostIp)
                val needsChallenge = broadcast.requiresPasscode && currentGuestPasscodeProofHex.isBlank()
                val initialSignal = if (needsChallenge) {
                    TempGuestControlSignal(
                        type = TempGuestControlSignal.TYPE_HELLO,
                        sessionId = broadcast.sessionId,
                        senderDeviceId = localDeviceId,
                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL }
                    )
                } else {
                    TempGuestControlSignal(
                        type = TempGuestControlSignal.TYPE_JOIN,
                        sessionId = broadcast.sessionId,
                        senderDeviceId = localDeviceId,
                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                        passcodeProofHex = currentGuestPasscodeProofHex
                    )
                }
                val initialBytes = PacketCodec.json.encodeToString(initialSignal).toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    sock.send(DatagramPacket(initialBytes, initialBytes.size, hostAddr, TEMP_CONTROL_UDP_PORT))
                }

                guestKeepaliveJob = scope.launch(Dispatchers.IO) {
                    while (isActive && _state.value.activeGuestSession?.sessionId == broadcast.sessionId) {
                        delay(GUEST_KEEPALIVE_MS)
                        if (broadcast.requiresPasscode && currentGuestPasscodeProofHex.isBlank()) {
                            val hello = TempGuestControlSignal(
                                type = TempGuestControlSignal.TYPE_HELLO,
                                sessionId = broadcast.sessionId,
                                senderDeviceId = localDeviceId,
                                senderName = localDeviceNameProvider().ifBlank { Build.MODEL }
                            )
                            val hb = PacketCodec.json.encodeToString(hello).toByteArray(StandardCharsets.UTF_8)
                            runCatching { sock.send(DatagramPacket(hb, hb.size, hostAddr, TEMP_CONTROL_UDP_PORT)) }
                        } else {
                            val ping = TempGuestControlSignal(
                                type = TempGuestControlSignal.TYPE_PING,
                                sessionId = broadcast.sessionId,
                                senderDeviceId = localDeviceId,
                                senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                passcodeProofHex = currentGuestPasscodeProofHex
                            )
                            val pingBytes = PacketCodec.json.encodeToString(ping).toByteArray(StandardCharsets.UTF_8)
                            runCatching {
                                sock.send(DatagramPacket(pingBytes, pingBytes.size, hostAddr, TEMP_CONTROL_UDP_PORT))
                            }
                        }
                    }
                }

                val buf = ByteArray(16_384)
                while (isActive && _state.value.activeGuestSession?.sessionId == broadcast.sessionId) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val sourceIp = CanonicalPeerResolver.normalizeClientIp(pkt.address?.hostAddress)
                        val expectedHostIp = CanonicalPeerResolver.normalizeClientIp(broadcast.hostIp)
                        if (expectedHostIp.isNotBlank() && sourceIp != expectedHostIp) continue
                        val jsonText = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                        val signal = runCatching {
                            PacketCodec.json.decodeFromString<TempGuestControlSignal>(jsonText)
                        }.getOrNull() ?: continue
                        if (signal.magic != TempGuestControlSignal.MAGIC ||
                            signal.sessionId != broadcast.sessionId
                        ) {
                            continue
                        }
                        when (signal.type) {
                            TempGuestControlSignal.TYPE_AUTH_CHALLENGE -> {
                                if (pendingGuestPasscode.isNotBlank() &&
                                    signal.passcodeSalt.isNotBlank() &&
                                    signal.challengeNonceHex.isNotBlank()
                                ) {
                                    val derived = PasswordStreamCrypto.deriveStreamKey(
                                        passcode = pendingGuestPasscode,
                                        saltHex = signal.passcodeSalt,
                                        sessionId = broadcast.sessionId
                                    )
                                    val proof = PasswordStreamCrypto.computeChallengeProofHex(
                                        derivedKey = derived,
                                        sessionId = broadcast.sessionId,
                                        challengeNonceHex = signal.challengeNonceHex,
                                        senderDeviceId = localDeviceId
                                    )
                                    currentGuestStreamKey = derived
                                    currentGuestPasscodeProofHex = proof
                                    val joinAfterChallenge = TempGuestControlSignal(
                                        type = TempGuestControlSignal.TYPE_JOIN,
                                        sessionId = broadcast.sessionId,
                                        senderDeviceId = localDeviceId,
                                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                        passcodeProofHex = proof
                                    )
                                    val jb = PacketCodec.json.encodeToString(joinAfterChallenge).toByteArray(StandardCharsets.UTF_8)
                                    runCatching { sock.send(DatagramPacket(jb, jb.size, hostAddr, TEMP_CONTROL_UDP_PORT)) }
                                    onProgress(com.omni.bridge.ConnectAttemptStage.AUTH_VERIFY, "Challenge answered — waiting for Host")
                                }
                            }
                            TempGuestControlSignal.TYPE_WELCOME -> {
                                var resolvedGrant = signal.tempStreamGrant
                                var resolvedUrl = ""
                                if (signal.encryptedPayloadBase64.isNotBlank()) {
                                    val gKey = currentGuestStreamKey
                                    if (gKey != null) {
                                        val plain = PasswordStreamCrypto.openEnvelopeBase64(
                                            derivedKey = gKey,
                                            sessionId = broadcast.sessionId,
                                            aadContext = "temp-welcome",
                                            sealedBase64 = signal.encryptedPayloadBase64
                                        )
                                        if (plain != null) {
                                            runCatching {
                                                val obj = org.json.JSONObject(String(plain, StandardCharsets.UTF_8))
                                                resolvedGrant = obj.optString("tempStreamGrant", resolvedGrant)
                                                resolvedUrl = obj.optString("quickShareUrl", "")
                                            }
                                        }
                                    }
                                }
                                if (resolvedGrant.isNotBlank() || resolvedUrl.isNotBlank()) {
                                    onProgress(com.omni.bridge.ConnectAttemptStage.CONNECTED, "Connected to ${broadcast.senderName}")
                                    _state.update { st ->
                                        val cur = st.activeGuestSession
                                        if (cur?.sessionId == broadcast.sessionId) {
                                            st.copy(
                                                activeGuestSession = cur.copy(
                                                    hostDeviceId = signal.hostDeviceId.ifBlank { cur.hostDeviceId },
                                                    tempStreamGrant = resolvedGrant.ifBlank { cur.tempStreamGrant },
                                                    quickShareUrl = resolvedUrl.ifBlank { cur.quickShareUrl }
                                                )
                                            )
                                        } else st
                                    }
                                }
                            }
                            TempGuestControlSignal.TYPE_RELAY -> {
                                val payloadJson = if (signal.encryptedPayloadBase64.isNotBlank()) {
                                    val gKey = currentGuestStreamKey ?: continue
                                    val plain = PasswordStreamCrypto.openEnvelopeBase64(
                                        derivedKey = gKey,
                                        sessionId = broadcast.sessionId,
                                        aadContext = "temp-relay",
                                        sealedBase64 = signal.encryptedPayloadBase64
                                    ) ?: continue
                                    String(plain, StandardCharsets.UTF_8)
                                } else if (broadcast.requiresPasscode) {
                                    // Drop unencrypted relay packets when locked session is active
                                    continue
                                } else {
                                    signal.packetPayloadJson
                                }
                                val decoded = PacketCodec.decodePacket(payloadJson)
                                if (TempPrivacySandbox.isPacketAllowedForTempGuest(decoded)) {
                                    onAllowedControlPacketReceived(signal.senderDeviceId, decoded)
                                }
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Normal receive poll timeout
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Temp Guest control relay stopped: ${t.message}")
            } finally {
                guestKeepaliveJob?.cancel()
                guestKeepaliveJob = null
                runCatching { guestControlSocket?.close() }
                guestControlSocket = null
            }
        }
    }

    private fun sendGuestControlSignal(hostIp: String, signal: TempGuestControlSignal) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val bytes = PacketCodec.json.encodeToString(signal).toByteArray(StandardCharsets.UTF_8)
                DatagramSocket().use { sock ->
                    bindToActiveDirectNetworkIfNeeded(hostIp, sock)
                    sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(hostIp), TEMP_CONTROL_UDP_PORT))
                }
            }
        }
    }

    private fun startUdpReceiveLoop() {
        receiveJob?.cancel()
        receiveJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(TEMP_BEACON_UDP_PORT))
                    soTimeout = 3_000
                }
                receiveSocket = sock
                val buf = ByteArray(4096)
                while (isActive && _state.value.isReceiving) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val jsonText = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                        val beacon = runCatching {
                            PacketCodec.json.decodeFromString<TempNearbyBeaconPacket>(jsonText)
                        }.getOrNull() ?: continue
                        if (beacon.magic != TempNearbyBeaconPacket.MAGIC_HEADER) continue
                        if (beacon.senderDeviceId.equals(localDeviceId, ignoreCase = true)) continue
                        val resolvedIp = CanonicalPeerResolver.normalizeClientIp(
                            pkt.address?.hostAddress?.takeIf { it.isNotBlank() } ?: beacon.hostIp
                        )
                        val item = DiscoveredTempBroadcast(
                            sessionId = beacon.sessionId,
                            senderDeviceId = beacon.senderDeviceId,
                            senderName = beacon.senderName.ifBlank { resolvedIp.ifBlank { "Nearby Device" } },
                            kind = beacon.kind,
                            title = beacon.title.ifBlank { beacon.kind.label },
                            hostIp = resolvedIp,
                            controlPort = beacon.controlPort,
                            audioUdpPort = if (beacon.audioUdpPort > 0) beacon.audioUdpPort else MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
                            quickShareUrl = beacon.quickShareUrl,
                            hostCertFingerprint = beacon.hostCertFingerprint,
                            requiresPasscode = beacon.requiresPasscode,
                            passcodeSalt = beacon.passcodeSalt,
                            passcodeDigestHex = beacon.passcodeDigestHex,
                            challengeNonceHex = beacon.challengeNonceHex,
                            memberCount = beacon.memberCount.coerceAtLeast(1),
                            sourceChannel = "LAN",
                            lastSeenMs = System.currentTimeMillis(),
                            rssiDbm = -48
                        )
                        upsertDiscoveredBroadcast(item)
                    } catch (_: java.net.SocketTimeoutException) {
                        // Normal receive poll timeout
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Temp UDP receive loop ended: ${t.message}")
            } finally {
                runCatching { receiveSocket?.close() }
                receiveSocket = null
            }
        }
    }

    private fun startStalePruneLoop() {
        pruneJob?.cancel()
        pruneJob = scope.launch(Dispatchers.IO) {
            while (isActive && _state.value.isReceiving) {
                delay(4_000L)
                val cutoff = System.currentTimeMillis() - STALE_BEACON_TTL_MS
                val removed = discoveredMap.entries.removeIf { it.value.lastSeenMs < cutoff }
                if (removed) {
                    publishDiscoveredList()
                }
            }
        }
    }

    private fun publishDiscoveredList() {
        val sorted = discoveredMap.values.sortedByDescending { it.lastSeenMs }
        _state.update { it.copy(discoveredBroadcasts = sorted) }
    }

    private fun upsertDiscoveredBroadcast(incoming: DiscoveredTempBroadcast) {
        val matchingKey = discoveredMap.entries.firstOrNull { (key, existing) ->
            key == incoming.sessionId ||
                ((incoming.sessionId.isBlank() || existing.sessionId.isBlank()) &&
                    existing.senderDeviceId.isNotBlank() &&
                    incoming.senderDeviceId.isNotBlank() &&
                    existing.senderDeviceId.equals(incoming.senderDeviceId, ignoreCase = true) &&
                    existing.kind == incoming.kind)
        }?.key
        val existing = matchingKey?.let { discoveredMap[it] }
        val merged = mergeDiscoveredBroadcast(existing, incoming)
        val canonicalKey = merged.sessionId
        if (matchingKey != null && matchingKey != canonicalKey) {
            discoveredMap.remove(matchingKey)
        }
        val isNew = existing == null
        discoveredMap[canonicalKey] = merged
        publishDiscoveredList()
        if (isNew && notifiedSessionIds.add(canonicalKey)) {
            postBroadcastAvailableNotification(merged)
        }
    }

    private fun startWifiDirectTempAdvertising(
        sessionId: String,
        kind: TempBroadcastKind,
        title: String,
        locked: Boolean
    ) {
        val wfd = wifiDirectTransport ?: return
        wfd.start()
        registerTempDnsSdRecord(sessionId, kind, title, locked, currentWifiDirectSsid, currentWifiDirectPassphrase)
        wfd.createGroupWithCredentials { ssid, pass, goIp ->
            if (!_state.value.isBroadcasting || _state.value.activeSessionId != sessionId) return@createGroupWithCredentials
            currentWifiDirectSsid = ssid
            currentWifiDirectPassphrase = pass
            registerTempDnsSdRecord(
                sessionId = sessionId,
                kind = _state.value.broadcastKind,
                title = _state.value.broadcastTitle,
                locked = _state.value.passcodeEnabled,
                ssid = ssid,
                passphrase = pass,
                fallbackHostIp = goIp
            )
        }
    }

    private fun registerTempDnsSdRecord(
        sessionId: String,
        kind: TempBroadcastKind,
        title: String,
        locked: Boolean,
        ssid: String,
        passphrase: String,
        fallbackHostIp: String = ""
    ) {
        val wfd = wifiDirectTransport ?: return
        val hostIp = if (ssid.isNotBlank() && fallbackHostIp.isNotBlank()) {
            fallbackHostIp
        } else {
            localIpv4Provider().trim().ifBlank { fallbackHostIp.ifBlank { resolvePrimaryIpv4() } }
        }
        wfd.registerTempNearbyDnsSdService(
            sessionId = sessionId,
            kindName = kind.name,
            senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
            hostIp = hostIp,
            directSsid = ssid,
            directPassphrase = passphrase,
            passcodeRequired = locked,
            passcodeHash = "",
            httpPort = RemoteFileAndStreamServer.HTTP_PORT,
            audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
            mediaTitle = title,
            senderDeviceId = localDeviceId
        )
    }

    private fun startWifiDirectTempDiscovery() {
        val wfd = wifiDirectTransport ?: return
        wifiDirectCollectorJob?.cancel()
        wifiDirectRefreshJob?.cancel()
        wfd.start()
        wifiDirectCollectorJob = scope.launch(Dispatchers.IO) {
            wfd.discoveredTempBroadcasts.collect { records ->
                if (!_state.value.isReceiving) return@collect
                records.forEach { rec ->
                    val parsedKind = runCatching { TempBroadcastKind.valueOf(rec.kindName) }
                        .getOrDefault(TempBroadcastKind.AUDIO_SHARE)
                    val resolvedIp = rec.hostIp.ifBlank { if (rec.directSsid.isNotBlank()) "192.168.49.1" else "" }
                    val resolvedSenderId = rec.senderDeviceId.ifBlank { rec.sessionId }
                    canonicalPeerResolver?.registerAliases(
                        canonicalDeviceId = resolvedSenderId,
                        wifiDirectMac = rec.peerAddress,
                        ipAddress = resolvedIp
                    )
                    val item = DiscoveredTempBroadcast(
                        sessionId = rec.sessionId,
                        senderDeviceId = resolvedSenderId,
                        senderName = rec.senderName.ifBlank { "Nearby Device" },
                        kind = parsedKind,
                        title = rec.mediaTitle.ifBlank { parsedKind.label },
                        hostIp = resolvedIp,
                        controlPort = TEMP_CONTROL_UDP_PORT,
                        audioUdpPort = if (rec.audioUdpPort > 0) rec.audioUdpPort else MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
                        quickShareUrl = "",
                        requiresPasscode = rec.passcodeRequired,
                        passcodeSalt = "",
                        passcodeDigestHex = rec.passcodeHash,
                        memberCount = 1,
                        sourceChannel = "Wi-Fi Direct",
                        lastSeenMs = rec.lastSeenEpochMs,
                        wifiDirectSsid = rec.directSsid,
                        wifiDirectPassphrase = rec.directPassphrase,
                        wifiDirectPeerAddress = rec.peerAddress
                    )
                    upsertDiscoveredBroadcast(item)
                }
            }
        }
        wifiDirectRefreshJob = scope.launch(Dispatchers.IO) {
            while (isActive && _state.value.isReceiving) {
                wfd.discoverPeers()
                delay(WIFI_DIRECT_DISCOVERY_REFRESH_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleTempAdvertising(kind: TempBroadcastKind, locked: Boolean) {
        if (!hasBleAdvertisePermission()) return
        runCatching {
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter?.isEnabled != true) return
            val adv = adapter.bluetoothLeAdvertiser ?: return
            stopBleTempAdvertising()
            bleAdvertiser = adv
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .build()
            val shortName = localDeviceNameProvider().take(8).toByteArray(StandardCharsets.UTF_8)
            val serviceData = ByteArray(2 + shortName.size).apply {
                this[0] = kind.ordinal.toByte()
                this[1] = if (locked) 1 else 0
                shortName.copyInto(this, destinationOffset = 2)
            }
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(TEMP_BLE_SERVICE_UUID))
                .addServiceData(ParcelUuid(TEMP_BLE_SERVICE_UUID), serviceData)
                .build()
            val cb = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                    discoveryArbiter?.updateBleAdvertiseHealth(supported = true, permissionGranted = true, error = null)
                }

                override fun onStartFailure(errorCode: Int) {
                    Log.w(TAG, "BLE temp advertise skipped: code=$errorCode")
                    if (errorCode == ADVERTISE_FAILED_TOO_MANY_ADVERTISERS && !hasSwappedBleForQuickShare) {
                        hasSwappedBleForQuickShare = true
                        val yielded = discoveryArbiter?.yieldBleSlotToQuickShare() == true
                        if (yielded) {
                            scope.launch(Dispatchers.Main) {
                                delay(120L)
                                if (_state.value.isBroadcasting) {
                                    startBleTempAdvertising(kind, locked)
                                }
                            }
                            return
                        }
                    }
                    discoveryArbiter?.updateBleAdvertiseHealth(
                        supported = errorCode != ADVERTISE_FAILED_FEATURE_UNSUPPORTED,
                        permissionGranted = hasBleAdvertisePermission(),
                        error = "Quick Share BLE unavailable (code $errorCode)"
                    )
                }
            }
            bleAdvertiseCallback = cb
            adv.startAdvertising(settings, data, cb)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleTempAdvertising() {
        val adv = bleAdvertiser
        val cb = bleAdvertiseCallback
        bleAdvertiser = null
        bleAdvertiseCallback = null
        if (adv != null && cb != null && hasBleAdvertisePermission()) {
            runCatching { adv.stopAdvertising(cb) }
        }
        if (hasSwappedBleForQuickShare) {
            hasSwappedBleForQuickShare = false
            discoveryArbiter?.releaseBleSlotFromQuickShare()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleTempScanning() {
        if (!hasBleScanPermission()) return
        runCatching {
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter?.isEnabled != true) return
            val scanner = adapter.bluetoothLeScanner ?: return
            stopBleTempScanning()
            bleScanner = scanner
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(TEMP_BLE_SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val data = result.scanRecord?.getServiceData(ParcelUuid(TEMP_BLE_SERVICE_UUID)) ?: return
                    if (data.size < 2) return
                    val kindIdx = (data[0].toInt() and 0xFF).coerceIn(0, TempBroadcastKind.entries.lastIndex)
                    val kind = TempBroadcastKind.entries[kindIdx]
                    val locked = data[1].toInt() != 0
                    val nameBytes = if (data.size > 2) data.copyOfRange(2, data.size) else ByteArray(0)
                    val senderName = String(nameBytes, StandardCharsets.UTF_8).trim().ifBlank { "Nearby Device" }
                    val bleKey = "ble-${result.device?.address ?: senderName}"
                    val item = DiscoveredTempBroadcast(
                        sessionId = bleKey,
                        senderDeviceId = bleKey,
                        senderName = senderName,
                        kind = kind,
                        title = kind.label,
                        hostIp = "",
                        controlPort = TEMP_CONTROL_UDP_PORT,
                        audioUdpPort = MultiSpeakerAudioEngine.UDP_AUDIO_PORT,
                        quickShareUrl = "",
                        requiresPasscode = locked,
                        passcodeSalt = "",
                        passcodeDigestHex = "",
                        memberCount = 1,
                        sourceChannel = "BLE",
                        lastSeenMs = System.currentTimeMillis(),
                        rssiDbm = result.rssi
                    )
                    upsertDiscoveredBroadcast(item)
                }
            }
            bleScanCallback = cb
            scanner.startScan(listOf(filter), settings, cb)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleTempScanning() {
        val scanner = bleScanner
        val cb = bleScanCallback
        bleScanner = null
        bleScanCallback = null
        if (scanner != null && cb != null && hasBleScanPermission()) {
            runCatching { scanner.stopScan(cb) }
        }
    }

    private fun hasBleAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun postBroadcastAvailableNotification(item: DiscoveredTempBroadcast) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    TEMP_NOTIFICATION_CHANNEL_ID,
                    "Nearby Broadcasts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when an opt-in nearby Studio or Quick Share broadcast is detected"
                }
                nm.createNotificationChannel(channel)
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_TEMP_BROADCAST_KIND, item.kind.name)
            }
            val pending = PendingIntent.getActivity(
                context,
                TEMP_NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val lockTag = if (item.requiresPasscode) " · Passcode" else ""
            val notif = NotificationCompat.Builder(context, TEMP_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_graphic_eq)
                .setContentTitle("${item.kind.label} Available")
                .setContentText("${item.senderName} · ${item.title}$lockTag")
                .setColor(NotificationThemeResolver.resolveAccentArgb(context))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            nm.notify(TEMP_NOTIFICATION_ID, notif)
        }
    }

    private fun cancelAvailableNotification() {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(TEMP_NOTIFICATION_ID)
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                iface.interfaceAddresses.forEach { ia ->
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) {
                        result.add(bcast)
                    }
                }
            }
        }
        return result.toList()
    }

    private fun resolvePrimaryIpv4(): String {
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (ip.isNotBlank() && !ip.startsWith("127.")) return ip
                    }
                }
            }
        }
        return ""
    }

    companion object {
        private const val TAG = "TempNearbyBroadcast"
        const val TEMP_BEACON_UDP_PORT = 45991
        const val TEMP_CONTROL_UDP_PORT = 45992
        const val BEACON_INTERVAL_MS = 2_500L
        const val STALE_BEACON_TTL_MS = 18_000L
        const val WIFI_DIRECT_DISCOVERY_REFRESH_MS = 12_000L
        const val GUEST_KEEPALIVE_MS = 15_000L
        const val GUEST_TTL_MS = 60_000L
        const val IDLE_AUTO_OFF_MS = 30L * 60L * 1000L
        const val TEMP_NOTIFICATION_CHANNEL_ID = "bridge_temp_nearby_broadcasts"
        const val TEMP_NOTIFICATION_ID = 4912
        const val EXTRA_OPEN_TEMP_BROADCAST_KIND = "extra_open_temp_broadcast_kind"
        val TEMP_BLE_SERVICE_UUID: UUID = UUID.fromString("0000B81D-0000-1000-8000-00805F9B34FB")

        internal fun mergeDiscoveredBroadcast(
            existing: DiscoveredTempBroadcast?,
            incoming: DiscoveredTempBroadcast
        ): DiscoveredTempBroadcast {
            if (existing == null) return incoming
            val preferIncomingId = !incoming.sessionId.startsWith("ble-") || existing.sessionId.startsWith("ble-")
            val canonicalSessionId = if (preferIncomingId) incoming.sessionId else existing.sessionId
            val canonicalSenderId = if (!incoming.senderDeviceId.startsWith("ble-") || existing.senderDeviceId.startsWith("ble-")) {
                incoming.senderDeviceId
            } else {
                existing.senderDeviceId
            }
            val mergedChannels = (existing.sourceChannel.split(" · ") + incoming.sourceChannel.split(" · "))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(" · ")
            val mergedIp = when {
                incoming.hostIp.isNotBlank() && !incoming.hostIp.startsWith("192.168.49.") -> incoming.hostIp
                existing.hostIp.isNotBlank() && !existing.hostIp.startsWith("192.168.49.") -> existing.hostIp
                incoming.hostIp.isNotBlank() -> incoming.hostIp
                else -> existing.hostIp
            }
            val mergedTitle = when {
                incoming.title.isNotBlank() && incoming.title != incoming.kind.label -> incoming.title
                existing.title.isNotBlank() && existing.title != existing.kind.label -> existing.title
                else -> incoming.title.ifBlank { existing.title }
            }
            val existingIsGeneric = existing.senderName.isBlank() || existing.senderName == "Nearby Device"
            val incomingIsGeneric = incoming.senderName.isBlank() || incoming.senderName == "Nearby Device"
            val mergedName = when {
                !incomingIsGeneric && (existingIsGeneric || incoming.senderName.length >= existing.senderName.length) -> incoming.senderName
                !existingIsGeneric -> existing.senderName
                else -> incoming.senderName.ifBlank { existing.senderName }
            }
            return existing.copy(
                sessionId = canonicalSessionId,
                senderDeviceId = canonicalSenderId,
                senderName = mergedName,
                kind = incoming.kind,
                title = mergedTitle,
                hostIp = mergedIp,
                controlPort = if (incoming.controlPort > 0) incoming.controlPort else existing.controlPort,
                audioUdpPort = if (incoming.audioUdpPort == MultiSpeakerAudioEngine.UDP_AUDIO_PORT) {
                    incoming.audioUdpPort
                } else {
                    existing.audioUdpPort.takeIf { it > 0 } ?: MultiSpeakerAudioEngine.UDP_AUDIO_PORT
                },
                quickShareUrl = incoming.quickShareUrl.ifBlank { existing.quickShareUrl },
                hostCertFingerprint = incoming.hostCertFingerprint.ifBlank { existing.hostCertFingerprint },
                requiresPasscode = incoming.requiresPasscode || existing.requiresPasscode,
                passcodeSalt = incoming.passcodeSalt.ifBlank { existing.passcodeSalt },
                passcodeDigestHex = incoming.passcodeDigestHex.ifBlank { existing.passcodeDigestHex },
                challengeNonceHex = incoming.challengeNonceHex.ifBlank { existing.challengeNonceHex },
                memberCount = maxOf(existing.memberCount, incoming.memberCount),
                sourceChannel = mergedChannels,
                lastSeenMs = maxOf(existing.lastSeenMs, incoming.lastSeenMs),
                rssiDbm = maxOf(existing.rssiDbm, incoming.rssiDbm),
                wifiDirectSsid = incoming.wifiDirectSsid.ifBlank { existing.wifiDirectSsid },
                wifiDirectPassphrase = incoming.wifiDirectPassphrase.ifBlank { existing.wifiDirectPassphrase },
                wifiDirectPeerAddress = incoming.wifiDirectPeerAddress.ifBlank { existing.wifiDirectPeerAddress }
            )
        }
    }
}
