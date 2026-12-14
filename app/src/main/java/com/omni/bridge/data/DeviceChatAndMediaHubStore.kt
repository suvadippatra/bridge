package com.omni.bridge.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.ControlPacket
import com.omni.bridge.MainActivity
import com.omni.bridge.OtpActionReceiver
import com.omni.bridge.PacketCodec
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.TransportType
import com.omni.bridge.files.OfflineFileTransferQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream

@Serializable
enum class DeviceChatItemKind(val label: String) {
    TEXT("Text"),
    VOICE("Voice"),
    IMAGE("Photo"),
    VIDEO("Video"),
    DOCUMENT("Document")
}

@Serializable
enum class DeviceChatFilter(val label: String) {
    ALL("All"),
    TEXT("Text"),
    MEDIA("Media"),
    DOCS("Docs"),
    VOICE("Voice")
}

@Serializable
enum class DeviceChatDeliveryStatus(val label: String) {
    QUEUED_OFFLINE("Queued (Offline)"),
    SENDING("Sending..."),
    DOWNLOADING("Auto-Downloading..."),
    READY("Ready"),
    FAILED("Failed")
}

@Serializable
data class DeviceChatItem(
    val messageId: String,
    val peerDeviceId: String,
    val senderDeviceId: String,
    val senderName: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val isOutgoing: Boolean,
    val kind: DeviceChatItemKind = DeviceChatItemKind.TEXT,
    val textBody: String = "",
    val fileName: String = "",
    val mimeType: String = "",
    val fileSizeBytes: Long = 0L,
    val voiceDurationMs: Long = 0L,
    val localFilePath: String = "",
    val remotePath: String = "",
    val downloadUrl: String = "",
    val status: DeviceChatDeliveryStatus = DeviceChatDeliveryStatus.READY,
    val progressFraction: Float = 1f,
    val savedToDownloads: Boolean = false,
    val forwardedFromDeviceName: String = ""
)

