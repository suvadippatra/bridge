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
import com.omni.bridge.PacketCodec
import com.omni.bridge.R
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
    QUICK_SHARE("Quick Share")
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
    val packetPayloadJson: String = ""
) {
    companion object {
        const val MAGIC = "BRIDGE_TEMP_CTRL_V1"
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
    val memberCount: Int,
    val sourceChannel: String,
    val lastSeenMs: Long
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
    private val onPinTempHostCert: (hostId: String, hostName: String, certFp: String) -> Unit = { _, _, _ -> },
    private val onAllowedControlPacketReceived: (senderDeviceId: String, packet: ControlPacket) -> Unit = { _, _ -> }
) {
    private data class VerifiedTempGuest(
        val deviceId: String,
        val ipAddress: String,
        val lastSeenMs: Long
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

    private var bleAdvertiser: BluetoothLeAdvertiser? = null
    private var bleAdvertiseCallback: AdvertiseCallback? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bleScanCallback: ScanCallback? = null

    @Volatile
    private var currentSalt: String = ""
    @Volatile
    private var currentDigestHex: String = ""
    @Volatile
    private var currentStreamGrant: String = ""
    @Volatile
    private var currentGuestPasscodeProofHex: String = ""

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
        val sessionId = "temp-${localDeviceId.take(8)}-${System.currentTimeMillis() and 0xFFFFF}"
        currentSalt = if (locked) TempBroadcastPasscodeVerifier.generateSaltHex() else ""
        currentDigestHex = if (locked) {
            TempBroadcastPasscodeVerifier.computeDigestHex(currentSalt, cleanPasscode)
        } else {
            ""
        }
        currentStreamGrant = TempBroadcastPasscodeVerifier.generateSaltHex() + TempBroadcastPasscodeVerifier.generateSaltHex()
        verifiedGuestsByIp.clear()

        _state.update {
            it.copy(
                isBroadcasting = true,
                broadcastKind = kind,
                broadcastTitle = title.trim().ifBlank { kind.label },
                passcodeEnabled = locked,
                passcode = cleanPasscode,
                activeSessionId = sessionId,
                connectedGuestCount = 0,
                statusNote = if (locked) "Broadcasting ${kind.label} (Locked)" else "Broadcasting ${kind.label}"
            )
        }

        startHostControlRelayLoop()
        startUdpBroadcastLoop()
        startBleTempAdvertising(kind, locked)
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
    }

    fun stopBroadcast() {
        broadcastJob?.cancel()
        broadcastJob = null
        hostControlJob?.cancel()
        hostControlJob = null
        runCatching { hostControlSocket?.close() }
        hostControlSocket = null
        stopBleTempAdvertising()
        currentSalt = ""
        currentDigestHex = ""
        currentStreamGrant = ""
        verifiedGuestsByIp.clear()
        _state.update {
            it.copy(
                isBroadcasting = false,
                activeSessionId = "",
                connectedGuestCount = 0,
                statusNote = if (it.isReceiving) "Listening for nearby broadcasts" else ""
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
                    statusNote = "Listening for nearby broadcasts"
                )
            }
            startUdpReceiveLoop()
            startBleTempScanning()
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
        enteredPasscode: String = ""
    ): Result<ActiveTempGuestSession> {
        if (broadcast.requiresPasscode) {
            val valid = TempBroadcastPasscodeVerifier.verify(
                candidatePasscode = enteredPasscode,
                salt = broadcast.passcodeSalt,
                expectedDigestHex = broadcast.passcodeDigestHex
            )
            if (!valid) {
                return Result.failure(IllegalArgumentException("Incorrect passcode"))
            }
        }
        currentGuestPasscodeProofHex = if (broadcast.requiresPasscode) {
            TempBroadcastPasscodeVerifier.computeDigestHex(broadcast.passcodeSalt, enteredPasscode)
        } else {
            ""
        }
        if (broadcast.hostCertFingerprint.isNotBlank()) {
            runCatching {
                onPinTempHostCert(broadcast.senderDeviceId, broadcast.senderName, broadcast.hostCertFingerprint)
            }
        }
        val guest = ActiveTempGuestSession(
            sessionId = broadcast.sessionId,
            hostDeviceId = broadcast.senderDeviceId,
            hostName = broadcast.senderName,
            hostIp = broadcast.hostIp,
            kind = broadcast.kind,
            title = broadcast.title,
            quickShareUrl = broadcast.quickShareUrl
        )
        _state.update {
            it.copy(
                activeGuestSession = guest,
                statusNote = "Joined ${broadcast.senderName} (${broadcast.kind.label})"
            )
        }
        cancelAvailableNotification()
        if (broadcast.hostIp.isNotBlank()) {
            startGuestControlRelayLoop(broadcast)
        }
        return Result.success(guest)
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
        guestKeepaliveJob?.cancel()
        guestKeepaliveJob = null
        guestControlJob?.cancel()
        guestControlJob = null
        runCatching { guestControlSocket?.close() }
        guestControlSocket = null
        currentGuestPasscodeProofHex = ""
        _state.update {
            it.copy(
                activeGuestSession = null,
                statusNote = if (it.isReceiving) "Listening for nearby broadcasts" else ""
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
        val signal = TempGuestControlSignal(
            type = TempGuestControlSignal.TYPE_RELAY,
            sessionId = snapshot.activeSessionId,
            senderDeviceId = localDeviceId,
            senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
            packetPayloadJson = encodedPacket
        )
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
        val packet = PacketCodec.decodePacket(signal.packetPayloadJson)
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
                    val hostIp = localIpv4Provider().trim().ifBlank { resolvePrimaryIpv4() }
                    val beacon = TempNearbyBeaconPacket(
                        sessionId = snapshot.activeSessionId,
                        senderDeviceId = localDeviceId,
                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                        kind = snapshot.broadcastKind,
                        title = snapshot.broadcastTitle,
                        hostIp = hostIp,
                        controlPort = TEMP_CONTROL_UDP_PORT,
                        audioUdpPort = 45456,
                        quickShareUrl = if (snapshot.broadcastKind == TempBroadcastKind.QUICK_SHARE) {
                            quickShareUrlProvider()
                        } else {
                            ""
                        },
                        hostCertFingerprint = localCertFingerprintProvider(),
                        requiresPasscode = snapshot.passcodeEnabled,
                        passcodeSalt = currentSalt,
                        passcodeDigestHex = currentDigestHex,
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
                            TempGuestControlSignal.TYPE_JOIN, TempGuestControlSignal.TYPE_PING -> {
                                val authOk = !snapshot.passcodeEnabled || (
                                    currentDigestHex.isNotBlank() &&
                                        MessageDigest.isEqual(
                                            signal.passcodeProofHex.lowercase().toByteArray(StandardCharsets.UTF_8),
                                            currentDigestHex.lowercase().toByteArray(StandardCharsets.UTF_8)
                                        )
                                    )
                                if (!authOk) continue
                                verifiedGuestsByIp[senderIp] = VerifiedTempGuest(
                                    deviceId = signal.senderDeviceId,
                                    ipAddress = senderIp,
                                    lastSeenMs = System.currentTimeMillis()
                                )
                                _state.update { it.copy(connectedGuestCount = verifiedGuestsByIp.size) }
                                if (signal.type == TempGuestControlSignal.TYPE_JOIN) {
                                    val welcome = TempGuestControlSignal(
                                        type = TempGuestControlSignal.TYPE_WELCOME,
                                        sessionId = snapshot.activeSessionId,
                                        senderDeviceId = localDeviceId,
                                        senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                                        tempStreamGrant = currentStreamGrant
                                    )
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

    private fun startGuestControlRelayLoop(broadcast: DiscoveredTempBroadcast) {
        guestControlJob?.cancel()
        guestKeepaliveJob?.cancel()
        runCatching { guestControlSocket?.close() }
        guestControlJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket().apply { soTimeout = 3_000 }
                guestControlSocket = sock
                val hostAddr = InetAddress.getByName(broadcast.hostIp)
                val joinSignal = TempGuestControlSignal(
                    type = TempGuestControlSignal.TYPE_JOIN,
                    sessionId = broadcast.sessionId,
                    senderDeviceId = localDeviceId,
                    senderName = localDeviceNameProvider().ifBlank { Build.MODEL },
                    passcodeProofHex = currentGuestPasscodeProofHex
                )
                val joinBytes = PacketCodec.json.encodeToString(joinSignal).toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    sock.send(DatagramPacket(joinBytes, joinBytes.size, hostAddr, TEMP_CONTROL_UDP_PORT))
                }

                guestKeepaliveJob = scope.launch(Dispatchers.IO) {
                    while (isActive && _state.value.activeGuestSession?.sessionId == broadcast.sessionId) {
                        delay(GUEST_KEEPALIVE_MS)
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

                val buf = ByteArray(16_384)
                while (isActive && _state.value.activeGuestSession?.sessionId == broadcast.sessionId) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val sourceIp = pkt.address?.hostAddress.orEmpty()
                        if (broadcast.hostIp.isNotBlank() && sourceIp != broadcast.hostIp) continue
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
                            TempGuestControlSignal.TYPE_WELCOME -> {
                                if (signal.tempStreamGrant.isNotBlank()) {
                                    _state.update { st ->
                                        val cur = st.activeGuestSession
                                        if (cur?.sessionId == broadcast.sessionId) {
                                            st.copy(activeGuestSession = cur.copy(tempStreamGrant = signal.tempStreamGrant))
                                        } else st
                                    }
                                }
                            }
                            TempGuestControlSignal.TYPE_RELAY -> {
                                val decoded = PacketCodec.decodePacket(signal.packetPayloadJson)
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
                        val resolvedIp = beacon.hostIp.ifBlank { pkt.address?.hostAddress.orEmpty() }
                        val item = DiscoveredTempBroadcast(
                            sessionId = beacon.sessionId,
                            senderDeviceId = beacon.senderDeviceId,
                            senderName = beacon.senderName.ifBlank { resolvedIp.ifBlank { "Nearby Device" } },
                            kind = beacon.kind,
                            title = beacon.title.ifBlank { beacon.kind.label },
                            hostIp = resolvedIp,
                            controlPort = beacon.controlPort,
                            audioUdpPort = beacon.audioUdpPort,
                            quickShareUrl = beacon.quickShareUrl,
                            hostCertFingerprint = beacon.hostCertFingerprint,
                            requiresPasscode = beacon.requiresPasscode,
                            passcodeSalt = beacon.passcodeSalt,
                            passcodeDigestHex = beacon.passcodeDigestHex,
                            memberCount = beacon.memberCount.coerceAtLeast(1),
                            sourceChannel = "Wi-Fi",
                            lastSeenMs = System.currentTimeMillis()
                        )
                        val isNew = !discoveredMap.containsKey(item.sessionId)
                        discoveredMap[item.sessionId] = item
                        publishDiscoveredList()
                        if (isNew && notifiedSessionIds.add(item.sessionId)) {
                            postBroadcastAvailableNotification(item)
                        }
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
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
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
                override fun onStartFailure(errorCode: Int) {
                    Log.w(TAG, "BLE temp advertise skipped: code=$errorCode")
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
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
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
                    // Prefer LAN UDP entry if same sender is already discovered over Wi-Fi
                    val alreadyOnWifi = discoveredMap.values.any {
                        it.sourceChannel == "Wi-Fi" && it.senderName.startsWith(senderName, ignoreCase = true)
                    }
                    if (!alreadyOnWifi) {
                        val item = DiscoveredTempBroadcast(
                            sessionId = bleKey,
                            senderDeviceId = bleKey,
                            senderName = senderName,
                            kind = kind,
                            title = kind.label,
                            hostIp = "",
                            controlPort = 45454,
                            audioUdpPort = 45455,
                            quickShareUrl = "",
                            requiresPasscode = locked,
                            passcodeSalt = "",
                            passcodeDigestHex = "",
                            memberCount = 1,
                            sourceChannel = "Bluetooth",
                            lastSeenMs = System.currentTimeMillis()
                        )
                        val isNew = !discoveredMap.containsKey(bleKey)
                        discoveredMap[bleKey] = item
                        publishDiscoveredList()
                        if (isNew && notifiedSessionIds.add(bleKey)) {
                            postBroadcastAvailableNotification(item)
                        }
                    }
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
        const val STALE_BEACON_TTL_MS = 12_000L
        const val GUEST_KEEPALIVE_MS = 15_000L
        const val GUEST_TTL_MS = 60_000L
        const val IDLE_AUTO_OFF_MS = 30L * 60L * 1000L
        const val TEMP_NOTIFICATION_CHANNEL_ID = "bridge_temp_nearby_broadcasts"
        const val TEMP_NOTIFICATION_ID = 4912
        const val EXTRA_OPEN_TEMP_BROADCAST_KIND = "extra_open_temp_broadcast_kind"
        val TEMP_BLE_SERVICE_UUID: UUID = UUID.fromString("0000B81D-0000-1000-8000-00805F9B34FB")
    }
}
