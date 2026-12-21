package com.omni.bridge

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Supported peer-to-peer transport layers ordered by link capability / power profile.
 */
@Serializable
enum class TransportType {
    NONE,
    BLUETOOTH_RFCOMM,
    BLE_GATT,
    WIFI_DIRECT,
    LAN_MDNS,
    HOTSPOT_AP
}

@Serializable
enum class HotspotBand(val label: String) {
    BAND_5GHZ("5 GHz"),
    BAND_2_4GHZ("2.4 GHz"),
    BAND_AUTO("Auto")
}

/**
 * Operating topology mode for Bridge.
 */
@Serializable
enum class TopologyMode(val label: String) {
    HOST("Host"),
    RECEIVER("Receiver"),
    SIMULTANEOUS("Simultaneous")
}

/**
 * 3-stage connection lifecycle state surfaced in the Devices UI:
 * - IDLE: No scan or connection in progress.
 * - SEARCHING: Active BLE / Wi-Fi Direct / LAN scan for opposite-role Bridge peers.
 * - VERIFYING: Transport socket opened; waiting for 6-digit verification code confirmation or token validation.
 * - CONNECTED: Verified, encrypted/authenticated session active with live telemetry.
 */
@Serializable
enum class ConnectionLifecycleState(val label: String) {
    IDLE("Idle"),
    SEARCHING("Searching"),
    VERIFYING("Verifying"),
    CONNECTED("Connected")
}

/**
 * Transport mode encoded in a Bridge QR code.
 */
@Serializable
enum class QrTransportMode(val label: String) {
    WIFI("Wi-Fi / Direct"),
    BLUETOOTH("Bluetooth")
}

/**
 * Per-peer feature access switches enforced by both transport handlers and remote HTTP endpoints.
 */
@Serializable
enum class PeerAccessPermission {
    CALLS,
    CONTACTS,
    SMS,
    FILES
}

@Serializable
data class PeerAccessPermissions(
    val allowCalls: Boolean = true,
    val allowContacts: Boolean = true,
    val allowSms: Boolean = true,
    val allowFiles: Boolean = true
) {
    fun isAllowed(permission: PeerAccessPermission): Boolean = when (permission) {
        PeerAccessPermission.CALLS -> allowCalls
        PeerAccessPermission.CONTACTS -> allowContacts
        PeerAccessPermission.SMS -> allowSms
        PeerAccessPermission.FILES -> allowFiles
    }
}

@Serializable
enum class ConnectSessionKind {
    PERMANENT_PAIR,
    QUICK_SHARE
}