data class PendingExternalShareRequest(
    val uris: List<Uri> = emptyList(),
    val sharedText: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

data class DeviceChatHubUiState(
    val threadsByPeerId: Map<String, List<DeviceChatItem>> = emptyMap(),
    val activeFilter: DeviceChatFilter = DeviceChatFilter.ALL,
    val isRecordingVoice: Boolean = false,
    val recordingPeerId: String? = null,
    val recordingElapsedMs: Long = 0L,
    val playingMessageId: String? = null,
    val forwardCandidateItem: DeviceChatItem? = null,
    val pendingExternalShare: PendingExternalShareRequest? = null,
    val statusBannerText: String? = null
) {
    fun itemsForPeer(peerId: String, filter: DeviceChatFilter = activeFilter): List<DeviceChatItem> {
        val clean = peerId.trim()
        val raw = threadsByPeerId[clean]
            ?: threadsByPeerId.entries.firstOrNull { it.key.equals(clean, ignoreCase = true) }?.value
            ?: emptyList()
        return when (filter) {
            DeviceChatFilter.ALL -> raw
            DeviceChatFilter.TEXT -> raw.filter { it.kind == DeviceChatItemKind.TEXT }
            DeviceChatFilter.MEDIA -> raw.filter { it.kind == DeviceChatItemKind.IMAGE || it.kind == DeviceChatItemKind.VIDEO }
            DeviceChatFilter.DOCS -> raw.filter { it.kind == DeviceChatItemKind.DOCUMENT }
            DeviceChatFilter.VOICE -> raw.filter { it.kind == DeviceChatItemKind.VOICE }
        }
    }

    fun queuedCountForPeer(peerId: String): Int {
        val clean = peerId.trim()
        val raw = threadsByPeerId[clean]
            ?: threadsByPeerId.entries.firstOrNull { it.key.equals(clean, ignoreCase = true) }?.value
            ?: emptyList()
        return raw.count { it.status == DeviceChatDeliveryStatus.QUEUED_OFFLINE }
    }
}

/**
 * Per-device Direct Chat & Common Media Hub store and transfer engine (<500 lines).
 *
 * - Keeps separate chat + media histories for each device (`peerDeviceId`).
 * - Supports direct text, 1-tap clipboard paste, AAC voice notes, photos, videos, and documents.
 * - Unifies external Android Share Sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) and offline saved-device queueing.
 * - Automatically downloads incoming media onto the receiving device and offers 1-tap Save to Downloads
 *   or Forward to any other device (triggering continuous background discovery if the target device is offline).
 */
class DeviceChatAndMediaHubStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val localDeviceIdProvider: () -> String,
    private val localDeviceNameProvider: () -> String,
    private val connectedPeerResolver: (String) -> PeerDeviceState?,
    private val fileServerProvider: () -> RemoteFileAndStreamServer,
    private val onSendPacket: (ControlPacket, String?) -> Boolean,
    private val onTriggerContinuousDiscoveryForOfflineTarget: (String) -> Unit,
    private val autoSwitchWifiForFilesProvider: () -> Boolean = { true },
    private val autoDownloadIncomingFilesProvider: () -> Boolean = { true },
    private val onRequestInstantWifiForPeer: (String) -> Unit = {},
    private val onAcquireChatWifiLease: (peerId: String, initialTransport: TransportType) -> Unit = { _, _ -> },
    private val onReleaseChatWifiLease: (peerId: String) -> Unit = {}
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        DeviceChatHubUiState(threadsByPeerId = loadThreadsFromDisk())
    )
    val state: StateFlow<DeviceChatHubUiState> = _state.asStateFlow()

    private var activeRecorder: MediaRecorder? = null
    private var activeRecordingFile: File? = null
    private var recordingStartMs: Long = 0L
    private var recordingTimerJob: Job? = null
    private var activePlayer: MediaPlayer? = null

    init {
        activeInstance = this
    }

    fun setFilter(filter: DeviceChatFilter) {
        _state.update { it.copy(activeFilter = filter) }
    }

    fun setForwardCandidate(item: DeviceChatItem?) {
        _state.update { it.copy(forwardCandidateItem = item) }
    }

    fun setPendingExternalShare(request: PendingExternalShareRequest?) {
        _state.update { it.copy(pendingExternalShare = request) }
    }

    fun clearStatusBanner() {
        _state.update { it.copy(statusBannerText = null) }
    }

    fun readClipboardText(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
    }

    fun copyTextToClipboard(text: String) {
        if (text.isBlank()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Bridge Chat", text))
        _state.update { it.copy(statusBannerText = "Copied to clipboard") }
    }

    fun sendTextMessage(
        peerId: String,
        text: String,
        forwardedFromDeviceName: String = ""
    ) {
        val cleanPeerId = peerId.trim()
        val cleanText = text.trim()
        if (cleanPeerId.isEmpty() || cleanText.isEmpty()) return

        val connectedPeer = connectedPeerResolver(cleanPeerId)
        val isOnline = connectedPeer != null && connectedPeer.activeTransport != TransportType.NONE
        val msgId = "chat-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val item = DeviceChatItem(
            messageId = msgId,
            peerDeviceId = cleanPeerId,
            senderDeviceId = localDeviceIdProvider(),
            senderName = localDeviceNameProvider(),
            timestampMs = System.currentTimeMillis(),
            isOutgoing = true,
            kind = DeviceChatItemKind.TEXT,
            textBody = cleanText,
            status = if (isOnline) DeviceChatDeliveryStatus.READY else DeviceChatDeliveryStatus.QUEUED_OFFLINE,
            progressFraction = 1f,
            forwardedFromDeviceName = forwardedFromDeviceName
        )
        upsertItem(cleanPeerId, item)

        if (isOnline) {
            scope.launch(Dispatchers.IO) {
                val sent = onSendPacket(
                    ControlPacket.DirectChatMessagePacket(
                        messageId = item.messageId,
                        senderDeviceId = item.senderDeviceId,
                        senderName = item.senderName,
                        targetDeviceId = cleanPeerId,
                        timestampMs = item.timestampMs,
                        kind = item.kind.name,
                        textBody = item.textBody,
                        forwardedFromDeviceName = forwardedFromDeviceName
                    ),
                    cleanPeerId
                )
                if (!sent) {
                    upsertItem(cleanPeerId, item.copy(status = DeviceChatDeliveryStatus.QUEUED_OFFLINE))
                }
            }
        } else {
            onTriggerContinuousDiscoveryForOfflineTarget(cleanPeerId)
        }
    }

    fun sendMediaUriToPeer(
        peerId: String,
        peerDisplayName: String,
        sourceUri: Uri,
        captionText: String = "",
        forwardedFromDeviceName: String = ""
    ) {
        val cleanPeerId = peerId.trim()
        if (cleanPeerId.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val stagedFile = stageUriToChatMediaDir(sourceUri) ?: run {
                _state.update { it.copy(statusBannerText = "Unable to read selected file") }
                return@launch
            }
            sendLocalMediaFileToPeer(
                peerId = cleanPeerId,
                peerDisplayName = peerDisplayName,
                localFile = stagedFile,
                captionText = captionText,
                voiceDurationMs = 0L,
                forwardedFromDeviceName = forwardedFromDeviceName
            )
        }
    }

    fun sendLocalMediaFileToPeer(
        peerId: String,
        peerDisplayName: String,
        localFile: File,
        captionText: String = "",
        voiceDurationMs: Long = 0L,
         explicitKind: DeviceChatItemKind? = null,
        forwardedFromDeviceName: String = ""
    ) {
        val cleanPeerId = peerId.trim()
        if (cleanPeerId.isEmpty() || !localFile.exists()) return
        val mime = RemoteFileAndStreamServer.guessMimeType(localFile.name)
        val kind = explicitKind ?: classifyKind(mime, voiceDurationMs > 0L)
        val msgId = "chat-${System.currentTimeMillis()}-${(1000..9999).random()}"
        val connectedPeer = connectedPeerResolver(cleanPeerId)
        val isOnline = connectedPeer != null && connectedPeer.activeTransport != TransportType.NONE

        val initialItem = DeviceChatItem(
            messageId = msgId,
            peerDeviceId = cleanPeerId,
            senderDeviceId = localDeviceIdProvider(),
            senderName = localDeviceNameProvider(),
            timestampMs = System.currentTimeMillis(),
            isOutgoing = true,
            kind = kind,
            textBody = captionText,
            fileName = localFile.name,
            mimeType = mime,
            fileSizeBytes = localFile.length(),
            voiceDurationMs = voiceDurationMs,
            localFilePath = localFile.absolutePath,
            status = if (isOnline) DeviceChatDeliveryStatus.SENDING else DeviceChatDeliveryStatus.QUEUED_OFFLINE,
            progressFraction = if (isOnline) 0.1f else 0f,
            forwardedFromDeviceName = forwardedFromDeviceName
        )
        upsertItem(cleanPeerId, initialItem)

        if (isOnline && connectedPeer != null) {
            transmitMediaItemToConnectedPeer(initialItem, connectedPeer, peerDisplayName)
        } else {
            _state.update {
                it.copy(statusBannerText = "Queued '${localFile.name}' for $peerDisplayName — searching to send automatically")
            }
            onTriggerContinuousDiscoveryForOfflineTarget(cleanPeerId)
        }
    }

    private fun transmitMediaItemToConnectedPeer(
        item: DeviceChatItem,
        peer: PeerDeviceState,
        peerDisplayName: String
    ) {
        scope.launch(Dispatchers.IO) {
            val localFile = File(item.localFilePath)
            if (!localFile.exists()) {
                upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.FAILED))
                return@launch
            }
            val server = fileServerProvider()
            server.startServer()

            var livePeer = connectedPeerResolver(item.peerDeviceId) ?: peer
            val initialTransport = livePeer.activeTransport
            var peerIp = livePeer.ipAddress?.takeIf { it.isNotBlank() }
            var acquiredChatWifiLease = false

            // Instant BT -> Wi-Fi escalation for Chat files when enabled and currently on Bluetooth-only link
            if (peerIp == null && autoSwitchWifiForFilesProvider()) {
                acquiredChatWifiLease = true
                onAcquireChatWifiLease(item.peerDeviceId, initialTransport)
                _state.update {
                    it.copy(statusBannerText = "Switching to Wi-Fi to send ${item.fileName}...")
                }
                upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.SENDING, progressFraction = 0.08f))
                runCatching { onRequestInstantWifiForPeer(item.peerDeviceId) }
                var waitedMs = 0L
                while (waitedMs < WIFI_ESCALATION_WAIT_TIMEOUT_MS) {
                    delay(250L)
                    waitedMs += 250L
                    val refreshed = connectedPeerResolver(item.peerDeviceId)
                    val refreshedIp = refreshed?.ipAddress?.takeIf { it.isNotBlank() }
                    if (refreshed != null && refreshedIp != null) {
                        livePeer = refreshed
                        peerIp = refreshedIp
                        break
                    }
                }
            }

            val peerPort = if (livePeer.httpStreamPort > 0) livePeer.httpStreamPort else RemoteFileAndStreamServer.HTTP_PORT
            try {
                val localIp = server.state.value.boundIpAddress ?: RemoteFileAndStreamServer.resolveLocalHighSpeedIpv4()
                val proxyUrl = if (!localIp.isNullOrBlank()) {
                    server.registerProxyUri(Uri.fromFile(localFile), localIp) ?: ""
                } else ""

                val packet = ControlPacket.DirectChatMessagePacket(
                    messageId = item.messageId,
                    senderDeviceId = item.senderDeviceId,
                    senderName = item.senderName,
                    targetDeviceId = item.peerDeviceId,
                    timestampMs = item.timestampMs,
                    kind = item.kind.name,
                    textBody = item.textBody,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    fileSizeBytes = item.fileSizeBytes,
                    voiceDurationMs = item.voiceDurationMs,
                    remotePath = localFile.absolutePath,
                    downloadUrl = proxyUrl,
                    forwardedFromDeviceName = item.forwardedFromDeviceName
                )
                onSendPacket(packet, item.peerDeviceId)

                if (peerIp != null) {
                    val res = server.uploadFile(
                        peerHost = peerIp,
                        peerPort = peerPort,
                        remoteTargetDir = "ChatMedia",
                        localFile = localFile,
                        explicitFileName = item.fileName,
                        onProgressBytes = { sent ->
                            val frac = if (item.fileSizeBytes > 0L) (sent.toFloat() / item.fileSizeBytes.toFloat()).coerceIn(0.05f, 0.99f) else 0.5f
                            upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.SENDING, progressFraction = frac))
                        }
                    )
                    if (res.isSuccess) {
                        upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.READY, progressFraction = 1f))
                        _state.update {
                            it.copy(
                                statusBannerText = if (acquiredChatWifiLease) {
                                    "Sent ${item.fileName} over Wi-Fi · returning to Bluetooth"
                                } else {
                                    "Sent ${item.fileName} over Wi-Fi"
                                }
                            )
                        }
                        return@launch
                    }
                }
            } finally {
                if (acquiredChatWifiLease) {
                    onReleaseChatWifiLease(item.peerDeviceId)
                }
            }

            if (localFile.length() <= RemoteFileAndStreamServer.MAX_BT_SMALL_FILE_BYTES) {
                val btRes = server.sendSmallFileOverBluetooth(
                    localFile = localFile,
                    remoteTargetDir = "ChatMedia",
                    onProgressBytes = { sent ->
                        val frac = if (item.fileSizeBytes > 0L) (sent.toFloat() / item.fileSizeBytes.toFloat()).coerceIn(0.05f, 0.99f) else 0.5f
                        upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.SENDING, progressFraction = frac))
                    },
                    onSendPacket = { pkt -> onSendPacket(pkt, item.peerDeviceId) }
                )
                if (btRes.isSuccess) {
                    upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.READY, progressFraction = 1f))
                } else {
                    upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.QUEUED_OFFLINE, progressFraction = 0f))
                }
            } else {
                // Queue via file server for Wi-Fi elevation if > 4 MB and Wi-Fi handover did not finish yet
                server.enqueueOrSendUriToPeer(
                    peerId = item.peerDeviceId,
                    peerName = peerDisplayName,
                    peerIp = peerIp,
                    peerPort = peerPort,
                    isBluetoothConnected = true,
                    sourceUri = Uri.fromFile(localFile),
                    destinationDir = "ChatMedia",
                    onSendBtPacket = { pkt -> onSendPacket(pkt, item.peerDeviceId) }
                )
                upsertItem(item.peerDeviceId, item.copy(status = DeviceChatDeliveryStatus.QUEUED_OFFLINE, progressFraction = 0f))
                _state.update {
                    it.copy(statusBannerText = "Queued '${item.fileName}' — will auto-send as soon as Wi-Fi connects")
                }
            }
        }
    }

    /**
     * Automatically flushes any `QUEUED_OFFLINE` chat messages and media items for [peer]
     * as soon as the device connects or reconnects!
     */
    fun flushQueuedItemsForPeer(peer: PeerDeviceState) {
        val cleanId = peer.deviceId.trim()
        if (cleanId.isEmpty()) return
        val pending = _state.value.threadsByPeerId[cleanId].orEmpty()
            .filter { it.isOutgoing && it.status == DeviceChatDeliveryStatus.QUEUED_OFFLINE }
        if (pending.isEmpty()) return

        scope.launch(Dispatchers.IO) {
            for (item in pending) {
                if (item.kind == DeviceChatItemKind.TEXT) {
                    val sent = onSendPacket(
                        ControlPacket.DirectChatMessagePacket(
                            messageId = item.messageId,
                            senderDeviceId = item.senderDeviceId,
                            senderName = item.senderName,
                            targetDeviceId = cleanId,
                            timestampMs = item.timestampMs,
                            kind = item.kind.name,
                            textBody = item.textBody,
                            forwardedFromDeviceName = item.forwardedFromDeviceName
                        ),
                        cleanId
                    )
                    if (sent) {
                        upsertItem(cleanId, item.copy(status = DeviceChatDeliveryStatus.READY, progressFraction = 1f))
                    }
                } else {
                    transmitMediaItemToConnectedPeer(
                        item = item.copy(status = DeviceChatDeliveryStatus.SENDING),
                        peer = peer,
                        peerDisplayName = peer.customAliasName ?: peer.deviceName
                    )
                }
            }
        }
    }

    private val processedIncomingMessageIds = LinkedHashSet<String>()
    private val processedLock = Any()

    /**
     * Handles an incoming [ControlPacket.DirectChatMessagePacket] from a peer device
     * and triggers instant auto-download for voice messages, images, videos, and documents.
     */
    fun onIncomingDirectChatPacket(
        packet: ControlPacket.DirectChatMessagePacket,
        fallbackPeerId: String,
        peerIp: String?,
        peerHttpPort: Int
    ) {
        val rawCandidateId = packet.senderDeviceId.takeIf { it.isNotBlank() } ?: fallbackPeerId
        val resolvedPeer = connectedPeerResolver(rawCandidateId)
            ?: connectedPeerResolver(fallbackPeerId)
        val threadPeerId = (resolvedPeer?.deviceId?.takeIf { it.isNotBlank() } ?: rawCandidateId).trim()
        if (threadPeerId.isBlank()) return
        // Merge any earlier alias thread (e.g. bt-<MAC> / lan-<IP>) into the canonical peer ID
        if (fallbackPeerId.isNotBlank() && !fallbackPeerId.equals(threadPeerId, ignoreCase = true)) {
            mergeAliasThreadIfPresent(aliasPeerId = fallbackPeerId.trim(), canonicalPeerId = threadPeerId)
        }

        if (packet.messageId.isNotBlank()) {
            synchronized(processedLock) {
                if (!processedIncomingMessageIds.add(packet.messageId)) {
                    return
                }
                while (processedIncomingMessageIds.size > 256) {
                    val first = processedIncomingMessageIds.firstOrNull() ?: break
                    processedIncomingMessageIds.remove(first)
                }
            }
        }

        val kind = runCatching { DeviceChatItemKind.valueOf(packet.kind) }.getOrDefault(DeviceChatItemKind.TEXT)
        val hasMedia = kind != DeviceChatItemKind.TEXT && packet.fileName.isNotBlank()
        val destDir = chatMediaDirectory(context)
        val expectedFile = if (hasMedia) File(destDir, OfflineFileTransferQueue.sanitizeFileName(packet.fileName)) else null
        val alreadyExists = expectedFile != null && expectedFile.exists() && expectedFile.length() > 0L

        val incomingItem = DeviceChatItem(
            messageId = packet.messageId,
            peerDeviceId = threadPeerId,
            senderDeviceId = threadPeerId,
            senderName = packet.senderName.ifBlank { threadPeerId },
            timestampMs = packet.timestampMs,
            isOutgoing = false,
            kind = kind,
            textBody = packet.textBody,
            fileName = packet.fileName,
            mimeType = packet.mimeType,
            fileSizeBytes = packet.fileSizeBytes,
            voiceDurationMs = packet.voiceDurationMs,
            localFilePath = if (alreadyExists && expectedFile != null) expectedFile.absolutePath else "",
            remotePath = packet.remotePath,
            downloadUrl = packet.downloadUrl,
            status = if (!hasMedia || alreadyExists) DeviceChatDeliveryStatus.READY else DeviceChatDeliveryStatus.DOWNLOADING,
            progressFraction = if (!hasMedia || alreadyExists) 1f else 0.15f,
            forwardedFromDeviceName = packet.forwardedFromDeviceName
        )
        upsertItem(threadPeerId, incomingItem)
        postIncomingChatHubNotification(incomingItem, isSilentUpdate = false)

        if (hasMedia && !alreadyExists && expectedFile != null) {
            autoDownloadIncomingChatMedia(
                threadPeerId = threadPeerId,
                item = incomingItem,
                destinationFile = expectedFile,
                peerIp = peerIp,
                peerHttpPort = if (peerHttpPort > 0) peerHttpPort else RemoteFileAndStreamServer.HTTP_PORT
            )
        }
    }

    private fun finalizeDownloadedIncomingItem(
        threadPeerId: String,
        item: DeviceChatItem,
        localFile: File
    ) {
        val readyItem = item.copy(
            localFilePath = localFile.absolutePath,
            status = DeviceChatDeliveryStatus.READY,
            progressFraction = 1f
        )
        upsertItem(threadPeerId, readyItem)
        if (autoDownloadIncomingFilesProvider()) {
            saveItemToPublicDownloads(readyItem)
        }
        onSendPacket(
            ControlPacket.ChatTransferCompleteAckPacket(
                messageId = item.messageId,
                senderDeviceId = threadPeerId,
                receiverDeviceId = localDeviceIdProvider(),
                fileName = item.fileName,
                savedLocally = true
            ),
            threadPeerId
        )
        onReleaseChatWifiLease(threadPeerId)
        postIncomingChatHubNotification(readyItem, isSilentUpdate = true)
    }

    fun onIncomingTransferCompleteAck(packet: ControlPacket.ChatTransferCompleteAckPacket) {
        val peerId = packet.receiverDeviceId.ifBlank { packet.senderDeviceId }.trim()
        if (peerId.isNotEmpty()) {
            onReleaseChatWifiLease(peerId)
        }
    }

    private fun autoDownloadIncomingChatMedia(
        threadPeerId: String,
        item: DeviceChatItem,
        destinationFile: File,
        peerIp: String?,
        peerHttpPort: Int
    ) {
        scope.launch(Dispatchers.IO) {
            val dlRoot = RemoteFileAndStreamServer.defaultDownloadsDirectory(context)
            val candidates = listOf(
                destinationFile,
                File(File(dlRoot, "ChatMedia"), destinationFile.name),
                File(dlRoot, destinationFile.name)
            )
            var lastPullAttemptStep = -3
            for (waitStep in 0..24) {
                val found = candidates.firstOrNull { it.exists() && (item.fileSizeBytes <= 0L || it.length() >= item.fileSizeBytes) }
                if (found != null) {
                    if (found.absolutePath != destinationFile.absolutePath) {
                        runCatching { found.copyTo(destinationFile, overwrite = true) }
                    }
                    val finalFile = if (destinationFile.exists()) destinationFile else found
                    finalizeDownloadedIncomingItem(threadPeerId, item, finalFile)
                    return@launch
                }

                // Dynamically re-resolve peer IP on each tick so if the sender auto-switched
                // from Bluetooth to Wi-Fi right as the file was sent, we immediately pull over Wi-Fi!
                val livePeer = connectedPeerResolver(threadPeerId)
                val resolvedIp = livePeer?.ipAddress?.takeIf { it.isNotBlank() }
                    ?: peerIp?.takeIf { it.isNotBlank() }
                val resolvedPort = livePeer?.httpStreamPort?.takeIf { it > 0 } ?: peerHttpPort

                if (!resolvedIp.isNullOrBlank() &&
                    item.remotePath.isNotBlank() &&
                    (waitStep - lastPullAttemptStep) >= 3
                ) {
                    lastPullAttemptStep = waitStep
                    val dlRes = fileServerProvider().downloadFile(
                        peerHost = resolvedIp,
                        peerPort = resolvedPort,
                        remotePath = item.remotePath,
                        destinationFile = destinationFile
                    )
                    if (dlRes.isSuccess && destinationFile.exists() && destinationFile.length() > 0L) {
                        finalizeDownloadedIncomingItem(threadPeerId, item, destinationFile)
                        return@launch
                    }
                }
                delay(500L)
            }

            // Final check or Bluetooth request fallback
            val finalFound = candidates.firstOrNull { it.exists() && it.length() > 0L }
            if (finalFound != null) {
                finalizeDownloadedIncomingItem(threadPeerId, item, finalFound)
            } else if (item.remotePath.isNotBlank() && item.fileSizeBytes <= RemoteFileAndStreamServer.MAX_BT_SMALL_FILE_BYTES) {
                onSendPacket(
                    ControlPacket.BtSmallFileTransferPacket(
                        transferId = "bt-chat-${item.messageId}",
                        fileName = item.fileName,
                        remotePath = item.remotePath,
                        mimeType = item.mimeType,
                        totalSizeBytes = item.fileSizeBytes,
                        isDownloadRequest = true
                    ),
                    threadPeerId
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun postIncomingChatHubNotification(item: DeviceChatItem, isSilentUpdate: Boolean = false) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHAT_HUB_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHAT_HUB_CHANNEL_ID,
                        "Direct Chat & Received Files",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Alerts for incoming Direct Chat messages and received files"
                        enableVibration(true)
                        setShowBadge(true)
                    }
                )
            }
        }

        val notifId = CHAT_HUB_NOTIFICATION_BASE_ID + (kotlin.math.abs(item.messageId.hashCode()) % 500)
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            appContext,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissIntent = Intent(appContext, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_DISMISS_NOTIFICATION
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val dismissPi = PendingIntent.getBroadcast(
            appContext,
            notifId + 1000,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val extras = Bundle().apply {
            putBoolean("bridge_mirrored_local_only", true)
        }

        val senderDisplay = item.senderName.ifBlank { "Device" }
        val replyRemoteInput = androidx.core.app.RemoteInput.Builder(OtpActionReceiver.KEY_CHAT_REPLY_TEXT)
            .setLabel("Reply to $senderDisplay")
            .build()
        val replyIntent = Intent(appContext, OtpActionReceiver::class.java).apply {
            action = OtpActionReceiver.ACTION_REPLY_CHAT_TEXT
            putExtra(OtpActionReceiver.EXTRA_CHAT_PEER_ID, item.peerDeviceId)
            putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPi = PendingIntent.getBroadcast(
            appContext,
            notifId + 2500,
            replyIntent,
            replyFlags
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_notification_bridge, "Reply", replyPi)
            .addRemoteInput(replyRemoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val senderPerson = androidx.core.app.Person.Builder()
            .setName(senderDisplay)
            .build()
        val selfPerson = androidx.core.app.Person.Builder()
            .setName("You")
            .build()

        val builder = NotificationCompat.Builder(appContext, CHAT_HUB_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(appContext))
            .setSubText("Direct Chat")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(isSilentUpdate)
            .setWhen(item.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setShowWhen(true)
            .addExtras(extras)
            .setContentIntent(openPi)

        if (item.kind == DeviceChatItemKind.TEXT) {
            val snippet = item.textBody.trim()
            if (snippet.isEmpty()) return
            val copyIntent = Intent(appContext, OtpActionReceiver::class.java).apply {
                action = OtpActionReceiver.ACTION_COPY_TEXT
                putExtra(OtpActionReceiver.EXTRA_COPY_TEXT, snippet)
                putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            }
            val copyPi = PendingIntent.getBroadcast(
                appContext,
                notifId + 2000,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val messagingStyle = NotificationCompat.MessagingStyle(selfPerson)
                .setConversationTitle(senderDisplay)
                .addMessage(snippet, item.timestampMs, senderPerson)
            builder
                .setContentTitle(senderDisplay)
                .setContentText(snippet)
                .setStyle(messagingStyle)
                .addAction(replyAction)
                .addAction(R.drawable.ic_notification_bridge, "Copy", copyPi)
                .addAction(R.drawable.ic_notification_bridge, "Dismiss", dismissPi)
        } else {
            val fileLabel = item.fileName.ifBlank { item.kind.label }
            val sizeLabel = if (item.fileSizeBytes > 0L) {
                val kb = item.fileSizeBytes / 1024L
                if (kb >= 1024L) String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0) else "$kb KB"
            } else {
                item.kind.label
            }
            val statusSuffix = if (item.localFilePath.isNotBlank()) "Ready" else "Receiving..."
            val bodyLine = "${item.kind.label}: $fileLabel ($sizeLabel · $statusSuffix)"
            val messagingStyle = NotificationCompat.MessagingStyle(selfPerson)
                .setConversationTitle(senderDisplay)
                .addMessage(bodyLine, item.timestampMs, senderPerson)
            builder
                .setContentTitle(senderDisplay)
                .setContentText(bodyLine)
                .setStyle(messagingStyle)
                .addAction(replyAction)
            if (item.localFilePath.isNotBlank()) {
                val openFileIntent = Intent(appContext, OtpActionReceiver::class.java).apply {
                    action = OtpActionReceiver.ACTION_OPEN_CHAT_FILE
                    putExtra(OtpActionReceiver.EXTRA_FILE_PATH, item.localFilePath)
                    putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                }
                val openFilePi = PendingIntent.getBroadcast(
                    appContext,
                    notifId + 2800,
                    openFileIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val saveIntent = Intent(appContext, OtpActionReceiver::class.java).apply {
                    action = OtpActionReceiver.ACTION_SAVE_CHAT_TO_DOWNLOADS
                    putExtra(OtpActionReceiver.EXTRA_FILE_PATH, item.localFilePath)
                    putExtra(OtpActionReceiver.EXTRA_FILE_NAME, fileLabel)
                    putExtra(OtpActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                }
                val savePi = PendingIntent.getBroadcast(
                    appContext,
                    notifId + 3000,
                    saveIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder
                    .addAction(R.drawable.ic_notification_bridge, "Open", openFilePi)
                    .addAction(R.drawable.ic_notification_bridge, "Save", savePi)
            } else {
                builder.addAction(R.drawable.ic_notification_bridge, "Dismiss", dismissPi)
            }
        }

        runCatching {
            NotificationManagerCompat.from(appContext).notify(notifId, builder.build())
        }
    }

    /**
     * Called when any file finishes arriving via HTTP or Bluetooth so any matching `DOWNLOADING`
     * chat media bubble immediately flips to `READY` with its local file path.
     */
    fun onFileSavedLocally(fileName: String, savedFile: File) {
        val currentMap = _state.value.threadsByPeerId
        currentMap.forEach { (peerId, items) ->
            items.filter {
                it.fileName.equals(fileName, ignoreCase = true) &&
                    (it.status == DeviceChatDeliveryStatus.DOWNLOADING || it.localFilePath.isBlank())
            }.forEach { item ->
                finalizeDownloadedIncomingItem(peerId, item, savedFile)
            }
        }
    }

    /**
     * Copies a received chat/media file into the public `Downloads/Bridge` folder and indexes it in MediaStore.
     */
    fun saveItemToPublicDownloads(item: DeviceChatItem): Boolean {
        val source = File(item.localFilePath)
        if (!source.exists()) {
            _state.update { it.copy(statusBannerText = "File is still downloading") }
            return false
        }
        val publicDownloads = RemoteFileAndStreamServer.defaultDownloadsDirectory(context).apply { mkdirs() }
        val target = File(publicDownloads, item.fileName.ifBlank { source.name })
        return runCatching {
            if (source.canonicalPath != target.canonicalPath) {
                source.copyTo(target, overwrite = true)
            }
            runCatching {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(target.absolutePath),
                    arrayOf(item.mimeType.ifBlank { RemoteFileAndStreamServer.guessMimeType(target.name) }),
                    null
                )
            }
            upsertItem(
                item.peerDeviceId,
                item.copy(
                    localFilePath = target.absolutePath,
                    savedToDownloads = true
                )
            )
            _state.update { it.copy(statusBannerText = "Saved '${target.name}' to Downloads/Bridge") }
            true
        }.getOrDefault(false)
    }

    /**
     * Forwards any chat text or media item to another connected or non-connected device.
     * If the target device is not currently connected, queues it in that device's chat thread
     * and triggers continuous background discovery so it sends automatically when found.
     */
    fun forwardItemToPeer(
        item: DeviceChatItem,
        targetPeerId: String,
        targetPeerDisplayName: String,
        sourceDeviceDisplayName: String
    ) {
        val cleanTargetId = targetPeerId.trim()
        if (cleanTargetId.isEmpty()) return
        val originLabel = item.forwardedFromDeviceName.ifBlank { sourceDeviceDisplayName }
        _state.update { it.copy(forwardCandidateItem = null) }

        if (item.kind == DeviceChatItemKind.TEXT || item.localFilePath.isBlank()) {
            sendTextMessage(
                peerId = cleanTargetId,
                text = item.textBody,
                forwardedFromDeviceName = originLabel
            )
            _state.update { it.copy(statusBannerText = "Forwarded to $targetPeerDisplayName") }
        } else {
            val file = File(item.localFilePath)
            if (file.exists()) {
                sendLocalMediaFileToPeer(
                    peerId = cleanTargetId,
                    peerDisplayName = targetPeerDisplayName,
                    localFile = file,
                    captionText = item.textBody,
                    voiceDurationMs = item.voiceDurationMs,
                    explicitKind = item.kind,
                    forwardedFromDeviceName = originLabel
                )
            } else {
                _state.update { it.copy(statusBannerText = "Wait for auto-download to finish before forwarding") }
            }
        }
    }

    fun deleteChatItem(peerId: String, messageId: String, notifyPeer: Boolean = true) {
        val cleanPeerId = peerId.trim()
        val updatedList = _state.value.threadsByPeerId[cleanPeerId].orEmpty().filterNot { it.messageId == messageId }
        val nextMap = _state.value.threadsByPeerId + (cleanPeerId to updatedList)
        _state.update { it.copy(threadsByPeerId = nextMap) }
        persistThreadsToDisk(nextMap)
        if (notifyPeer) {
            scope.launch(Dispatchers.IO) {
                onSendPacket(
                    ControlPacket.DirectChatDeletePacket(
                        messageId = messageId,
                        senderDeviceId = localDeviceIdProvider(),
                        targetDeviceId = cleanPeerId
                    ),
                    cleanPeerId
                )
            }
        }
    }

    /**
     * Permanently wipes every chat message and cached local chat media file associated
     * with a forgotten peer (including any transport alias keys).
     */
    fun deleteAllChatsForPeer(peerId: String, aliasIds: Set<String> = emptySet()) {
        val keysToPurge = (aliasIds + peerId)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (keysToPurge.isEmpty()) return

        val filesToDelete = mutableListOf<String>()
        _state.update { cur ->
            val remaining = LinkedHashMap<String, List<DeviceChatItem>>()
            cur.threadsByPeerId.forEach { (key, items) ->
                val matches = keysToPurge.any { it.equals(key, ignoreCase = true) }
                if (matches) {
                    items.forEach { item ->
                        if (item.localFilePath.isNotBlank()) filesToDelete += item.localFilePath
                    }
                } else {
                    remaining[key] = items
                }
            }
            persistThreadsToDisk(remaining)
            cur.copy(
                threadsByPeerId = remaining,
                forwardCandidateItem = cur.forwardCandidateItem?.takeUnless { cand ->
                    keysToPurge.any { it.equals(cand.peerDeviceId, ignoreCase = true) }
                }
            )
        }
        scope.launch(Dispatchers.IO) {
            filesToDelete.forEach { path ->
                runCatching {
                    val f = File(path)
                    if (f.exists() && f.absolutePath.contains("ChatMedia", ignoreCase = true)) {
                        f.delete()
                    }
                }
            }
        }
    }

    private fun mergeAliasThreadIfPresent(aliasPeerId: String, canonicalPeerId: String) {
        val current = _state.value.threadsByPeerId
        val aliasItems = current[aliasPeerId].orEmpty()
        if (aliasItems.isEmpty()) return
        _state.update { cur ->
            val existingCanonical = cur.threadsByPeerId[canonicalPeerId].orEmpty()
            val merged = (existingCanonical + aliasItems.map { it.copy(peerDeviceId = canonicalPeerId) })
                .associateBy { it.messageId }
                .values
                .sortedBy { it.timestampMs }
                .takeLast(MAX_ITEMS_PER_PEER)
            val nextMap = (cur.threadsByPeerId - aliasPeerId) + (canonicalPeerId to merged)
            persistThreadsToDisk(nextMap)
            cur.copy(threadsByPeerId = nextMap)
        }
    }

    fun onIncomingDirectChatDelete(packet: ControlPacket.DirectChatDeletePacket, fallbackPeerId: String) {
        val peerId = packet.senderDeviceId.ifBlank { fallbackPeerId }
        if (peerId.isNotBlank()) {
            deleteChatItem(peerId, packet.messageId, notifyPeer = false)
        }
    }

    // Voice Note Recording & Inline Audio Playback
    fun startVoiceNoteRecording(peerId: String): Boolean {
        stopVoiceNoteRecording(sendToPeer = false, peerDisplayName = "")
        val outFile = File(chatMediaDirectory(context), "voice_${System.currentTimeMillis()}.m4a")
        return runCatching {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(96_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()
            activeRecorder = recorder
            activeRecordingFile = outFile
            recordingStartMs = System.currentTimeMillis()
            _state.update {
                it.copy(
                    isRecordingVoice = true,
                    recordingPeerId = peerId,
                    recordingElapsedMs = 0L
                )
            }
            recordingTimerJob = scope.launch {
                while (_state.value.isRecordingVoice) {
                    delay(200L)
                    _state.update {
                        it.copy(recordingElapsedMs = (System.currentTimeMillis() - recordingStartMs).coerceAtLeast(0L))
                    }
                }
            }
            true
        }.getOrElse {
            _state.update { it.copy(statusBannerText = "Microphone unavailable — check Record Audio permission") }
            false
        }
    }

    fun stopVoiceNoteRecording(sendToPeer: Boolean, peerDisplayName: String) {
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        val peerId = _state.value.recordingPeerId
        val durationMs = (System.currentTimeMillis() - recordingStartMs).coerceAtLeast(800L)
        val recordedFile = activeRecordingFile
        runCatching {
            activeRecorder?.stop()
        }
        runCatching {
            activeRecorder?.release()
        }
        activeRecorder = null
        activeRecordingFile = null
        _state.update {
            it.copy(
                isRecordingVoice = false,
                recordingPeerId = null,
                recordingElapsedMs = 0L
            )
        }
        if (sendToPeer && !peerId.isNullOrBlank() && recordedFile != null && recordedFile.exists() && recordedFile.length() > 0L) {
            sendLocalMediaFileToPeer(
                peerId = peerId,
                peerDisplayName = peerDisplayName,
                localFile = recordedFile,
                captionText = "Voice message",
                voiceDurationMs = durationMs,
                explicitKind = DeviceChatItemKind.VOICE
            )
        } else {
            runCatching { recordedFile?.delete() }
        }
    }

    fun togglePlayVoiceOrAudioItem(item: DeviceChatItem) {
        if (_state.value.playingMessageId == item.messageId) {
            stopAudioPlayback()
            return
        }
        stopAudioPlayback()
        val file = File(item.localFilePath)
        if (!file.exists()) {
            _state.update { it.copy(statusBannerText = "Audio file not downloaded yet") }
            return
        }
        runCatching {
            val player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopAudioPlayback()
                }
                prepare()
                start()
            }
            activePlayer = player
            _state.update { it.copy(playingMessageId = item.messageId) }
        }.onFailure {
            stopAudioPlayback()
        }
    }

    fun stopAudioPlayback() {
        runCatching { activePlayer?.stop() }
        runCatching { activePlayer?.release() }
        activePlayer = null
        _state.update { it.copy(playingMessageId = null) }
    }

    private fun stageUriToChatMediaDir(sourceUri: Uri): File? {
        val (displayName, _) = OfflineFileTransferQueue.resolveUriDisplayNameAndSize(context, sourceUri)
        val safeName = OfflineFileTransferQueue.sanitizeFileName(displayName)
        val dir = chatMediaDirectory(context)
        val outFile = File(dir, "${System.currentTimeMillis()}_$safeName")
        val copied = runCatching {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                }
            } ?: -1L
        }.getOrDefault(-1L)
        return if (copied >= 0L && outFile.exists()) outFile else null
    }

    private fun classifyKind(mime: String, isVoiceNote: Boolean): DeviceChatItemKind {
        if (isVoiceNote) return DeviceChatItemKind.VOICE
        val lower = mime.lowercase()
        return when {
            lower.startsWith("image/") -> DeviceChatItemKind.IMAGE
            lower.startsWith("video/") -> DeviceChatItemKind.VIDEO
            lower.startsWith("audio/") -> DeviceChatItemKind.VOICE
            else -> DeviceChatItemKind.DOCUMENT
        }
    }

    private fun upsertItem(peerId: String, item: DeviceChatItem) {
        val cleanId = peerId.trim()
        if (cleanId.isEmpty()) return
        _state.update { cur ->
            val list = cur.threadsByPeerId[cleanId].orEmpty().toMutableList()
            val idx = list.indexOfFirst { it.messageId == item.messageId }
            if (idx >= 0) {
                list[idx] = item
            } else {
                list.add(item)
            }
            val sorted = list.sortedBy { it.timestampMs }.takeLast(MAX_ITEMS_PER_PEER)
            val nextMap = cur.threadsByPeerId + (cleanId to sorted)
            persistThreadsToDisk(nextMap)
            cur.copy(threadsByPeerId = nextMap)
        }
    }

    private fun persistThreadsToDisk(map: Map<String, List<DeviceChatItem>>) {
        val encoded = runCatching { PacketCodec.json.encodeToString(map) }.getOrDefault("{}")
        prefs.edit().putString(KEY_THREADS_JSON, encoded).apply()
    }

    private fun loadThreadsFromDisk(): Map<String, List<DeviceChatItem>> {
        val raw = prefs.getString(KEY_THREADS_JSON, "{}").orEmpty()
        return runCatching {
            PacketCodec.json.decodeFromString<Map<String, List<DeviceChatItem>>>(raw)
        }.getOrDefault(emptyMap())
    }

    companion object {
        @Volatile
        var activeInstance: DeviceChatAndMediaHubStore? = null
            private set

        private const val PREFS_NAME = "bridge_device_chat_hub"
        private const val KEY_THREADS_JSON = "threads_by_peer_json"
        private const val MAX_ITEMS_PER_PEER = 150
        const val WIFI_ESCALATION_WAIT_TIMEOUT_MS = 12_000L
        const val CHAT_HUB_CHANNEL_ID = "bridge_chat_hub_channel"
        const val CHAT_HUB_NOTIFICATION_BASE_ID = 7900

        fun chatMediaDirectory(context: Context): File {
            val base = RemoteFileAndStreamServer.defaultDownloadsDirectory(context)
            return File(base, "ChatMedia").apply { mkdirs() }
        }
    }
}