@Serializable
enum class ConnectAttemptStage(val label: String) {
    IDLE("Idle"),
    RESOLVING("Resolving"),
    JOINING_LINK("Joining link"),
    CONNECTING("Connecting"),
    AUTH_VERIFY("Verifying"),
    SYNCING("Syncing"),
    CONNECTED("Connected"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

@Serializable
data class ConnectAttemptState(
    val peerKey: String = "",
    val peerName: String = "",
    val transport: TransportType = TransportType.NONE,
    val sessionKind: ConnectSessionKind = ConnectSessionKind.PERMANENT_PAIR,
    val stage: ConnectAttemptStage = ConnectAttemptStage.IDLE,
    val detail: String = "",
    val errorReason: String? = null,
    val startedAtMs: Long = 0L,
    val stageStartedAtMs: Long = 0L
) {
    val isActive: Boolean
        get() = stage == ConnectAttemptStage.RESOLVING ||
            stage == ConnectAttemptStage.JOINING_LINK ||
            stage == ConnectAttemptStage.CONNECTING ||
            stage == ConnectAttemptStage.AUTH_VERIFY ||
            stage == ConnectAttemptStage.SYNCING
}

@Serializable
data class DiscoveryHealthStatus(
    val bleAdvertiseSupported: Boolean = true,
    val bleAdvertisePermissionGranted: Boolean = true,
    val bleAdvertiseError: String? = null,
    val isBtDiscoverable: Boolean = true,
    val nsdHealthy: Boolean = true,
    val nsdError: String? = null,
    val wifiDirectError: String? = null,
    val lastRefreshAtMs: Long = 0L
)

/**
 * Active 6-digit verification handshake session displayed on both initiator and responder devices.
 */
@Serializable
data class PendingPairingSession(
    val sessionId: String,
    val peerDeviceId: String,
    val peerDeviceName: String,
    val peerRole: TopologyMode = TopologyMode.RECEIVER,
    val transport: TransportType = TransportType.BLUETOOTH_RFCOMM,
    val verificationCode: String,
    val isIncoming: Boolean,
    val peerBtMac: String = "",
    val peerIpAddress: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Virtual speaker surround position for BeatSync / Dolby-style multi-device spatial audio.
 */
@Serializable
enum class SpeakerPosition(val shortLabel: String, val fullLabel: String) {
    STEREO("Full", "Full Stereo"),
    LEFT("L", "Left Channel"),
    CENTER("C", "Center Vocal"),
    RIGHT("R", "Right Channel"),
    SURROUND("S", "Surround Rear")
}

/**
 * Audio stream quality / bitrate selector for Studio broadcasts.
 */
@Serializable
enum class AudioQualityPreset(val label: String, val sampleRateHz: Int) {
    LOSSLESS_48KHZ("48 kHz Lossless Wi-Fi", 48_000),
    BALANCED_24KHZ("24 kHz Balanced Multi-Peer", 24_000),
    VOICE_BT_16KHZ("16 kHz Low-Data / Speech", 16_000)
}

/**
 * Acoustic EQ preset for BeatSync Spatial Mixer and Media3 AudioProcessor.
 */
@Serializable
enum class AudioEqPreset(val label: String) {
    FLAT("Flat Studio"),
    BASS_BOOST("Bass Boost"),
    CINEMA_DIALOGUE("Cinema Dialogue"),
    VOCAL_CLARITY("Vocal Clarity"),
    GAMING("Gaming")
}

/**
 * Audio Share transmission mode selectable on all Android versions.
 * Automatically defaults to [BLUETOOTH_SPEAKER] on Android 8 / 9 (API 26-28)
 * where AudioPlaybackCaptureConfiguration is unavailable.
 */
@Serializable
enum class AudioShareMode(val label: String) {
    SYSTEM_AUDIO("System Audio"),
    BLUETOOTH_SPEAKER("Bluetooth Speaker")
}

/**
 * Authentic thermal status level derived from OS PowerManager thermal API and battery temperature.
 */
@Serializable
enum class ThermalStatusLevel(val label: String) {
    NORMAL("Normal"),
    WARM("Warm"),
    HOT("Hot"),
    CRITICAL("Overheating")
}

/**
 * Standardized cross-device remote action types for silent peer-to-peer prompting.
 */
@Serializable
enum class RemoteActionType(val label: String) {
    STORAGE_PERMISSION("Storage Permission"),
    REMOTE_HOTSPOT("Hotspot Sharing"),
    NOTIFICATION_ACCESS("Notification Access"),
    ACCESSIBILITY_SERVICE("Remote Touch Control"),
    CAST_CONSENT("Screen Cast Consent"),
    UNSAVED_PEER_UPLOAD("Incoming File Approval")
}

/**
 * Per-device volume, channel assignment, and mute configuration within a Studio group.
 */
@Serializable
data class SpeakerConfig(
    val deviceId: String,
    val volume: Float = 1.0f,
    val position: SpeakerPosition = SpeakerPosition.STEREO,
    val isMuted: Boolean = false
)

/**
 * Summary item representing an active or discovered ongoing Studio group shown in the
 * search-results-style Ongoing Groups list on the Studio tab.
 */
@Serializable
data class StudioGroupSummary(
    val groupId: String,
    val groupName: String,
    val hostDeviceId: String,
    val hostName: String,
    val streamType: StudioStreamType = StudioStreamType.LOCAL_AUDIO,
    val mediaTitle: String? = null,
    val isPasswordProtected: Boolean = false,
    val activeMemberCount: Int = 1,
    val isJoinedOrHostedByMe: Boolean = false,
    val saltBase64: String = "",
    val nonceBase64: String = ""
)

/**
 * Standard module identifiers for [ControlPacket.ModeToggleCommand.moduleToggles].
 */
object BridgeModuleKeys {
    const val AUDIO_ENGINE = "audio_engine"
    const val FILE_SERVER = "file_server"
    const val TRUECALLER_SCRAPER = "truecaller_scraper"
    const val SMS_SYNC = "sms_sync"
    const val HEARTBEAT_AUTO_HEAL = "heartbeat_auto_heal"
    const val SINGLE_HEADPHONE_BYPASS = "single_headphone_bypass"
    const val AUDIO_RELAY = "audio_relay"
    const val CALL_MIRROR = "call_mirror"
    const val MEDIA_SYNC = "media_sync"
    const val CLIPBOARD_SYNC = "clipboard_sync"
    const val HOTSPOT_AUTO = "hotspot_auto"
    const val NOTIFICATIONS = "notifications"
}

/**
 * Computes Bluetooth signal percentage (0..100) from RSSI dBm.
 */
fun computeBtSignalPercent(rssi: Int): Int = ((rssi + 95) * 100 / 65).coerceIn(0, 100)

@Serializable
enum class RemoteEngineMode(val shortBadge: String) {
    OMNI_ANDROID_9_PLUS("Omni9+"),
    OREO_ADAPTIVE_8("Oreo8+")
}

@Serializable
enum class ActiveEncryptionSuite(val shortBadge: String) {
    XCHACHA20_POLY1305_MTLS("XChaCha20 • mTLS"),
    AES_256_GCM_MTLS("AES-GCM • mTLS")
}

/**
 * Capability matrix exchanged between nodes in handshake and heartbeats.
 * Includes exact Android OS SDK version, dual-SIM slot names, negotiated Omni9+/Oreo8+ engine mode,
 * and active dual-layer encryption suite.
 */
@Serializable
data class PeerCapabilityMatrix(
    val hasSimCard: Boolean = false,
    val isDefaultDialerApp: Boolean = false,
    val isDefaultSmsApp: Boolean = false,
    val hasCallPermissions: Boolean = false,
    val hasSmsPermissions: Boolean = false,
    val hasStoragePermission: Boolean = false,
    val hasNotificationAccess: Boolean = false,
    val hasAccessibilityControl: Boolean = false,
    val sessionAuthToken: String = "",
    val supports5Ghz: Boolean = false,
    val androidSdkVersion: Int = 26,
    val androidReleaseName: String = "8.0",
    val canCaptureSystemAudio: Boolean = false,
    val allowReceiverStudioBroadcast: Boolean = false,
    val supportsDualSim: Boolean = false,
    val simSlotLabels: List<String> = emptyList(),
    val certFingerprintSha256: String = "",
    val protocolVersion: Int = 3,
    val remoteEngineMode: RemoteEngineMode = if (androidSdkVersion >= 28) {
        RemoteEngineMode.OMNI_ANDROID_9_PLUS
    } else {
        RemoteEngineMode.OREO_ADAPTIVE_8
    },
    val encryptionSuite: ActiveEncryptionSuite = ActiveEncryptionSuite.XCHACHA20_POLY1305_MTLS
) {
    val resolvedEngineMode: RemoteEngineMode
        get() = if (androidSdkVersion >= 28) {
            RemoteEngineMode.OMNI_ANDROID_9_PLUS
        } else {
            RemoteEngineMode.OREO_ADAPTIVE_8
        }
}

@Serializable
enum class PeerTrustTier {
    OWNER_TRUSTED,
    GROUP_PEER
}

/**
 * Real-time telemetry and capability snapshot of a peer Android device in the Bridge mesh.
 */
@Serializable
data class PeerDeviceState(
    val deviceId: String,
    val deviceName: String,
    val batteryPct: Int,
    val tempCelsius: Float,
    val isCharging: Boolean,
    val isBackpackMode: Boolean,
    val activeTransport: TransportType,
    val connectedHeadsetName: String? = null,
    val isMultipointEnabled: Boolean = false,
    val ipAddress: String? = null,
    val httpStreamPort: Int = 45457,
    val internetProxyPort: Int = 45458,
    val isHotspotOrProxySharingActive: Boolean = false,
    val clockOffsetMs: Long = 0L,
    val rttMs: Long = 0L,
    val lastSeenEpochMs: Long = 0L,
    val isTablet: Boolean = false,
    val isAudioPlaying: Boolean = false,
    val hasSimCard: Boolean = false,
    val cellularSignalBars: Int = 0,
    val cellularNetworkType: String = "",
    val wifiSignalPercent: Int = 0,
    val btSignalPercent: Int = 0,
    val isDefaultPeer: Boolean = false,
    val isSavedPeer: Boolean = false,
    val customAliasName: String? = null,
    val topologyMode: TopologyMode = TopologyMode.HOST,
    val capabilities: PeerCapabilityMatrix = PeerCapabilityMatrix(),
    val hasLiveTelemetry: Boolean = false,
    val connectionLifecycleState: ConnectionLifecycleState = ConnectionLifecycleState.CONNECTED,
    val trustTier: PeerTrustTier = PeerTrustTier.OWNER_TRUSTED,
    val groupId: String? = null,
    val isWifiConnected: Boolean = false,
    val isMobileDataActive: Boolean = false,
    val isBluetoothActive: Boolean = false,
    val thermalStatus: ThermalStatusLevel = ThermalStatusLevel.NORMAL,
    val accessPermissions: PeerAccessPermissions? = null
)

/**
 * Persistent device record for remembered/trusted peers across restarts.
 */
@Serializable
data class SavedPeerRecord(
    val deviceId: String,
    val customName: String? = null,
    val btMac: String = "",
    val wifiDirectMac: String = "",
    val lastIp: String? = null,
    val isDefault: Boolean = false,
    val savedHotspotSsid: String? = null,
    val savedHotspotPassword: String? = null,
    val hasSimCard: Boolean = false,
    val androidSdkVersion: Int = 26,
    val simSlotLabels: List<String> = emptyList(),
    val sessionAuthToken: String = "",
    val topologyMode: TopologyMode = TopologyMode.HOST,
    val trustTier: PeerTrustTier = PeerTrustTier.OWNER_TRUSTED,
    val groupId: String? = null,
    val allowCalls: Boolean = true,
    val allowContacts: Boolean = true,
    val allowSms: Boolean = true,
    val allowFiles: Boolean = true,
    val pairwiseSecretHex: String = "",
    val knownBleMac: String = ""
) {
    val capabilities: PeerCapabilityMatrix
        get() = PeerCapabilityMatrix(
            hasSimCard = hasSimCard,
            androidSdkVersion = androidSdkVersion,
            simSlotLabels = simSlotLabels,
            sessionAuthToken = sessionAuthToken
        )

    fun accessPermissions(): PeerAccessPermissions = PeerAccessPermissions(
        allowCalls = allowCalls,
        allowContacts = allowContacts,
        allowSms = allowSms,
        allowFiles = allowFiles
    )
}

@Serializable
enum class StudioStreamType {
    LOCAL_AUDIO,
    LOCAL_VIDEO,
    LIVE_MIC,
    SYSTEM_AUDIO
}

@Serializable
enum class MediaSyncAction {
    PREPARE,
    LOAD_URL,
    READY,
    PLAY,
    PAUSE,
    SEEK,
    SEEK_TO,
    SKIP_FORWARD_10S,
    SKIP_BACKWARD_10S,
    STOP,
    SYNC_DRIFT_CHECK
}

@Serializable
enum class CallSyncState {
    IDLE,
    RINGING,
    DIALING,
    ACTIVE,
    HOLDING,
    DISCONNECTED
}

@Serializable
enum class CallActionType {
    ANSWER,
    REJECT,
    HANGUP,
    DIAL,
    HOLD,
    UNHOLD,
    MUTE,
    UNMUTE,
    SWITCH_AUDIO_ROUTE,
    SEND_DTMF,
    SWAP_CALL,
    MERGE_CONFERENCE,
    SPLIT_CONFERENCE_PARTICIPANT,
    DISCONNECT_CONFERENCE_PARTICIPANT
}

@Serializable
data class ConferenceParticipant(
    val callId: String,
    val phoneNumber: String,
    val displayName: String? = null,
    val state: CallSyncState,
    val canSeparate: Boolean = false,
    val canDisconnect: Boolean = false
)

@Serializable
enum class AudioRouteTarget {
    AUTO,
    EARPIECE,
    SPEAKER,
    BLUETOOTH_HEADSET,
    BRIDGE_AUDIO_RELAY
}

@Serializable
enum class CallAudioRelayMode {
    OFF,
    BT_HFP_NATIVE,
    DUPLEX_ACOUSTIC_RELAY,
    PRIVILEGED_CAPTURE_RELAY
}

@Serializable
data class MmsPartAttachment(
    val partId: Long,
    val contentType: String,
    val fileName: String = "",
    val textContent: String = "",
    val sealedResourceToken: String = ""
)

@Serializable
data class SmsMessageEntry(
    val messageId: Long,
    val sender: String,
    val body: String,
    val timestampMs: Long,
    val isOutgoing: Boolean,
    val isRead: Boolean = true,
    val simSlotIndex: Int = -1,
    val isMms: Boolean = false,
    val mmsSubject: String? = null,
    val mmsAttachments: List<MmsPartAttachment> = emptyList(),
    val deliveryState: String = "SENT",
    val sentTimestampMs: Long = 0L,
    val deliveredTimestampMs: Long = 0L,
    val simSlotLabel: String = ""
)

@Serializable
data class SmsThreadSummary(
    val threadId: Long,
    val address: String,
    val contactName: String? = null,
    val snippet: String,
    val lastTimestampMs: Long,
    val unreadCount: Int = 0,
    val recentMessages: List<SmsMessageEntry> = emptyList(),
    val hasMms: Boolean = false
)

@Serializable
data class OtpMessagePayload(
    val code: String,
    val sender: String,
    val rawMessage: String,
    val receivedAtMs: Long,
    val sourcePackage: String? = null
)

@Serializable
data class SyncedContactEntry(
    val contactId: String,
    val displayName: String,
    val phoneNumber: String,
    val photoUri: String? = null,
    val thumbnailBase64: String? = null,
    val additionalPhones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val organization: String? = null,
    val postalAddress: String? = null,
    val notes: String? = null,
    val websites: List<String> = emptyList(),
    val isStarred: Boolean = false,
    val sealedPhotoToken: String? = null
)

@Serializable
enum class CallLogEntryType {
    INCOMING,
    OUTGOING,
    MISSED,
    REJECTED,
    OTHER
}

@Serializable
data class CallLogRecord(
    val id: Long,
    val number: String,
    val cachedName: String? = null,
    val callType: CallLogEntryType,
    val timestampMs: Long,
    val durationSec: Long,
    val simSlotIndex: Int = -1,
    val phoneAccountId: String? = null,
    val sealedPhotoToken: String? = null
)

@Serializable
enum class ContactMutationOp {
    CREATE,
    UPDATE,
    DELETE
}

@Serializable
enum class DataSyncScope {
    ALL,
    CONTACTS,
    CALL_HISTORY,
    SMS_THREADS,
    GET_THREAD_MESSAGES
}

typealias DataSyncRequestPacket = ControlPacket.DataSyncRequest
typealias TransportHealthState = com.omni.bridge.transport.TransportHealthState
typealias PowerTierState = com.omni.bridge.transport.PowerTierState

/**
 * Unified peer-to-peer control and telemetry packet protocol for Bridge.
 * Uses Kotlinx Serialization polymorphic discrimination via `packetType`.
 */
@Serializable
sealed interface ControlPacket {

    @Serializable
    @SerialName("unknown_packet")
    data class UnknownControlPacket(
        val rawType: String = "unknown"
    ) : ControlPacket

    @Serializable
    @SerialName("heartbeat_burst_ping")
    data class HeartbeatBurstPing(
        val burstId: String = "burst-${System.nanoTime()}",
        val sentNanoTime: Long,
        val payload512B: String,
        val isEcho: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("clock_ping_pong")
    data class ClockPingPong(
        val t1: Long,
        val t2: Long = 0L,
        val t3: Long = 0L,
        val t4: Long = 0L
    ) : ControlPacket {
        val roundTripDelayMs: Long
            get() = if (t4 > t1 && t3 >= t2) (t4 - t1) - (t3 - t2) else 0L

        val clockOffsetMs: Long
            get() = if (t2 > 0L && t3 > 0L && t4 > 0L) ((t2 - t1) + (t3 - t4)) / 2L else 0L
    }

    @Serializable
    @SerialName("mode_toggle")
    data class ModeToggleCommand(
        val targetDeviceId: String,
        val enableBackpackMode: Boolean,
        val moduleToggles: Map<String, Boolean> = emptyMap(),
        val commandId: String = "mode-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("media_sync")
    data class MediaSyncCommand(
        val action: MediaSyncAction,
        val executeAtSyncedTimeMs: Long,
        val mediaPositionMs: Long,
        val masterDelayMs: Long = 0L,
        val perDeviceOffsetMs: Map<String, Long> = emptyMap(),
        val mediaUrl: String? = null,
        val mediaTitle: String? = null,
        val senderDeviceId: String = "",
        val commandId: String = "media-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("call_event")
    data class CallEventPacket(
        val state: CallSyncState,
        val phoneNumber: String,
        val contactName: String? = null,
        val cnapName: String? = null,
        val truecallerName: String? = null,
        val isSpam: Boolean = false,
        val callId: String = "",
        val timestampMs: Long = 0L,
        val isSpeakerphoneOn: Boolean = false,
        val isBluetoothScoOn: Boolean = false,
        val isMuted: Boolean = false,
        val isOnHold: Boolean = false,
        val callDurationSec: Int = 0,
        val isHostDefaultDialer: Boolean = true,
        val simSlotIndex: Int = -1,
        val canSwap: Boolean = false,
        val canMerge: Boolean = false,
        val isConference: Boolean = false,
        val secondaryCallNumber: String? = null,
        val secondaryCallName: String? = null,
        val isRemoteMirroredCall: Boolean = false,
        val conferenceParticipants: List<ConferenceParticipant> = emptyList(),
        val canHold: Boolean = false,
        val callConnectedAtElapsedMs: Long = 0L,
        val activeRelayMode: CallAudioRelayMode = CallAudioRelayMode.OFF,
        val canInjectCarrierDtmf: Boolean = isHostDefaultDialer
    ) : ControlPacket

    @Serializable
    @SerialName("call_action")
    data class CallActionCommand(
        val cmd: CallActionType,
        val dialNumber: String? = null,
        val audioRoute: AudioRouteTarget = AudioRouteTarget.AUTO,
        val dtmfDigit: String? = null,
        val simSlotIndex: Int = -1,
        val targetCallId: String? = null,
        val commandId: String = "call-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("call_audio_relay_control")
    data class CallAudioRelayControlPacket(
        val enable: Boolean,
        val role: String = "COMPANION_REQUEST",
        val activeMode: CallAudioRelayMode = CallAudioRelayMode.OFF,
        val udpPort: Int = 45460,
        val sampleRateHz: Int = 16_000,
        val codec: String = "ADPCM_16K",
        val peerHostIp: String? = null,
        val commandId: String = "relay-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("call_audio_relay_frame")
    data class CallAudioRelayFramePacket(
        val seq: Int,
        val fromHost: Boolean,
        val sampleRateHz: Int = 16_000,
        val payloadBase64: String
    ) : ControlPacket

    @Serializable
    @SerialName("sms_sync")
    data class SmsSyncPacket(
        val threads: List<SmsThreadSummary> = emptyList(),
        val incomingOtp: OtpMessagePayload? = null,
        val threadId: Long? = null,
        val threadMessages: List<SmsMessageEntry> = emptyList(),
        val pageOffset: Int = 0,
        val hasMore: Boolean = false,
        val sourceDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("hotspot_wake")
    data class HotspotWakeCommand(
        val enableHotspot: Boolean,
        val preferredBand: HotspotBand = HotspotBand.BAND_5GHZ,
        val preferredSsid: String? = null,
        val preferredPassphrase: String? = null,
        val targetIp: String? = null,
        val enableInternetProxy: Boolean = true,
        val proxyPort: Int = 45458
    ) : ControlPacket

    @Serializable
    @SerialName("hotspot_status")
    data class HotspotStatusPacket(
        val isActive: Boolean,
        val ssid: String? = null,
        val passphrase: String? = null,
        val internetSharedNatively: Boolean = false,
        val isProxyRunning: Boolean = true,
        val proxyPort: Int = 45458,
        val hostIp: String? = null,
        val statusMessage: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("bt_file_list")
    data class BtFileListPacket(
        val requestPath: String? = null,
        val listing: RemoteDirectoryListing? = null
    ) : ControlPacket

    @Serializable
    @SerialName("bt_small_file")
    data class BtSmallFileTransferPacket(
        val transferId: String,
        val fileName: String,
        val remotePath: String,
        val mimeType: String = "application/octet-stream",
        val totalSizeBytes: Long = 0L,
        val chunkIndex: Int = 0,
        val totalChunks: Int = 1,
        val base64Chunk: String = "",
        val isDownloadRequest: Boolean = false,
        val errorText: String? = null
    ) : ControlPacket

    @Serializable
    @SerialName("heartbeat")
    data class HeartbeatPacket(
        val state: PeerDeviceState,
        val sentAtEpochMs: Long = 0L,
        val meshTelemetry: List<PeerDeviceState> = emptyList()
    ) : ControlPacket

    @Serializable
    @SerialName("system_alert")
    data class SystemAlertPacket(
        val deviceId: String,
        val category: AlertCategory,
        val severity: AlertSeverity,
        val title: String,
        val message: String,
        val tempCelsius: Float? = null,
        val batteryPct: Int? = null,
        val timestampMs: Long = 0L
    ) : ControlPacket

    @Serializable
    @SerialName("headset_handoff")
    data class HeadsetHandoffCommand(
        val action: HeadsetHandoffAction,
        val headphoneMac: String,
        val headphoneName: String? = null,
        val callId: String = "",
        val timestampMs: Long = 0L
    ) : ControlPacket

    @Serializable
    @SerialName("contacts_sync")
    data class ContactsSyncPacket(
        val contacts: List<SyncedContactEntry>,
        val syncedAtMs: Long = 0L,
        val pageOffset: Int = 0,
        val hasMore: Boolean = false,
        val sourceDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("call_history_sync")
    data class CallHistorySyncPacket(
        val entries: List<CallLogRecord>,
        val syncedAtMs: Long = 0L,
        val pageOffset: Int = 0,
        val hasMore: Boolean = false,
        val sourceDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("send_sms")
    data class SendSmsCommand(
        val recipient: String,
        val body: String,
        val threadId: Long? = null,
        val requestId: String = "",
        val simSlotIndex: Int = -1
    ) : ControlPacket

    @Serializable
    @SerialName("data_sync_request")
    data class DataSyncRequest(
        val scope: DataSyncScope = DataSyncScope.ALL,
        val requestContacts: Boolean = scope == DataSyncScope.ALL || scope == DataSyncScope.CONTACTS,
        val requestCallLogs: Boolean = scope == DataSyncScope.ALL || scope == DataSyncScope.CALL_HISTORY,
        val requestSms: Boolean = scope == DataSyncScope.ALL || scope == DataSyncScope.SMS_THREADS || scope == DataSyncScope.GET_THREAD_MESSAGES,
        val threadId: Long? = null,
        val address: String? = null,
        val requestedAtMs: Long = 0L
    ) : ControlPacket

    @Serializable
    @SerialName("handshake_hello")
    data class HandshakeHelloPacket(
        val deviceId: String,
        val deviceName: String,
        val isTablet: Boolean = false,
        val topologyMode: TopologyMode = TopologyMode.HOST,
        val capabilities: PeerCapabilityMatrix = PeerCapabilityMatrix(),
        val protocolVersion: Int = 2,
        val initialTelemetry: PeerDeviceState? = null
    ) : ControlPacket

    @Serializable
    @SerialName("pair_request")
    data class PairRequestPacket(
        val sessionId: String,
        val initiatorDeviceId: String,
        val initiatorDeviceName: String,
        val initiatorRole: TopologyMode,
        val initiatorNonce: String,
        val transport: TransportType = TransportType.BLUETOOTH_RFCOMM,
        val savedTokenHmac: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("pair_challenge_response")
    data class PairChallengeResponsePacket(
        val sessionId: String,
        val responderDeviceId: String,
        val responderDeviceName: String,
        val responderRole: TopologyMode,
        val initiatorNonce: String,
        val responderNonce: String,
        val verificationCode: String,
        val autoAcceptedSavedPeer: Boolean = false,
        val sessionAuthToken: String = "",
        val pairwiseSecretHex: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("pair_confirm")
    data class PairConfirmPacket(
        val sessionId: String,
        val senderDeviceId: String,
        val senderDeviceName: String,
        val senderRole: TopologyMode = TopologyMode.HOST,
        val accepted: Boolean,
        val verificationCode: String,
        val sessionAuthToken: String = "",
        val pairwiseSecretHex: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("qr_pairing_payload")
    data class QrPairingPayload(
        val deviceId: String,
        val deviceName: String,
        val topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
        val wifiDirectSsid: String = "",
        val wifiDirectPassphrase: String = "",
        val groupOwnerIp: String = "",
        val controlPort: Int = 45455,
        val sessionAuthToken: String = "",
        val hasSimCard: Boolean = false,
        val btMac: String = "",
        val wifiDirectMac: String = "",
        val lastKnownIp: String? = null,
        val lanIpv4: String = lastKnownIp.orEmpty(),
        val lanPrefixLength: Int = 24,
        val protocolVersion: Int = 2,
        val ipAddress: String? = lastKnownIp,
        val port: Int = controlPort,
        val sessionPin: String? = sessionAuthToken,
        val qrTransportMode: QrTransportMode = QrTransportMode.WIFI,
        val verificationCode6Digit: String = "",
        val l2capPsm: Int = 0
    ) : ControlPacket

    @Serializable
    @SerialName("hotspot_password_request")
    data class HotspotPasswordRequestPacket(
        val requesterDeviceId: String,
        val requesterName: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("hotspot_password_response")
    data class HotspotPasswordResponsePacket(
        val allowed: Boolean,
        val ssid: String? = null,
        val passphrase: String? = null,
        val preferredBand: HotspotBand = HotspotBand.BAND_5GHZ,
        val targetIp: String? = null,
        val reason: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("studio_group_invite")
    data class StudioGroupInvitePacket(
        val groupId: String,
        val groupName: String = "",
        val hostDeviceId: String,
        val hostName: String,
        val streamType: StudioStreamType = StudioStreamType.LOCAL_AUDIO,
        val mediaType: StudioStreamType = streamType,
        val mediaTitle: String? = null,
        val title: String = mediaTitle.orEmpty(),
        val isPasswordProtected: Boolean = false,
        val groupPassword: String = "",
        val saltBase64: String = "",
        val nonceBase64: String = "",
        val activeMemberCount: Int = 1,
        val isGroupClosed: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("studio_group_join_response")
    data class StudioGroupJoinResponsePacket(
        val groupId: String,
        val peerDeviceId: String,
        val peerName: String = "",
        val accepted: Boolean,
        val enteredPassword: String = "",
        val hmacProofBase64: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("studio_group_update")
    data class StudioGroupUpdatePacket(
        val groupId: String,
        val groupName: String,
        val activeMemberCount: Int = 1,
        val isClosed: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("studio_speaker_config")
    data class StudioSpeakerConfigCommand(
        val peerId: String,
        val volume: Float = 1.0f,
        val position: SpeakerPosition = SpeakerPosition.STEREO,
        val isMuted: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("mirrored_notification")
    data class MirroredNotificationPacket(
        val notifKey: String,
        val packageName: String,
        val appName: String,
        val title: String,
        val text: String,
        val timestamp: Long,
        val canReply: Boolean,
        val isRemoved: Boolean = false,
        val sourceDeviceId: String = "",
        val actionLabels: List<String> = emptyList(),
        val category: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("notification_action")
    data class NotificationActionCommand(
        val notifKey: String,
        val dismiss: Boolean = false,
        val replyText: String? = null,
        val actionLabel: String? = null,
        val commandId: String = "notif-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("notification_dismiss")
    data class NotificationDismissCommand(
        val notificationKey: String,
        val commandId: String = "notif-dismiss-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("studio_member_mute")
    data class StudioMemberMuteCommand(
        val peerDeviceId: String,
        val isMuted: Boolean
    ) : ControlPacket {
        val peerId: String get() = peerDeviceId
    }

    @Serializable
    @SerialName("delta_sync_request")
    data class DeltaSyncRequestPacket(
        val scope: DataSyncScope,
        val sinceTimestampMs: Long = 0L,
        val pageOffset: Int = 0,
        val pageSize: Int = 30,
        val threadId: Long? = null
    ) : ControlPacket

    @Serializable
    @SerialName("clipboard_sync")
    data class ClipboardSyncPacket(
        val clipId: String = "clip-${System.nanoTime()}",
        val text: String,
        val label: String = "Bridge Clip",
        val sha256Hash: String = "",
        val sourceDeviceId: String = "",
        val sourceDeviceName: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("quick_share_offer")
    data class QuickShareOfferPacket(
        val shareToken: String,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256Hex: String = "",
        val downloadUrl: String,
        val sourceDeviceId: String = "",
        val sourceDeviceName: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("walkie_talkie_command")
    data class WalkieTalkieCommand(
        val isActive: Boolean,
        val transportLabel: String = "",
        val senderDeviceId: String = "",
        val udpPort: Int = 45459
    ) : ControlPacket

    @Serializable
    @SerialName("walkie_talkie_audio_frame")
    data class WalkieTalkieAudioFramePacket(
        val senderDeviceId: String = "",
        val sequence: Int = 0,
        val sampleRateHz: Int = 16_000,
        val pcm16Base64: String
    ) : ControlPacket

    @Serializable
    @SerialName("security_challenge")
    data class SecurityChallengePacket(
        val senderDeviceId: String = "",
        val challengeNonceHex: String,
        val senderCertFingerprintSha256: String
    ) : ControlPacket

    @Serializable
    @SerialName("security_proof")
    data class SecurityProofPacket(
        val senderDeviceId: String = "",
        val challengeNonceHex: String,
        val hmacProofHex: String,
        val senderCertFingerprintSha256: String
    ) : ControlPacket

    @Serializable
    @SerialName("safety_number_sync")
    data class SafetyNumberSyncPacket(
        val senderDeviceId: String = "",
        val senderCertFingerprintSha256: String,
        val isVerifiedBySender: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("mesh_envelope")
    data class MeshEnvelopePacket(
        val envelopeId: String,
        val originDeviceId: String,
        val originDeviceName: String = "",
        val targetDeviceId: String = "*",
        val hopsRemaining: Int = 7,
        val createdAtMs: Long = System.currentTimeMillis(),
        val ratchetMessageIndex: Int = 0,
        val payloadCiphertextBase64: String,
        val senderPubKeyBase64: String = "",
        val isVoicePtt: Boolean = false,
        val contentDigestSha256: String = "",
        val senderX25519PubBase64: String = "",
        val ephemeralX25519PubBase64: String = "",
        val signatureBase64: String = "",
        val ratchetEpoch: Int = 0,
        val isX3dhDirect: Boolean = false
    ) : ControlPacket

    @Serializable
    @SerialName("mesh_store_digest")
    data class MeshStoreDigestPacket(
        val senderDeviceId: String,
        val senderDeviceName: String = "",
        val knownEnvelopeIds: List<String> = emptyList(),
        val senderEd25519PubBase64: String = "",
        val senderX25519PubBase64: String = "",
        val senderSignedPreKeyPubBase64: String = "",
        val preKeySignatureBase64: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("typing_indicator")
    data class TypingIndicatorPacket(
        val senderDeviceId: String = "",
        val senderName: String = "",
        val isTyping: Boolean = true,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("remote_input_command")
    data class RemoteInputCommandPacket(
        val senderDeviceId: String = "",
        val commandJson: String
    ) : ControlPacket

    @Serializable
    @SerialName("remote_contact_mutation")
    data class RemoteContactMutationCommand(
        val operation: ContactMutationOp,
        val contactId: String = "",
        val displayName: String,
        val phoneNumber: String,
        val additionalPhones: List<String> = emptyList(),
        val email: String = "",
        val organization: String = "",
        val postalAddress: String = "",
        val notes: String = "",
        val isStarred: Boolean = false,
        val requestId: String = "contact-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("remote_call_log_delete")
    data class RemoteCallLogDeleteCommand(
        val callIds: List<Long>,
        val requestId: String = "call-del-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("p2p_group_credential")
    data class P2pGroupCredentialPacket(
        val hostDeviceId: String,
        val hostDeviceName: String = "",
        val ssid: String,
        val passphrase: String,
        val groupOwnerIp: String = "192.168.49.1",
        val controlPort: Int = 45455,
        val httpPort: Int = 45457,
        val sessionAuthToken: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("sms_delivery_update")
    data class SmsDeliveryUpdatePacket(
        val requestId: String,
        val recipient: String,
        val threadId: Long? = null,
        val deliveryState: String,
        val sentTimestampMs: Long = 0L,
        val deliveredTimestampMs: Long = 0L,
        val simSlotIndex: Int = -1,
        val simSlotLabel: String = "",
        val sourceDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("remote_permission_request")
    data class RemotePermissionRequestPacket(
        val requesterDeviceId: String = "",
        val requesterName: String = "",
        val permissionScope: String = "STORAGE"
    ) : ControlPacket

    @Serializable
    @SerialName("remote_app_catalog_request")
    data class RemoteAppCatalogRequestPacket(
        val requesterDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("remote_app_catalog_response")
    data class RemoteAppCatalogResponsePacket(
        val hostDeviceId: String = "",
        val apps: List<RemoteAppEntry> = emptyList()
    ) : ControlPacket

    @Serializable
    @SerialName("launch_remote_app")
    data class LaunchRemoteAppCommand(
        val packageName: String,
        val appLabel: String = "",
        val preferVirtualDisplay: Boolean = true,
        val requestId: String = "app-${System.nanoTime()}"
    ) : ControlPacket

    @Serializable
    @SerialName("direct_chat_message")
    data class DirectChatMessagePacket(
        val messageId: String,
        val senderDeviceId: String,
        val senderName: String,
        val targetDeviceId: String = "",
        val timestampMs: Long = System.currentTimeMillis(),
        val kind: String = "TEXT",
        val textBody: String = "",
        val fileName: String = "",
        val mimeType: String = "",
        val fileSizeBytes: Long = 0L,
        val voiceDurationMs: Long = 0L,
        val remotePath: String = "",
        val downloadUrl: String = "",
        val forwardedFromDeviceName: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("direct_chat_delete")
    data class DirectChatDeletePacket(
        val messageId: String,
        val senderDeviceId: String,
        val targetDeviceId: String = ""
    ) : ControlPacket

    @Serializable
    @SerialName("peer_lifecycle_signal")
    data class PeerLifecycleSignalPacket(
        val senderDeviceId: String,
        val signal: PeerLifecycleSignal,
        val reason: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("capability_matrix")
    data class CapabilityMatrixPacket(
        val senderDeviceId: String,
        val osFlags: OsCompromiseFlags = OsCompromiseFlags(),
        val transportFlags: TransportCapabilityFlags = TransportCapabilityFlags(),
        val mediaCommsFlags: MediaCommsCapabilityFlags = MediaCommsCapabilityFlags(),
        val protocolVersion: Int = 4,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("ptt_floor_control")
    data class PttFloorControlPacket(
        val groupId: String = "",
        val senderDeviceId: String,
        val targetDeviceId: String = "*",
        val action: PttFloorAction,
        val lamportTs: Long = 0L,
        val holderDeviceId: String = "",
        val expiresAtMs: Long = 0L,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("location_request")
    data class LocationRequestPacket(
        val requestId: String = "loc-${System.nanoTime()}",
        val requesterDeviceId: String,
        val targetDeviceId: String = "*",
        val groupId: String = "",
        val highAccuracy: Boolean = true,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("location_share")
    data class LocationSharePacket(
        val requestId: String = "",
        val senderDeviceId: String,
        val targetDeviceId: String = "*",
        val groupId: String = "",
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float = 0f,
        val altitudeMeters: Double = 0.0,
        val batteryPct: Int = -1,
        val expiresAtMs: Long = 0L,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("lecture_backfill_request")
    data class LectureBackfillRequest(
        val requestId: String = "lec-${System.nanoTime()}",
        val requesterDeviceId: String,
        val groupId: String = "",
        val sessionId: String = "",
        val fromSequence: Int = 0,
        val toSequence: Int = -1,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    @Serializable
    @SerialName("remote_camera_command")
    data class RemoteCameraCommand(
        val commandId: String = "cam-${System.nanoTime()}",
        val senderDeviceId: String = "",
        val targetDeviceId: String = "",
        val action: String,
        val useFrontCamera: Boolean = false,
        val flashEnabled: Boolean = false,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    /**
     * Bidirectional instant transport switch request/ack sent over whichever link is currently active.
     * Any device (Host, Receiver, or Simultaneous) can request an immediate upgrade to Same-Wi-Fi LAN
     * or Wi-Fi Direct, or a clean switch back down to low-power Bluetooth without dropping the session.
     */
    @Serializable
    @SerialName("transport_switch_command")
    data class TransportSwitchCommand(
        val requesterDeviceId: String,
        val requesterDeviceName: String = "",
        val targetTransport: TransportType,
        val requesterLanIp: String = "",
        val requesterTcpPort: Int = 45455,
        val requesterHttpPort: Int = 45457,
        val preferWifiDirect: Boolean = false,
        val reason: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    /**
     * Silent cross-device action request sent over the active BT/Wi-Fi control spine so the receiving
     * phone prompts its user (in-app dialog if foreground, themed notification if backgrounded) to grant
     * storage permission, enable hotspot, enable Accessibility Service, or accept a cast/upload.
     */
    @Serializable
    @SerialName("remote_action_request")
    data class RemoteActionRequestPacket(
        val requestId: String = "ract-${System.nanoTime()}",
        val requesterDeviceId: String,
        val requesterName: String = "",
        val actionType: RemoteActionType,
        val detailMessage: String = "",
        val targetPath: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    /**
     * Encrypted acknowledgment returned after the user grants or denies a [RemoteActionRequestPacket].
     * Allows the requester to automatically retry the blocked operation (e.g., browse remote files).
     */
    @Serializable
    @SerialName("remote_action_response")
    data class RemoteActionResponsePacket(
        val requestId: String,
        val responderDeviceId: String,
        val responderName: String = "",
        val actionType: RemoteActionType,
        val granted: Boolean,
        val message: String = "",
        val targetPath: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket

    /**
     * Explicit completion ACK sent by the receiver once a Chat file auto-download finishes over Wi-Fi,
     * allowing both endpoints to release their CHAT_FILE_TRANSFER lease and immediately return to their
     * initial transport mode (e.g., low-power Bluetooth) while stopping Wi-Fi Direct discovery.
     */
    @Serializable
    @SerialName("chat_transfer_complete_ack")
    data class ChatTransferCompleteAckPacket(
        val messageId: String,
        val senderDeviceId: String,
        val receiverDeviceId: String,
        val fileName: String = "",
        val savedLocally: Boolean = true,
        val initialTransportMode: TransportType = TransportType.BLUETOOTH_RFCOMM,
        val timestampMs: Long = System.currentTimeMillis()
    ) : ControlPacket
}

@Serializable
enum class PttFloorAction {
    REQUEST,
    GRANT,
    RELEASE,
    DENY
}

@Serializable
enum class PeerLifecycleSignal {
    PEER_SERVICE_STOPPED,
    PEER_MANUAL_DISCONNECT,
    PEER_SLEEP,
    PEER_RESUMED,
    PEER_FORGOT_TRUST
}

@Serializable
data class OsCompromiseFlags(
    val isBatteryOptimizationExempt: Boolean = false,
    val isDozeModeActive: Boolean = false,
    val isBatterySaverActive: Boolean = false,
    val isBackgroundRestricted: Boolean = false,
    val isThermalThrottled: Boolean = false,
    val batteryPct: Int = 100,
    val androidSdkVersion: Int = 26
)

@Serializable
data class TransportCapabilityFlags(
    val supportsLanTcp: Boolean = true,
    val supportsWifiDirect: Boolean = true,
    val supports5Ghz: Boolean = false,
    val supportsBleL2cap: Boolean = true,
    val supportsClassicRfcomm: Boolean = true,
    val supportsMtls: Boolean = true,
    val supportsLinkSeal: Boolean = true
)

@Serializable
data class MediaCommsCapabilityFlags(
    val supportsSystemAudioCapture: Boolean = false,
    val supportsLiveMic: Boolean = true,
    val supportsBtAudioStream: Boolean = true,
    val supportsCallRelay: Boolean = false,
    val supportsSmsRelay: Boolean = false,
    val supportsNotificationMirror: Boolean = false,
    val supportsRemoteScreen: Boolean = false,
    val supportsFileTransfer: Boolean = true
)

@Serializable
data class NegotiatedSessionProfile(
    val peerDeviceId: String,
    val useLanTcp: Boolean,
    val useWifiDirect: Boolean,
    val use5Ghz: Boolean,
    val useBleL2cap: Boolean,
    val useClassicRfcomm: Boolean,
    val useMtls: Boolean,
    val useLinkSeal: Boolean,
    val canSendLocalSystemAudio: Boolean,
    val canReceiveRemoteSystemAudio: Boolean,
    val allowLiveMic: Boolean,
    val allowBtAudioStream: Boolean,
    val allowCallRelay: Boolean,
    val allowSmsRelay: Boolean,
    val allowNotificationMirror: Boolean,
    val allowRemoteScreen: Boolean,
    val allowFileTransfer: Boolean,
    val isEcoThrottled: Boolean,
    val negotiatedProtocolVersion: Int,
    val negotiatedAtMs: Long = System.currentTimeMillis()
) {
    companion object {
        fun intersect(
            local: ControlPacket.CapabilityMatrixPacket,
            remote: ControlPacket.CapabilityMatrixPacket
        ): NegotiatedSessionProfile {
            return NegotiatedSessionProfile(
                peerDeviceId = remote.senderDeviceId,
                useLanTcp = local.transportFlags.supportsLanTcp && remote.transportFlags.supportsLanTcp,
                useWifiDirect = local.transportFlags.supportsWifiDirect && remote.transportFlags.supportsWifiDirect,
                use5Ghz = local.transportFlags.supports5Ghz && remote.transportFlags.supports5Ghz,
                useBleL2cap = local.transportFlags.supportsBleL2cap && remote.transportFlags.supportsBleL2cap,
                useClassicRfcomm = local.transportFlags.supportsClassicRfcomm && remote.transportFlags.supportsClassicRfcomm,
                useMtls = local.transportFlags.supportsMtls && remote.transportFlags.supportsMtls,
                useLinkSeal = local.transportFlags.supportsLinkSeal && remote.transportFlags.supportsLinkSeal,
                canSendLocalSystemAudio = local.mediaCommsFlags.supportsSystemAudioCapture,
                canReceiveRemoteSystemAudio = remote.mediaCommsFlags.supportsSystemAudioCapture,
                allowLiveMic = local.mediaCommsFlags.supportsLiveMic && remote.mediaCommsFlags.supportsLiveMic,
                allowBtAudioStream = local.mediaCommsFlags.supportsBtAudioStream && remote.mediaCommsFlags.supportsBtAudioStream,
                allowCallRelay = local.mediaCommsFlags.supportsCallRelay || remote.mediaCommsFlags.supportsCallRelay,
                allowSmsRelay = local.mediaCommsFlags.supportsSmsRelay || remote.mediaCommsFlags.supportsSmsRelay,
                allowNotificationMirror = local.mediaCommsFlags.supportsNotificationMirror || remote.mediaCommsFlags.supportsNotificationMirror,
                allowRemoteScreen = local.mediaCommsFlags.supportsRemoteScreen || remote.mediaCommsFlags.supportsRemoteScreen,
                allowFileTransfer = local.mediaCommsFlags.supportsFileTransfer && remote.mediaCommsFlags.supportsFileTransfer,
                isEcoThrottled = local.osFlags.isDozeModeActive ||
                    remote.osFlags.isDozeModeActive ||
                    local.osFlags.isBatterySaverActive ||
                    remote.osFlags.isBatterySaverActive ||
                    local.osFlags.isThermalThrottled ||
                    remote.osFlags.isThermalThrottled ||
                    local.osFlags.batteryPct < 10 ||
                    remote.osFlags.batteryPct < 10,
                negotiatedProtocolVersion = minOf(local.protocolVersion, remote.protocolVersion)
            )
        }
    }
}

@Serializable
data class RemoteAppEntry(
    val packageName: String,
    val label: String,
    val category: String = "",
    val isSystemApp: Boolean = false
)

@Serializable
enum class AlertCategory {
    BATTERY_LOW,
    THERMAL_WARNING,
    THERMAL_CRITICAL,
    THERMAL_OVERHEAT,
    HEADPHONE_DISCONNECTED,
    CONNECTION_DROP,
    SECURITY_EVENT
}

@Serializable
enum class AlertSeverity {
    INFO,
    WARNING,
    CRITICAL
}

@Serializable
enum class HeadsetHandoffAction {
    CLAIM_FOR_SIM_CALL,
    RELEASE_TO_COMPANION,
    QUERY_STATUS,
    RELEASE_FROM_CALL,
    RESTORE_COMPANION,
    CONNECT_FOR_CALL
}

@Serializable
enum class HeadphoneRoutingMode(val label: String) {
    MULTIPOINT("Multipoint Dual-Pairing"),
    SINGLE_POINT_BYPASS("Single-Point Auto-Handover"),
    DISABLED("Disabled")
}

object PacketCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        classDiscriminator = "packetType"
    }

    fun encodePacket(packet: ControlPacket): String = json.encodeToString(packet)

    fun decodePacket(rawJson: String): ControlPacket = runCatching {
        json.decodeFromString<ControlPacket>(rawJson)
    }.getOrElse {
        ControlPacket.UnknownControlPacket(rawType = rawJson.take(120))
    }

    fun encodeDeviceState(state: PeerDeviceState): String = json.encodeToString(state)

    fun decodeDeviceState(rawJson: String): PeerDeviceState = json.decodeFromString(rawJson)

    /**
     * Deterministically derives a 6-digit numeric verification code (e.g., "482915")
     * from both devices' IDs and nonces using SHA-256 so both peers display the exact same code.
     */
    fun computeSixDigitVerificationCode(
        deviceIdA: String,
        deviceIdB: String,
        nonceA: String,
        nonceB: String,
        transport: TransportType = TransportType.BLUETOOTH_RFCOMM
    ): String {
        val sortedIds = listOf(deviceIdA.trim(), deviceIdB.trim()).sorted().joinToString("|")
        val sortedNonces = listOf(nonceA.trim(), nonceB.trim()).sorted().joinToString("|")
        val material = "$sortedIds|$sortedNonces|${transport.name}"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        val rawInt = ((digest[0].toInt() and 0x7F) shl 24) or
            ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or
            (digest[3].toInt() and 0xFF)
        val sixDigits = rawInt % 1_000_000
        return String.format(java.util.Locale.US, "%06d", sixDigits)
    }

    /**
     * Formats a 6-digit verification code as "482 915" for high-legibility mutual verification UI.
     */
    fun formatSixDigitCode(code: String): String {
        val digits = code.filter { it.isDigit() }.padStart(6, '0').take(6)
        return "${digits.substring(0, 3)} ${digits.substring(3, 6)}"
    }
}
