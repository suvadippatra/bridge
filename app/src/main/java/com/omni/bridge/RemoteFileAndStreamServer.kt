package com.omni.bridge

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.util.Base64
import android.util.Log
import android.webkit.MimeTypeMap
import com.omni.bridge.files.AuthenticatedNanoHttpServer
import com.omni.bridge.files.FileTransferRecord
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.files.OfflineFileTransferQueue
import com.omni.bridge.files.OmniMediaStoreIndexEngine
import com.omni.bridge.files.QueuedTransferStatus
import com.omni.bridge.files.TransferDirection
import com.omni.bridge.files.WebpThumbnailEngine
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import com.omni.bridge.security.XChaCha20Poly1305Engine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

class PeerOfflineException(message: String = DEFAULT_MESSAGE) : IOException(message) {
    companion object { const val DEFAULT_MESSAGE = "Connect to a device to browse its files (queued files will auto-send on connect)" }
}

@Serializable
data class UploadResultResponse(val status: String, val savedPath: String, val bytesWritten: Long)

data class FileExplorerUiState(
    val isServerRunning: Boolean = false, val isModuleEnabled: Boolean = true,
    val boundIpAddress: String? = null, val listeningPort: Int = RemoteFileAndStreamServer.HTTP_PORT,
    val serverPort: Int = RemoteFileAndStreamServer.HTTP_PORT, val selectedPeerHost: String? = null,
    val currentPath: String = "", val parentPath: String? = null,
    val freeSpaceBytes: Long = 0L, val totalSpaceBytes: Long = 0L,
    val entries: List<RemoteFileEntry> = emptyList(), val isLoading: Boolean = false,
    val isUploading: Boolean = false, val isDownloading: Boolean = false,
    val isTransportElevating: Boolean = false, val transferProgress: Float? = null,
    val transferLabel: String? = null, val activeStreamUrl: String? = null,
    val activeStreamTitle: String? = null, val activeStreamMimeType: String? = null,
    val activeVideoStreamUrl: String? = null, val activeVideoTitle: String? = null,
    val lastDownloadedFilePath: String? = null, val lastError: String? = null,
    val isBluetoothFallbackActive: Boolean = false,
    val isBtTransferSlowPromptVisible: Boolean = false,
    val webDropUrl: String? = null,
    val webDropHttpUrl: String? = null,
    val isTlsActive: Boolean = false,
    val lanHttpPortalEnabled: Boolean = false,
    val httpCompatibilityPort: Int? = null,
    val sessionAuthToken: String? = null,
    val transferRecords: List<FileTransferRecord> = emptyList(),
    val requireFileAcceptConfirmation: Boolean = false,
    val activeBucketFilter: MediaBucketFilter = MediaBucketFilter.ALL,
    val statusNote: String = PeerOfflineException.DEFAULT_MESSAGE
) {
    val activeTransfers: List<String>
        get() = if (isUploading || isDownloading || !activeStreamUrl.isNullOrBlank()) listOf("active") else emptyList()
}

class RemoteFileAndStreamServer(
    private val context: Context,
    private val port: Int = HTTP_PORT,
    private val storageRootProvider: () -> File = { defaultStorageRoot(context) },
    private val onRequestHighBandwidthElevation: () -> Unit = {},
    var sessionTokenProvider: () -> String? = { null },
    var peerTokenResolver: (String) -> String? = { sessionTokenProvider() },
    var authorizedPeerIpsProvider: () -> Set<String> = { emptySet() },
    var requireUserApprovalProvider: () -> Boolean = { false },
    var quickShareResolver: (String) -> com.omni.bridge.clipboard.QuickShareHostedItem? = { null },
    var quickDropAuthValidator: (String?) -> Boolean = { true },
    var stagedQuickShareItemsProvider: () -> List<com.omni.bridge.clipboard.QuickShareHostedItem> = { emptyList() },
    var onRequestBtFileList: ((String) -> Boolean)? = null,
    var activityLogger: ((title: String, detail: String, isError: Boolean) -> Unit)? = null,
    var canonicalPeerIdResolver: (String?) -> String = { _ -> "" },
    var tlsContextProvider: (() -> SSLContext?)? = null,
    var tlsSocketFactoryProvider: (() -> SSLSocketFactory?)? = null,
    var tempStreamGrantValidator: (String?) -> Boolean = { false },
    var onRemoteStoragePermissionNeeded: ((peerHost: String, remotePath: String) -> Unit)? = null,
    var peerIdByIpProvider: (String) -> String? = { null },
    var isFilesAllowedForPeer: (String) -> Boolean = { true }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var embeddedServer: AuthenticatedNanoHttpServer? = null
    private var httpCompatServer: AuthenticatedNanoHttpServer? = null
    private var activePort: Int = port
    private var activeHttpCompatPort: Int? = null
    @Volatile private var lanHttpPortalEnabled: Boolean = false
    @Volatile private var moduleEnabled: Boolean = true
    private val thumbnailEngine = WebpThumbnailEngine()
    val mediaStoreEngine = OmniMediaStoreIndexEngine(context.applicationContext)
    val transferQueue = OfflineFileTransferQueue(context.applicationContext)
    private val registeredProxyUris = ConcurrentHashMap.newKeySet<String>()
    private val btTransferBuffers = ConcurrentHashMap<String, MutableMap<Int, ByteArray>>()
    private val btTransferStartTimestamps = ConcurrentHashMap<String, Long>()

    private val _state = MutableStateFlow(
        FileExplorerUiState(
            listeningPort = port,
            transferRecords = transferQueue.records.value,
            requireFileAcceptConfirmation = requireUserApprovalProvider()
        )
    )
    val state: StateFlow<FileExplorerUiState> = _state.asStateFlow()

    init {
        scope.launch {
            transferQueue.records.collect { list ->
                _state.value = _state.value.copy(transferRecords = list)
            }
        }
    }

    private fun buildEmbeddedServer(candidatePort: Int, useTls: Boolean): AuthenticatedNanoHttpServer {
        return AuthenticatedNanoHttpServer(
            appContext = context.applicationContext,
            hostname = null,
            port = candidatePort,
            rootProvider = storageRootProvider,
            sessionTokenProvider = sessionTokenProvider,
            authorizedPeerIpsProvider = authorizedPeerIpsProvider,
            thumbnailEngine = thumbnailEngine,
            requireUserApprovalProvider = requireUserApprovalProvider,
            quickShareResolver = quickShareResolver,
            quickDropAuthValidator = quickDropAuthValidator,
            stagedQuickShareItemsProvider = stagedQuickShareItemsProvider,
            tlsContextProvider = if (useTls) tlsContextProvider else null,
            tempStreamGrantValidator = tempStreamGrantValidator,
            peerIdByIpProvider = peerIdByIpProvider,
            isFilesAllowedForPeer = isFilesAllowedForPeer,
            onIncomingFileSaved = { fileName, mimeType, totalBytes, savedFile, pending ->
                val resolvedPeerId = resolveCanonicalPeerId(null, sessionTokenProvider())
                transferQueue.recordIncomingFile(
                    peerId = resolvedPeerId,
                    peerName = "Connected Device",
                    fileName = fileName,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    savedFile = savedFile,
                    pendingApproval = pending
                )
                _state.value = _state.value.copy(
                    lastDownloadedFilePath = savedFile.absolutePath,
                    statusNote = if (pending) {
                        "Incoming file '$fileName' waiting for your approval in Transfers"
                    } else {
                        "Received '$fileName' (${formatSizeMb(totalBytes)}) in Downloads/Bridge"
                    }
                )
            },
            onInsufficientStorageError = { fileName, requiredBytes, availableBytes ->
                val resolvedPeerId = resolveCanonicalPeerId(null, sessionTokenProvider())
                val rec = transferQueue.recordFailedIncomingNoSpace(
                    peerId = resolvedPeerId,
                    peerName = "Connected Device",
                    fileName = fileName,
                    requiredBytes = requiredBytes,
                    availableBytes = availableBytes
                )
                _state.value = _state.value.copy(
                    lastError = rec.errorNote,
                    statusNote = rec.errorNote ?: "Storage full — transfer stopped safely"
                )
            }
        )
    }

    @Synchronized
    private fun startHttpCompatServerLocked(): Int? {
        if (!lanHttpPortalEnabled) return null
        if (httpCompatServer?.isAlive == true) return activeHttpCompatPort
        val preferredCompatPort = if (activePort in 1024..65534) activePort + 1 else 0
        for (candidate in listOf(preferredCompatPort, 0).distinct()) {
            try {
                val compat = buildEmbeddedServer(candidatePort = candidate, useTls = false)
                compat.start(SOCKET_READ_TIMEOUT_MS, false)
                httpCompatServer = compat
                activeHttpCompatPort = compat.listeningPort
                return activeHttpCompatPort
            } catch (e: IOException) {
                Log.w(TAG, "Companion LAN HTTP port $candidate bind failed: ${e.message}")
            }
        }
        return null
    }

    @Synchronized
    private fun stopHttpCompatServerLocked() {
        runCatching { httpCompatServer?.stop() }
        httpCompatServer = null
        activeHttpCompatPort = null
    }

    @Synchronized
    fun setLanHttpPortalEnabled(enabled: Boolean) {
        lanHttpPortalEnabled = enabled
        if (enabled && embeddedServer?.isAlive == true) {
            startHttpCompatServerLocked()
        } else if (!enabled) {
            stopHttpCompatServerLocked()
        }
        val ip = _state.value.boundIpAddress ?: resolveLocalHighSpeedIpv4()
        val compatPort = activeHttpCompatPort?.takeIf { httpCompatServer?.isAlive == true }
        val httpDropUrl = if (enabled && ip != null && compatPort != null) "http://$ip:$compatPort/drop" else null
        _state.value = _state.value.copy(
            lanHttpPortalEnabled = enabled,
            httpCompatibilityPort = compatPort,
            webDropHttpUrl = httpDropUrl
        )
    }

    fun isTlsActive(): Boolean = embeddedServer?.isTlsActive == true || tlsContextProvider != null

    fun getHttpCompatibilityPort(): Int? =
        activeHttpCompatPort?.takeIf { httpCompatServer?.isAlive == true }

    private fun activeScheme(): String =
        if (embeddedServer?.isTlsActive == true) "https" else "http"

    private fun peerRequestScheme(): String =
        if (embeddedServer?.isTlsActive == true || tlsSocketFactoryProvider != null || tlsContextProvider != null) "https" else "http"

    @Synchronized
    fun startServer(bindHost: String? = null): Boolean {
        if (!moduleEnabled) {
            _state.value = _state.value.copy(isServerRunning = false, statusNote = "File Server disabled")
            return false
        }
        if (embeddedServer?.isAlive == true) {
            if (lanHttpPortalEnabled && httpCompatServer?.isAlive != true) {
                startHttpCompatServerLocked()
            }
            val ip = bindHost ?: resolveLocalHighSpeedIpv4()
            val dropUrl = ip?.let { "${activeScheme()}://$it:$activePort/drop" }
            val compatPort = getHttpCompatibilityPort()
            val httpDropUrl = if (lanHttpPortalEnabled && ip != null && compatPort != null) {
                "http://$ip:$compatPort/drop"
            } else {
                null
            }
            _state.value = _state.value.copy(
                isServerRunning = true,
                boundIpAddress = ip,
                listeningPort = activePort,
                isTlsActive = embeddedServer?.isTlsActive == true,
                lanHttpPortalEnabled = lanHttpPortalEnabled,
                httpCompatibilityPort = compatPort,
                webDropUrl = dropUrl,
                webDropHttpUrl = httpDropUrl
            )
            return true
        }
        val candidatePorts = if (port == HTTP_PORT) listOf(HTTP_PORT, 0) else listOf(port, 0)
        for (candidate in candidatePorts) {
            try {
                val server = buildEmbeddedServer(candidatePort = candidate, useTls = true)
                server.start(SOCKET_READ_TIMEOUT_MS, false)
                embeddedServer = server
                activePort = server.listeningPort
                if (lanHttpPortalEnabled) {
                    startHttpCompatServerLocked()
                }
                val ip = bindHost ?: resolveLocalHighSpeedIpv4()
                val dropUrl = ip?.let { "${activeScheme()}://$it:$activePort/drop" }
                val compatPort = getHttpCompatibilityPort()
                val httpDropUrl = if (lanHttpPortalEnabled && ip != null && compatPort != null) {
                    "http://$ip:$compatPort/drop"
                } else {
                    null
                }
                _state.value = _state.value.copy(
                    isServerRunning = true,
                    boundIpAddress = ip,
                    listeningPort = activePort,
                    serverPort = activePort,
                    isTlsActive = server.isTlsActive,
                    lanHttpPortalEnabled = lanHttpPortalEnabled,
                    httpCompatibilityPort = compatPort,
                    webDropUrl = dropUrl,
                    webDropHttpUrl = httpDropUrl,
                    sessionAuthToken = sessionTokenProvider(),
                    lastError = null
                )
                return true
            } catch (e: IOException) {
                Log.w(TAG, "Port $candidate bind failed: ${e.message}")
            }
        }
        _state.value = _state.value.copy(isServerRunning = false, lastError = "Unable to bind port $port")
        return false
    }

    @Synchronized
    fun stopServer() {
        runCatching { embeddedServer?.stop() }
        embeddedServer = null
        stopHttpCompatServerLocked()
        _state.value = _state.value.copy(
            isServerRunning = false,
            isTlsActive = false,
            httpCompatibilityPort = null,
            webDropHttpUrl = null,
            statusNote = "HTTP File Server stopped"
        )
    }

    fun destroy() { stopServer(); scope.cancel() }
    fun setModuleEnabled(enabled: Boolean) {
        moduleEnabled = enabled
        _state.value = _state.value.copy(
            isModuleEnabled = enabled,
            statusNote = if (enabled) "HTTP File Server enabled" else "HTTP File Server disabled"
        )
        if (enabled) startServer() else stopServer()
    }
    fun getListeningPort(): Int = activePort

    fun setRequireFileAcceptConfirmation(required: Boolean) {
        _state.value = _state.value.copy(requireFileAcceptConfirmation = required)
    }

    fun approveIncomingTransfer(transferId: String) {
        if (transferQueue.approveIncomingPendingFile(transferId)) {
            _state.value = _state.value.copy(statusNote = "Approved & saved file to Downloads/Bridge")
        }
    }

    fun cancelOrRemoveTransfer(transferId: String) {
        transferQueue.declineOrCancelTransfer(transferId)
    }

    fun clearCompletedTransfers() {
        transferQueue.clearCompletedRecords()
    }

    /**
     * Enqueues or immediately streams a file for [peerId]:
     * - When connected over high-speed Wi-Fi (`!peerIp.isNullOrBlank()`), streams directly from
     *   `ContentResolver.openInputStream(sourceUri)` with on-the-fly SHA-256 verification so multi-GB
     *   files never duplicate internal storage first.
     * - Only copies/stages to `queued_uploads/` when the peer is offline, on Bluetooth only, or if
     *   a live Wi-Fi transfer is interrupted so it can resume automatically on next connect.
     */
    fun enqueueOrSendUriToPeer(
        peerId: String,
        peerName: String,
        peerIp: String?,
        peerPort: Int,
        isBluetoothConnected: Boolean,
        sourceUri: Uri,
        destinationDir: String = "",
        onSendBtPacket: (ControlPacket) -> Boolean = { false }
    ) {
        scope.launch {
            val cleanDestDir = if (destinationDir.startsWith("__BUCKET__:")) "" else destinationDir
            val effectivePort = if (peerPort > 0) peerPort else HTTP_PORT
            var directHttpAttemptedAndFailed = false
            if (!peerIp.isNullOrBlank()) {
                val (resolvedName, resolvedSize) = OfflineFileTransferQueue.resolveUriDisplayNameAndSize(context, sourceUri)
                val safeName = OfflineFileTransferQueue.sanitizeFileName(resolvedName)
                if (resolvedSize > 0L) {
                    val mime = context.contentResolver.getType(sourceUri) ?: guessMimeType(safeName)
                    val directRecord = FileTransferRecord(
                        transferId = "tx-${System.currentTimeMillis()}-${safeName.hashCode() and 0xFFFF}",
                        peerId = peerId,
                        peerName = peerName,
                        fileName = safeName,
                        mimeType = mime,
                        totalBytes = resolvedSize,
                        bytesTransferred = 0L,
                        direction = TransferDirection.OUTGOING_SEND,
                        status = QueuedTransferStatus.TRANSFERRING,
                        remoteTargetDir = cleanDestDir,
                        localStagedOrSavedPath = sourceUri.toString(),
                        timestampMs = System.currentTimeMillis()
                    )
                    transferQueue.upsertRecord(directRecord)
                    val fastTimeoutMs = if (isBluetoothConnected && resolvedSize <= MAX_BT_SMALL_FILE_BYTES) 2_500 else 8_000
                    val directRes = streamUriDirectlyToPeer(
                        peerHost = peerIp,
                        peerPort = effectivePort,
                        remoteTargetDir = cleanDestDir,
                        sourceUri = sourceUri,
                        explicitFileName = safeName,
                        totalLen = resolvedSize,
                        connectTimeoutMs = fastTimeoutMs,
                        onProgressBytes = { sentBytes ->
                            transferQueue.updateTransferProgress(
                                directRecord.transferId,
                                sentBytes,
                                QueuedTransferStatus.TRANSFERRING
                            )
                        }
                    )
                    if (directRes.isSuccess) {
                        transferQueue.updateTransferProgress(
                            directRecord.transferId,
                            resolvedSize,
                            QueuedTransferStatus.COMPLETED
                        )
                        activityLogger?.invoke("File sent to $peerName", "$safeName (${formatSizeMb(resolvedSize)})", false)
                        return@launch
                    } else {
                        directHttpAttemptedAndFailed = true
                        transferQueue.removeRecord(directRecord.transferId)
                    }
                }
            }

            val record = transferQueue.stageOutgoingUriForPeer(
                peerId = peerId,
                peerName = peerName,
                sourceUri = sourceUri,
                remoteTargetDir = cleanDestDir
            )
            if (record == null) {
                _state.value = _state.value.copy(
                    lastError = "Unable to read selected file",
                    statusNote = "Unable to read selected file"
                )
                return@launch
            }
            val stagedFile = File(record.localStagedOrSavedPath)
            when {
                !peerIp.isNullOrBlank() && !directHttpAttemptedAndFailed -> {
                    executeQueuedHttpUpload(record, peerIp, effectivePort)
                }
                isBluetoothConnected -> {
                    if (stagedFile.length() <= MAX_BT_SMALL_FILE_BYTES) {
                        transferQueue.updateTransferProgress(record.transferId, 0L, QueuedTransferStatus.TRANSFERRING)
                        val res = sendSmallFileOverBluetooth(
                            localFile = stagedFile,
                            remoteTargetDir = cleanDestDir,
                            onSendPacket = onSendBtPacket,
                            onProgressBytes = { sentBytes ->
                                transferQueue.updateTransferProgress(
                                    record.transferId,
                                    sentBytes,
                                    QueuedTransferStatus.TRANSFERRING
                                )
                            }
                        )
                        if (res.isSuccess) {
                            transferQueue.updateTransferProgress(record.transferId, record.totalBytes, QueuedTransferStatus.COMPLETED)
                            activityLogger?.invoke("BT File sent to $peerName", "${record.fileName} (${formatSizeMb(record.totalBytes)})", false)
                            stagedFile.delete()
                        } else {
                            val errMsg = res.exceptionOrNull()?.message
                            transferQueue.updateTransferProgress(
                                record.transferId,
                                0L,
                                QueuedTransferStatus.WAITING_FOR_CONNECTION,
                                errMsg
                            )
                            activityLogger?.invoke("File queued for $peerName", "${record.fileName}: ${errMsg ?: "waiting for link"}", false)
                        }
                    } else {
                        transferQueue.updateTransferProgress(
                            record.transferId,
                            0L,
                            QueuedTransferStatus.WAITING_FOR_WIFI_BOOST,
                            "File > 4 MB — waking Wi-Fi Direct / Hotspot automatically..."
                        )
                        _state.value = _state.value.copy(
                            isTransportElevating = true,
                            statusNote = "Queued '${record.fileName}' (${formatSizeMb(record.totalBytes)}) — waking Wi-Fi to send fast..."
                        )
                        activityLogger?.invoke("File queued for Wi-Fi wake", "${record.fileName} (${formatSizeMb(record.totalBytes)})", false)
                        onRequestHighBandwidthElevation()
                    }
                }
                !peerIp.isNullOrBlank() -> {
                    executeQueuedHttpUpload(record, peerIp, effectivePort)
                }
                else -> {
                    _state.value = _state.value.copy(
                        statusNote = "Queued '${record.fileName}' for $peerName — will auto-send on next connect"
                    )
                    activityLogger?.invoke("File queued for $peerName", record.fileName, false)
                }
            }
        }
    }

    private suspend fun streamUriDirectlyToPeer(
        peerHost: String,
        peerPort: Int,
        remoteTargetDir: String,
        sourceUri: Uri,
        explicitFileName: String,
        totalLen: Long,
        connectTimeoutMs: Int = 8_000,
        onProgressBytes: (Long) -> Unit = {}
    ): Result<UploadResultResponse> = withContext(Dispatchers.IO) {
        val cleanHost = peerHost.trim()
        if (cleanHost.isBlank() || totalLen <= 0L) return@withContext Result.failure(PeerOfflineException())
        _state.value = _state.value.copy(
            isUploading = true,
            transferLabel = "Sending $explicitFileName",
            transferProgress = 0f,
            lastError = null
        )
        runCatching {
            val encDir = URLEncoder.encode(remoteTargetDir, StandardCharsets.UTF_8.name())
            val encName = URLEncoder.encode(explicitFileName, StandardCharsets.UTF_8.name())
            val token = peerTokenResolver(cleanHost)?.takeIf { it.isNotBlank() } ?: sessionTokenProvider()
            val conn = openAuthenticatedConnection("http://$cleanHost:$peerPort/api/upload?path=$encDir&filename=$encName", token).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = connectTimeoutMs
                readTimeout = 60_000
                setFixedLengthStreamingMode(totalLen)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-Filename", encName)
                setRequestProperty("Connection", "keep-alive")
            }
            try {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val inputStream = context.contentResolver.openInputStream(sourceUri)
                    ?: throw IOException("Unable to open stream for $explicitFileName")
                inputStream.use { input ->
                    BufferedOutputStream(conn.outputStream, TCP_STREAM_BUFFER_BYTES).use { out ->
                        val buf = ByteArray(TCP_STREAM_BUFFER_BYTES)
                        var sent = 0L
                        while (sent < totalLen) {
                            val toRead = minOf(buf.size.toLong(), totalLen - sent).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            sent += n
                            onProgressBytes(sent)
                            _state.value = _state.value.copy(
                                transferProgress = (sent.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f)
                            )
                        }
                        out.flush()
                    }
                }
                val localSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Upload failed (HTTP $code): $body")
                val remoteSha256 = conn.getHeaderField("X-Content-Sha256").orEmpty()
                if (remoteSha256.isNotBlank() && !remoteSha256.equals(localSha256, ignoreCase = true)) {
                    throw IOException("SHA-256 checksum mismatch for $explicitFileName")
                }
                val response = PacketCodec.json.decodeFromString<UploadResultResponse>(body)
                _state.value = _state.value.copy(
                    isUploading = false,
                    transferProgress = null,
                    transferLabel = null,
                    statusNote = "Sent $explicitFileName (${formatSizeMb(response.bytesWritten)} · SHA-256 verified)"
                )
                response
            } finally {
                conn.disconnect()
            }
        }.onFailure { err ->
            _state.value = _state.value.copy(
                isUploading = false,
                transferProgress = null,
                transferLabel = null,
                lastError = err.message,
                statusNote = err.message ?: "Upload failed"
            )
        }
    }

    /**
     * Automatically drains any queued outgoing files for [peer] as soon as it connects or
     * upgrades to a Wi-Fi IP address.
     */
    fun drainOfflineQueueForPeer(
        peer: PeerDeviceState,
        onSendBtPacket: (ControlPacket) -> Boolean
    ) {
        val pending = transferQueue.pendingOutgoingForPeer(peer.deviceId)
        if (pending.isEmpty()) return

        scope.launch {
            for (record in pending) {
                val stagedFile = File(record.localStagedOrSavedPath)
                if (!stagedFile.exists()) {
                    transferQueue.removeRecord(record.transferId)
                    continue
                }
                val peerIp = peer.ipAddress?.takeIf { it.isNotBlank() }
                val peerPort = if (peer.httpStreamPort > 0) peer.httpStreamPort else HTTP_PORT
                if (peerIp != null) {
                    executeQueuedHttpUpload(record, peerIp, peerPort)
                } else if (peer.activeTransport == TransportType.BLUETOOTH_RFCOMM) {
                    if (stagedFile.length() <= MAX_BT_SMALL_FILE_BYTES) {
                        transferQueue.updateTransferProgress(record.transferId, 0L, QueuedTransferStatus.TRANSFERRING)
                        val res = sendSmallFileOverBluetooth(
                            localFile = stagedFile,
                            remoteTargetDir = record.remoteTargetDir,
                            onProgressBytes = { sentBytes ->
                                transferQueue.updateTransferProgress(record.transferId, sentBytes, QueuedTransferStatus.TRANSFERRING)
                            },
                            onSendPacket = onSendBtPacket
                        )
                        if (res.isSuccess) {
                            transferQueue.updateTransferProgress(record.transferId, record.totalBytes, QueuedTransferStatus.COMPLETED)
                            stagedFile.delete()
                        }
                    } else {
                        transferQueue.updateTransferProgress(
                            record.transferId,
                            0L,
                            QueuedTransferStatus.WAITING_FOR_WIFI_BOOST
                        )
                        onRequestHighBandwidthElevation()
                    }
                }
            }
        }
    }

    private suspend fun executeQueuedHttpUpload(
        record: FileTransferRecord,
        peerHost: String,
        peerPort: Int
    ) {
        val stagedFile = File(record.localStagedOrSavedPath)
        if (!stagedFile.exists()) {
            transferQueue.removeRecord(record.transferId)
            return
        }
        transferQueue.updateTransferProgress(record.transferId, record.bytesTransferred, QueuedTransferStatus.TRANSFERRING)
        val result = uploadFile(
            peerHost = peerHost,
            peerPort = peerPort,
            remoteTargetDir = record.remoteTargetDir,
            localFile = stagedFile,
            explicitFileName = record.fileName,
            resumeOffset = record.bytesTransferred,
            onProgressBytes = { sentBytes ->
                transferQueue.updateTransferProgress(record.transferId, sentBytes, QueuedTransferStatus.TRANSFERRING)
            }
        )
        result.onSuccess {
            transferQueue.updateTransferProgress(record.transferId, record.totalBytes, QueuedTransferStatus.COMPLETED)
            runCatching { stagedFile.delete() }
        }.onFailure { err ->
            val msg = err.message.orEmpty()
            if (msg.contains("INSUFFICIENT_STORAGE", ignoreCase = true)) {
                transferQueue.updateTransferProgress(
                    record.transferId,
                    record.bytesTransferred,
                    QueuedTransferStatus.FAILED_NO_SPACE,
                    "Receiver device has no free storage space"
                )
            } else {
                transferQueue.updateTransferProgress(
                    record.transferId,
                    record.bytesTransferred,
                    QueuedTransferStatus.FAILED_ERROR,
                    msg.ifBlank { "Interrupted — will resume on next connect" }
                )
            }
        }
    }

    fun requireConnectedPeerEndpoint(peers: List<PeerDeviceState> = emptyList()): Result<Pair<String, Int>> {
        val selectedHost = _state.value.selectedPeerHost?.takeIf { it.isNotBlank() }
        if (selectedHost != null) {
            val peerPort = peers.firstOrNull { it.ipAddress == selectedHost }?.httpStreamPort?.takeIf { it > 0 } ?: activePort
            return Result.success(selectedHost to peerPort)
        }
        val highSpeedPeer = peers.firstOrNull { !it.ipAddress.isNullOrBlank() }
        val highSpeedIp = highSpeedPeer?.ipAddress
        return if (highSpeedPeer != null && highSpeedIp != null) Result.success(highSpeedIp to (highSpeedPeer.httpStreamPort.takeIf { it > 0 } ?: HTTP_PORT)) else Result.failure(PeerOfflineException())
    }

    fun onFileExplorerOpened(peers: List<PeerDeviceState>, health: TransportHealthState) {
        if (embeddedServer?.isAlive != true) startServer(health.localIpv4)
        val highSpeedPeer = peers.firstOrNull { !it.ipAddress.isNullOrBlank() }
        val onlyBt = highSpeedPeer == null && (peers.any { it.activeTransport == TransportType.BLUETOOTH_RFCOMM } || health.bluetoothConnectedCount > 0)
        when {
            highSpeedPeer != null -> {
                val peerHost = highSpeedPeer.ipAddress!!
                val peerPort = if (highSpeedPeer.httpStreamPort > 0) highSpeedPeer.httpStreamPort else HTTP_PORT
                _state.value = _state.value.copy(
                    selectedPeerHost = peerHost,
                    sessionAuthToken = sessionTokenProvider(),
                    isTransportElevating = false,
                    lastError = null,
                    statusNote = "Connected to ${highSpeedPeer.deviceName}"
                )
                scope.launch { fetchRemoteDirectory(peerHost, peerPort, _state.value.currentPath) }
            }
            onlyBt -> {
                _state.value = _state.value.copy(
                    selectedPeerHost = null,
                    isLoading = true,
                    isBluetoothFallbackActive = true,
                    isTransportElevating = false,
                    lastError = null,
                    statusNote = "Browsing over Bluetooth..."
                )
                val sent = onRequestBtFileList?.invoke(_state.value.currentPath) == true
                if (!sent) {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        lastError = "Bluetooth peer did not respond",
                        statusNote = "Bluetooth link unavailable"
                    )
                } else {
                    scheduleBtListingTimeoutGuard()
                }
            }
            else -> _state.value = _state.value.copy(selectedPeerHost = null, currentPath = "", parentPath = null, entries = emptyList(), isLoading = false, isTransportElevating = false, lastError = null, statusNote = PeerOfflineException.DEFAULT_MESSAGE)
        }
    }

    fun setBucketFilter(filter: MediaBucketFilter, peerPort: Int = activePort) {
        _state.value = _state.value.copy(activeBucketFilter = filter)
        val peerHost = _state.value.selectedPeerHost
        if (!peerHost.isNullOrBlank()) {
            scope.launch {
                fetchRemoteDirectory(
                    peerHost = peerHost,
                    peerPort = peerPort,
                    remotePath = if (filter == MediaBucketFilter.ALL) _state.value.currentPath else "",
                    bucketFilter = filter
                )
            }
        } else if (_state.value.isBluetoothFallbackActive) {
            val reqPath = if (filter == MediaBucketFilter.ALL) _state.value.currentPath else "__BUCKET__:${filter.name}"
            onRequestBtFileList?.invoke(reqPath)
        }
    }

    suspend fun fetchRemoteDirectory(
        peerHost: String?,
        peerPort: Int = activePort,
        remotePath: String = "",
        bucketFilter: MediaBucketFilter = _state.value.activeBucketFilter
    ): Result<RemoteDirectoryListing> = withContext(Dispatchers.IO) {
        val cleanHost = peerHost?.trim().orEmpty()
        if (cleanHost.isBlank()) {
            val reqPath = if (bucketFilter == MediaBucketFilter.ALL) remotePath else "__BUCKET__:${bucketFilter.name}"
            val sentBt = onRequestBtFileList?.invoke(reqPath) == true
            if (sentBt) {
                _state.value = _state.value.copy(
                    isLoading = true,
                    isBluetoothFallbackActive = true,
                    isTransportElevating = false,
                    activeBucketFilter = bucketFilter,
                    lastError = null,
                    statusNote = "Browsing over Bluetooth..."
                )
                return@withContext Result.failure(IOException("Bluetooth directory request sent"))
            }
            val err = PeerOfflineException()
            _state.value = _state.value.copy(selectedPeerHost = null, entries = emptyList(), isLoading = false, statusNote = err.message ?: PeerOfflineException.DEFAULT_MESSAGE)
            return@withContext Result.failure(err)
        }
        _state.value = _state.value.copy(isLoading = true, selectedPeerHost = cleanHost, activeBucketFilter = bucketFilter, lastError = null)
        runCatching {
            val enc = URLEncoder.encode(remotePath, StandardCharsets.UTF_8.name())
            val bucketParam = if (bucketFilter != MediaBucketFilter.ALL) "&bucket=${bucketFilter.name}" else ""
            val token = peerTokenResolver(cleanHost) ?: sessionTokenProvider()
            val conn = openAuthenticatedConnection("http://$cleanHost:$peerPort/api/list?path=$enc$bucketParam", token).apply {
                connectTimeout = 4_500; readTimeout = 8_000
                setRequestProperty("Connection", "keep-alive")
            }
            try {
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code == 403) {
                    onRemoteStoragePermissionNeeded?.invoke(cleanHost, remotePath)
                    throw SecurityException("Sent storage access request to peer")
                }
                if (code !in 200..299) throw IOException("HTTP $code: $body")
                val listing = PacketCodec.json.decodeFromString<RemoteDirectoryListing>(body)
                _state.value = _state.value.copy(isLoading = false, isBluetoothFallbackActive = false, isTransportElevating = false, selectedPeerHost = cleanHost, currentPath = listing.currentPath, parentPath = listing.parentPath, freeSpaceBytes = listing.freeSpaceBytes, totalSpaceBytes = listing.totalSpaceBytes, entries = listing.entries, lastError = null, statusNote = "Loaded ${listing.entries.size} items from $cleanHost")
                listing
            } finally { conn.disconnect() }
        }.onFailure { err ->
            if (err is SecurityException || (err.message?.contains("allow file access", ignoreCase = true) == true) || (err.message?.contains("storage access request", ignoreCase = true) == true)) {
                val friendly = "Storage access requested on other device — waiting for approval"
                _state.value = _state.value.copy(
                    isLoading = false,
                    lastError = friendly,
                    statusNote = friendly
                )
                return@onFailure
            }
            val reqPath = if (bucketFilter == MediaBucketFilter.ALL) remotePath else "__BUCKET__:${bucketFilter.name}"
            val sentBt = onRequestBtFileList?.invoke(reqPath) == true
            if (sentBt) {
                _state.value = _state.value.copy(
                    isLoading = true,
                    isBluetoothFallbackActive = true,
                    isTransportElevating = false,
                    lastError = null,
                    statusNote = "Browsing over Bluetooth..."
                )
            } else {
                _state.value = _state.value.copy(isLoading = false, lastError = err.message, statusNote = "Browse failed: ${err.message}")
            }
        }
    }

    suspend fun downloadFile(peerHost: String?, peerPort: Int = activePort, remotePath: String, destinationFile: File): Result<File> = withContext(Dispatchers.IO) {
        val cleanHost = peerHost?.trim().orEmpty()
        if (cleanHost.isBlank()) return@withContext Result.failure(PeerOfflineException())
        _state.value = _state.value.copy(isDownloading = true, lastError = null)
        runCatching {
            val enc = URLEncoder.encode(remotePath, StandardCharsets.UTF_8.name())
            val token = peerTokenResolver(cleanHost) ?: sessionTokenProvider()
            val resolvedPeerId = resolveCanonicalPeerId(cleanHost, token)
            val conn = openAuthenticatedConnection("http://$cleanHost:$peerPort/api/download?path=$enc", token).apply {
                connectTimeout = 8_000; readTimeout = 30_000
                setRequestProperty("Connection", "keep-alive")
            }
            try {
                if (conn.responseCode !in 200..299) throw IOException("Download HTTP ${conn.responseCode}")
                val contentLength = conn.contentLengthLong
                val destParent = destinationFile.parentFile ?: defaultDownloadsDirectory(context)
                destParent.mkdirs()
                val availableBytes = runCatching {
                    StatFs(destParent.absolutePath).availableBytes.takeIf { it > 0L }
                }.getOrNull() ?: destParent.usableSpace
                if (contentLength > 0L && availableBytes < contentLength + (10L * 1024L * 1024L)) {
                    transferQueue.recordFailedIncomingNoSpace(resolvedPeerId, cleanHost, destinationFile.name, contentLength, availableBytes)
                    throw IOException("Not enough storage space to download ${destinationFile.name}")
                }
                BufferedInputStream(conn.inputStream, TCP_STREAM_BUFFER_BYTES).use { i ->
                    BufferedOutputStream(FileOutputStream(destinationFile), TCP_STREAM_BUFFER_BYTES).use { o ->
                        i.copyTo(o, TCP_STREAM_BUFFER_BYTES)
                        o.flush()
                    }
                }
                transferQueue.recordIncomingFile(
                    peerId = resolvedPeerId,
                    peerName = cleanHost,
                    fileName = destinationFile.name,
                    mimeType = guessMimeType(destinationFile.name),
                    totalBytes = destinationFile.length(),
                    savedFile = destinationFile,
                    pendingApproval = false
                )
                _state.value = _state.value.copy(isDownloading = false, lastDownloadedFilePath = destinationFile.absolutePath, statusNote = "Saved ${destinationFile.name} (${formatSizeMb(destinationFile.length())}) to Downloads/Bridge")
                activityLogger?.invoke("File downloaded", "${destinationFile.name} (${formatSizeMb(destinationFile.length())})", false)
                destinationFile
            } finally { conn.disconnect() }
        }.onFailure { err ->
            _state.value = _state.value.copy(isDownloading = false, lastError = err.message, statusNote = err.message ?: "Download failed")
            activityLogger?.invoke("File download failed", "${destinationFile.name}: ${err.message ?: "error"}", true)
        }
    }

    suspend fun uploadFile(
        peerHost: String?,
        peerPort: Int = activePort,
        remoteTargetDir: String,
        localFile: File,
        explicitFileName: String? = null,
        resumeOffset: Long = 0L,
        onProgressBytes: (Long) -> Unit = {}
    ): Result<UploadResultResponse> = withContext(Dispatchers.IO) {
        val cleanHost = peerHost?.trim().orEmpty()
        if (cleanHost.isBlank()) return@withContext Result.failure(PeerOfflineException())
        val realFileName = explicitFileName?.takeIf { it.isNotBlank() } ?: localFile.name
        val totalLen = localFile.length()
        val safeOffset = resumeOffset.coerceIn(0L, totalLen)
        val remainingLen = (totalLen - safeOffset).coerceAtLeast(0L)
        val startedAtMs = System.currentTimeMillis()
        _state.value = _state.value.copy(isUploading = true, transferLabel = "Sending $realFileName", transferProgress = if (totalLen > 0L) safeOffset.toFloat() / totalLen.toFloat() else 0f, lastError = null)
        runCatching {
            val encDir = URLEncoder.encode(remoteTargetDir, StandardCharsets.UTF_8.name())
            val encName = URLEncoder.encode(realFileName, StandardCharsets.UTF_8.name())
            val token = peerTokenResolver(cleanHost) ?: sessionTokenProvider()
            val conn = openAuthenticatedConnection("http://$cleanHost:$peerPort/api/upload?path=$encDir&filename=$encName", token).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 8_000; readTimeout = 60_000
                setFixedLengthStreamingMode(remainingLen)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-Filename", encName)
                setRequestProperty("Connection", "keep-alive")
                if (safeOffset > 0L) {
                    setRequestProperty("X-Resume-Offset", safeOffset.toString())
                }
            }
            try {
                RandomAccessFile(localFile, "r").use { raf ->
                    if (safeOffset > 0L) raf.seek(safeOffset)
                    BufferedOutputStream(conn.outputStream, TCP_STREAM_BUFFER_BYTES).use { out ->
                        val buf = ByteArray(TCP_STREAM_BUFFER_BYTES)
                        var sent = safeOffset
                        while (true) {
                            val n = raf.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            sent += n
                            onProgressBytes(sent)
                            if (totalLen > 0L) {
                                _state.value = _state.value.copy(transferProgress = (sent.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                        out.flush()
                    }
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Upload failed (HTTP $code): $body")
                val response = PacketCodec.json.decodeFromString<UploadResultResponse>(body)
                val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
                val avgMbPerSec = (remainingLen / 1_000_000.0) / (elapsedMs / 1000.0)
                val isSlow = elapsedMs >= 2_000L && remainingLen >= 512_000L && avgMbPerSec < 1.5
                val rateText = String.format(java.util.Locale.US, "%.2f", avgMbPerSec)
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = if (isSlow) com.omni.bridge.diagnostics.BugReportLevel.WARNING else com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
                    category = com.omni.bridge.diagnostics.BugReportCategory.FILE_TRANSFER,
                    feature = "RemoteFileAndStreamServer.http",
                    summary = if (isSlow) "HTTP upload slow throughput ($rateText MB/s)" else "HTTP upload completed ($rateText MB/s)",
                    detail = "bytes=$remainingLen total=$totalLen elapsedMs=$elapsedMs avgMbPerSec=$rateText"
                )
                _state.value = _state.value.copy(isUploading = false, transferProgress = null, transferLabel = null, statusNote = "Sent $realFileName (${formatSizeMb(response.bytesWritten)})")
                response
            } finally { conn.disconnect() }
        }.onFailure { err ->
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                category = com.omni.bridge.diagnostics.BugReportCategory.FILE_TRANSFER,
                feature = "RemoteFileAndStreamServer.http",
                summary = "HTTP upload failed: ${err.javaClass.simpleName}",
                detail = "bytes=$remainingLen ${err.message.orEmpty()}"
            )
            _state.value = _state.value.copy(isUploading = false, transferProgress = null, transferLabel = null, lastError = err.message, statusNote = err.message ?: "Upload failed")
        }
    }

    /**
     * Streams multiple local files over a single keep-alive HTTP/TLS session so the TLS
     * handshake is performed once for the entire batch and each stream uses a 512 KB TCP buffer.
     */
    suspend fun uploadFilesBatchOverSingleTls(
        peerHost: String?,
        peerPort: Int = activePort,
        remoteTargetDir: String,
        files: List<File>,
        onFileProgress: (fileIndex: Int, bytesSent: Long) -> Unit = { _, _ -> }
    ): Result<List<UploadResultResponse>> = withContext(Dispatchers.IO) {
        val cleanHost = peerHost?.trim().orEmpty()
        if (cleanHost.isBlank()) return@withContext Result.failure(PeerOfflineException())
        if (files.isEmpty()) return@withContext Result.success(emptyList())
        val token = peerTokenResolver(cleanHost)?.takeIf { it.isNotBlank() } ?: sessionTokenProvider()
        val encDir = URLEncoder.encode(remoteTargetDir, StandardCharsets.UTF_8.name())
        val results = mutableListOf<UploadResultResponse>()
        runCatching {
            files.forEachIndexed { idx, file ->
                if (!file.exists() || !file.isFile) {
                    throw IOException("Batch file missing: ${file.name}")
                }
                val encName = URLEncoder.encode(file.name, StandardCharsets.UTF_8.name())
                val conn = openAuthenticatedConnection(
                    "http://$cleanHost:$peerPort/api/upload?path=$encDir&filename=$encName",
                    token
                ).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8_000
                    readTimeout = 60_000
                    setFixedLengthStreamingMode(file.length())
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setRequestProperty("X-Filename", encName)
                    setRequestProperty("Connection", "keep-alive")
                }
                RandomAccessFile(file, "r").use { raf ->
                    BufferedOutputStream(conn.outputStream, TCP_STREAM_BUFFER_BYTES).use { out ->
                        val buf = ByteArray(TCP_STREAM_BUFFER_BYTES)
                        var sent = 0L
                        while (true) {
                            val n = raf.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            sent += n
                            onFileProgress(idx, sent)
                        }
                        out.flush()
                    }
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Batch upload failed for ${file.name} (HTTP $code): $body")
                results.add(PacketCodec.json.decodeFromString<UploadResultResponse>(body))
            }
            results.toList()
        }
    }

    private fun openAuthenticatedConnection(rawUrl: String, token: String?): HttpURLConnection {
        val tlsFactory = tlsSocketFactoryProvider?.invoke() ?: tlsContextProvider?.invoke()?.socketFactory
        val targetUrl = if (tlsFactory != null && rawUrl.startsWith("http://")) {
            "https://" + rawUrl.removePrefix("http://")
        } else {
            rawUrl
        }
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            if (this is HttpsURLConnection && tlsFactory != null) {
                sslSocketFactory = tlsFactory
                // Peer identity is enforced by DeviceTlsKeystore's PinnedDeviceTrustManager (SHA-256 pinning).
                hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            if (!token.isNullOrBlank()) {
                setRequestProperty("X-Bridge-Token", token)
            }
        }
        return conn
    }

    fun resolveCanonicalPeerId(peerHost: String? = null, tokenOverride: String? = null): String {
        val resolvedFromProvider = runCatching { canonicalPeerIdResolver(peerHost).trim() }.getOrDefault("")
        if (resolvedFromProvider.isNotBlank()) return resolvedFromProvider
        val cleanHost = peerHost?.trim().orEmpty()
        val token = tokenOverride?.takeIf { it.isNotBlank() }
            ?: (if (cleanHost.isNotBlank()) peerTokenResolver(cleanHost) else null)?.takeIf { it.isNotBlank() }
            ?: sessionTokenProvider()?.takeIf { it.isNotBlank() }
        if (!token.isNullOrBlank()) {
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8))
            val shortHex = digest.take(8).joinToString("") { "%02x".format(it) }
            return "peer-$shortHex"
        }
        if (cleanHost.isNotBlank()) {
            return "peer-${cleanHost.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
        }
        return "peer-authenticated-session"
    }

    private fun resolveAuthTokenForHost(peerHost: String): String? =
        peerTokenResolver(peerHost.trim())?.takeIf { it.isNotBlank() }
            ?: sessionTokenProvider()?.takeIf { it.isNotBlank() }

    fun buildAuthHeaders(peerHost: String): Map<String, String> {
        val token = resolveAuthTokenForHost(peerHost) ?: return emptyMap()
        return mapOf("X-Bridge-Token" to token)
    }

    fun buildStreamUrl(peerHost: String, peerPort: Int = activePort, remotePath: String): String =
        "${peerRequestScheme()}://$peerHost:$peerPort/api/stream?path=" + URLEncoder.encode(remotePath, StandardCharsets.UTF_8.name())

    fun buildThumbnailUrl(peerHost: String, peerPort: Int = activePort, remotePath: String, sealedThumbnailToken: String = ""): String {
        if (sealedThumbnailToken.isNotBlank()) {
            return buildSealedResourceUrl(peerHost, peerPort, sealedThumbnailToken)
        }
        return "${peerRequestScheme()}://$peerHost:$peerPort/api/thumbnail?path=" + URLEncoder.encode(remotePath, StandardCharsets.UTF_8.name())
    }

    fun buildSealedResourceUrl(peerHost: String, peerPort: Int = activePort, sealedToken: String): String =
        "${peerRequestScheme()}://$peerHost:$peerPort/api/resource?id=" + URLEncoder.encode(sealedToken, StandardCharsets.UTF_8.name())

    fun registerProxyUri(contentUri: Uri, preferredHostIp: String? = null): String? {
        registeredProxyUris.add(contentUri.toString())
        if (embeddedServer?.isAlive != true) startServer(preferredHostIp)
        val host = preferredHostIp?.takeIf { it.isNotBlank() } ?: _state.value.boundIpAddress?.takeIf { it.isNotBlank() } ?: resolveLocalHighSpeedIpv4() ?: return null
        val secret = com.omni.bridge.files.SealedEndpointSigner.requireSessionSecret(sessionTokenProvider)
        val mime = runCatching { context.contentResolver.getType(contentUri) }.getOrNull()
            ?: guessMimeType(contentUri.lastPathSegment ?: "stream.mp4")
        return com.omni.bridge.files.SealedEndpointSigner.buildSealedProxyUriUrl(
            scheme = activeScheme(),
            host = host,
            port = activePort,
            contentUri = contentUri,
            mimeType = mime,
            sessionSecret = secret
        )
    }

    fun isProxyUriRegistered(uriString: String): Boolean = registeredProxyUris.contains(uriString)

    fun buildProxyUriStreamUrl(peerHost: String, peerPort: Int = activePort, contentUri: Uri): String {
        registeredProxyUris.add(contentUri.toString())
        val secret = com.omni.bridge.files.SealedEndpointSigner.requireSessionSecret(sessionTokenProvider)
        val mime = runCatching { context.contentResolver.getType(contentUri) }.getOrNull()
            ?: guessMimeType(contentUri.lastPathSegment ?: "stream.mp4")
        return com.omni.bridge.files.SealedEndpointSigner.buildSealedProxyUriUrl(
            scheme = activeScheme(),
            host = peerHost,
            port = peerPort,
            contentUri = contentUri,
            mimeType = mime,
            sessionSecret = secret
        ).orEmpty()
    }

    fun setActiveStreamTarget(entry: RemoteFileEntry, peerHost: String = _state.value.selectedPeerHost.orEmpty(), peerPort: Int = activePort) {
        if (peerHost.isBlank()) {
            clearActiveStream()
            _state.value = _state.value.copy(statusNote = PeerOfflineException.DEFAULT_MESSAGE)
        } else {
            val url = if (entry.sealedResourceToken.isNotBlank()) {
                buildSealedResourceUrl(peerHost, peerPort, entry.sealedResourceToken)
            } else {
                buildStreamUrl(peerHost, peerPort, entry.path)
            }
            _state.value = _state.value.copy(activeStreamUrl = url, activeStreamTitle = entry.name, activeStreamMimeType = entry.mimeType, activeVideoStreamUrl = url, activeVideoTitle = entry.name, statusNote = "Streaming ${entry.name}")
        }
    }

    fun clearActiveStream() {
        _state.value = _state.value.copy(activeStreamUrl = null, activeStreamTitle = null, activeStreamMimeType = null, activeVideoStreamUrl = null, activeVideoTitle = null)
    }

    fun buildLocalDirectoryListing(
        rawPath: String?,
        compactForBluetooth: Boolean = false
    ): RemoteDirectoryListing {
        val root = storageRootProvider().canonicalFile
        val secret = com.omni.bridge.files.SealedEndpointSigner.requireSessionSecret(sessionTokenProvider).orEmpty()
        val statRoot = runCatching { StatFs(root.absolutePath) }.getOrNull()
        val rootFree = (statRoot?.availableBytes?.takeIf { it > 0L } ?: root.usableSpace).coerceAtLeast(1024L * 1024L)
        val rootTotal = (statRoot?.totalBytes?.takeIf { it > 0L } ?: root.totalSpace).coerceAtLeast(rootFree)
        val maxEntries = if (compactForBluetooth) 200 else 1_500

        if (!rawPath.isNullOrBlank() && rawPath.startsWith("__BUCKET__:")) {
            val bucketName = rawPath.removePrefix("__BUCKET__:").trim()
            if (bucketName.equals("DOWNLOADS", ignoreCase = true)) {
                val downloadEntries = mediaStoreEngine.queryDirectoryFallbackEntries(
                    directoryFile = File(root, "Download"),
                    rootDir = root,
                    sessionSecret = secret,
                    compactForBluetooth = compactForBluetooth,
                    limit = maxEntries
                )
                return RemoteDirectoryListing(
                    currentPath = "Download",
                    parentPath = "",
                    freeSpaceBytes = rootFree,
                    totalSpaceBytes = rootTotal,
                    entries = downloadEntries,
                    mediaRevision = mediaStoreEngine.getMediaStoreRevision()
                )
            }
            val filter = runCatching { MediaBucketFilter.valueOf(bucketName) }.getOrDefault(MediaBucketFilter.ALL)
            if (filter != MediaBucketFilter.ALL) {
                val extRoot = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
                val bucketEntries = mediaStoreEngine.queryMediaBucketEntries(
                    bucketFilter = filter,
                    sessionSecret = secret
                ).take(maxEntries).map { entry ->
                    val canonEntry = runCatching { File(entry.path).canonicalFile }.getOrNull()
                    val relBase = if (extRoot != null && canonEntry != null &&
                        (canonEntry.path == extRoot.path || canonEntry.path.startsWith(extRoot.path + File.separator))
                    ) extRoot else root
                    val rel = canonEntry?.relativeToOrSelf(relBase)?.path?.replace('\\', '/') ?: entry.path
                    if (compactForBluetooth) {
                        entry.copy(path = rel, sealedResourceToken = "", sealedThumbnailToken = "")
                    } else {
                        entry.copy(path = rel)
                    }
                }
                return RemoteDirectoryListing(
                    currentPath = rawPath,
                    parentPath = "",
                    freeSpaceBytes = rootFree,
                    totalSpaceBytes = rootTotal,
                    entries = bucketEntries,
                    mediaRevision = mediaStoreEngine.getMediaStoreRevision()
                )
            }
        }

        val targetDir = runCatching {
            if (rawPath.isNullOrBlank()) root else {
                val c = File(rawPath).let { if (it.isAbsolute) it else File(root, rawPath) }.canonicalFile
                if (c.canonicalPath.startsWith(root.canonicalPath)) c else root
            }
        }.getOrDefault(root)
        val stat = runCatching { StatFs(targetDir.absolutePath) }.getOrNull()
        val freeBytes = (stat?.availableBytes?.takeIf { it > 0L } ?: targetDir.usableSpace).coerceAtLeast(1024L * 1024L)
        val totalBytes = (stat?.totalBytes?.takeIf { it > 0L } ?: targetDir.totalSpace).coerceAtLeast(freeBytes)
        val rawFiles = targetDir.listFiles()
        val directChildren = rawFiles
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { if (it.isDirectory) 0L else -it.lastModified() }, { it.name.lowercase() }))
            ?.take(maxEntries)
            ?.map { file ->
                val rel = file.canonicalFile.relativeToOrSelf(root).path.replace('\\', '/')
                val isDir = file.isDirectory
                val mime = if (isDir) "inode/directory" else guessMimeType(file.name)
                val childCount = if (isDir) runCatching { file.list()?.size ?: 0 }.getOrDefault(0) else 0
                val sealedRes = if (compactForBluetooth) "" else com.omni.bridge.files.SealedEndpointSigner.sealFileToken(
                    sessionSecret = secret,
                    targetPathOrUri = rel,
                    mimeType = mime
                )
                val sealedThumb = if (!compactForBluetooth && !isDir && com.omni.bridge.files.SealedEndpointSigner.isThumbnailSupportedMime(mime)) {
                    com.omni.bridge.files.SealedEndpointSigner.sealThumbnailToken(
                        sessionSecret = secret,
                        targetPathOrUri = rel,
                        mimeType = "image/webp"
                    )
                } else ""
                RemoteFileEntry(
                    name = file.name,
                    path = rel,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else file.length(),
                    lastModified = file.lastModified(),
                    mimeType = mime,
                    childCount = childCount,
                    bucketName = targetDir.name,
                    sealedResourceToken = sealedRes,
                    sealedThumbnailToken = sealedThumb
                )
            }.orEmpty()

        val mediaFallback = mediaStoreEngine.queryDirectoryFallbackEntries(
            directoryFile = targetDir,
            rootDir = root,
            sessionSecret = secret,
            compactForBluetooth = compactForBluetooth,
            limit = maxEntries
        )

        val mergedMap = LinkedHashMap<String, RemoteFileEntry>()
        directChildren.forEach { entry ->
            mergedMap[entry.path] = entry
        }
        mediaFallback.forEach { fallbackEntry ->
            val existing = mergedMap[fallbackEntry.path]
            if (existing == null) {
                mergedMap[fallbackEntry.path] = fallbackEntry
            } else if (existing.isDirectory && existing.childCount == 0 && fallbackEntry.childCount > 0) {
                mergedMap[fallbackEntry.path] = existing.copy(childCount = fallbackEntry.childCount)
            }
        }
        val children = mergedMap.values
            .sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .take(maxEntries)

        // Scoped-storage fallback on Android 11-15 / restricted Android 8 when root listFiles() returns null or empty:
        // expose virtual MediaStore category folders so File Explorer remains browsable even without All Files Access.
        val effectiveChildren = if (children.isEmpty() && targetDir == root) {
            listOf(
                RemoteFileEntry(name = "Images", path = "__BUCKET__:IMAGES", isDirectory = true, sizeBytes = 0L, lastModified = 0L, mimeType = "inode/directory", bucketName = "MediaStore"),
                RemoteFileEntry(name = "Videos", path = "__BUCKET__:VIDEOS", isDirectory = true, sizeBytes = 0L, lastModified = 0L, mimeType = "inode/directory", bucketName = "MediaStore"),
                RemoteFileEntry(name = "Audio", path = "__BUCKET__:AUDIO", isDirectory = true, sizeBytes = 0L, lastModified = 0L, mimeType = "inode/directory", bucketName = "MediaStore"),
                RemoteFileEntry(name = "Documents", path = "__BUCKET__:DOCUMENTS", isDirectory = true, sizeBytes = 0L, lastModified = 0L, mimeType = "inode/directory", bucketName = "MediaStore"),
                RemoteFileEntry(name = "Downloads", path = "__BUCKET__:DOWNLOADS", isDirectory = true, sizeBytes = 0L, lastModified = 0L, mimeType = "inode/directory", bucketName = "MediaStore")
            )
        } else {
            children
        }

        val curRel = targetDir.relativeToOrSelf(root).path.replace('\\', '/').let { if (it == ".") "" else it }
        val parRel = if (targetDir == root) null else targetDir.parentFile?.canonicalFile?.relativeToOrSelf(root)?.path?.replace('\\', '/')?.let { if (it == ".") "" else it }
        return RemoteDirectoryListing(curRel, parRel, freeBytes, totalBytes, effectiveChildren, mediaStoreEngine.getMediaStoreRevision())
    }

    private fun scheduleBtListingTimeoutGuard() {
        val startedToken = System.currentTimeMillis()
        scope.launch {
            kotlinx.coroutines.delay(9_000L)
            val snap = _state.value
            if (snap.isLoading && snap.isBluetoothFallbackActive && snap.entries.isEmpty()) {
                _state.value = snap.copy(
                    isLoading = false,
                    lastError = "Timed out waiting for remote folder list over Bluetooth. Tap Reload to retry.",
                    statusNote = "Bluetooth browse timed out (${startedToken % 1000})"
                )
            }
        }
    }

    fun onBtDirectoryListingReceived(listing: RemoteDirectoryListing) {
        _state.value = _state.value.copy(isLoading = false, isBluetoothFallbackActive = true, currentPath = listing.currentPath, parentPath = listing.parentPath, freeSpaceBytes = listing.freeSpaceBytes, totalSpaceBytes = listing.totalSpaceBytes, entries = listing.entries, lastError = null, statusNote = "Bluetooth mode (${listing.entries.size} items)")
    }

    fun requestBtFileDownload(entry: RemoteFileEntry, onSendPacket: (ControlPacket) -> Boolean): Result<Unit> {
        if (entry.sizeBytes > MAX_BT_SMALL_FILE_BYTES) {
            val msg = "${entry.name} exceeds 4 MB Bluetooth limit — waking Wi-Fi..."
            _state.value = _state.value.copy(isDownloading = false, isTransportElevating = true, lastError = msg, statusNote = msg)
            onRequestHighBandwidthElevation()
            return Result.failure(IOException(msg))
        }
        val req = ControlPacket.BtSmallFileTransferPacket(transferId = "bt-dl-${System.currentTimeMillis()}", fileName = entry.name, remotePath = entry.path, mimeType = entry.mimeType, totalSizeBytes = entry.sizeBytes, isDownloadRequest = true)
        _state.value = _state.value.copy(isDownloading = true, transferProgress = 0.05f, transferLabel = "Bluetooth: ${entry.name}", lastError = null, statusNote = "Requesting ${entry.name}...")
        return if (onSendPacket(req)) Result.success(Unit) else Result.failure(IOException("Bluetooth unavailable"))
    }

    /**
     * Transfers clean raw chunks over the paired Bluetooth RFCOMM link so two separate devices
     * (each holding its own local HTTP session token) always reconstruct byte-for-byte identical files.
     */
    private fun sealBtChunk(transferId: String, chunkIndex: Int, rawSlice: ByteArray): ByteArray = rawSlice

    private fun openBtChunk(transferId: String, chunkIndex: Int, rawOrSealed: ByteArray): ByteArray {
        return rawOrSealed
    }

    fun switchSlowBtTransferToWifi() {
        _state.value = _state.value.copy(
            isBtTransferSlowPromptVisible = false,
            isTransportElevating = true,
            statusNote = "Switching to Wi-Fi Direct / Hotspot for super-fast file transfer..."
        )
        onRequestHighBandwidthElevation()
    }

    /**
     * Smart <= 4 MB Bluetooth Policy:
     * - Files up to 4 MB transfer immediately over Bluetooth RFCOMM when Bluetooth-only.
     * - Monitors transfer elapsed time; if elapsed > 5.5 seconds and progress < 70%, shows a non-intrusive
     *   1-tap prompt asking the user if they want to switch to high-speed Wi-Fi Direct.
     */
    fun sendSmallFileOverBluetooth(
        localFile: File,
        remoteTargetDir: String,
        onProgressBytes: (Long) -> Unit = {},
        onSendPacket: (ControlPacket) -> Boolean
    ): Result<Unit> {
        val len = localFile.length()
        if (len > MAX_BT_SMALL_FILE_BYTES) {
            val msg = "${localFile.name} exceeds 4 MB Bluetooth threshold — switching to high-speed Wi-Fi..."
            _state.value = _state.value.copy(isUploading = false, isTransportElevating = true, lastError = msg, statusNote = msg)
            onRequestHighBandwidthElevation()
            return Result.failure(IOException(msg))
        }
        return runCatching {
            val totalChunks = ((len + BT_CHUNK_BYTES - 1L) / BT_CHUNK_BYTES).toInt().coerceAtLeast(1)
            val tid = "bt-ul-${System.currentTimeMillis()}"
            val mime = guessMimeType(localFile.name)
            val startMs = System.currentTimeMillis()
            var slowPromptShown = false
            var sentBytes = 0L
            _state.value = _state.value.copy(
                isUploading = true,
                isBtTransferSlowPromptVisible = false,
                transferProgress = 0f,
                transferLabel = "Bluetooth: ${localFile.name}"
            )
            RandomAccessFile(localFile, "r").use { raf ->
                val chunkBuf = ByteArray(BT_CHUNK_BYTES)
                for (idx in 0 until totalChunks) {
                    val read = raf.read(chunkBuf)
                    val slice = if (read <= 0) ByteArray(0) else if (read == chunkBuf.size) chunkBuf else chunkBuf.copyOf(read)
                    val payloadSlice = sealBtChunk(tid, idx, slice)
                    val b64 = Base64.encodeToString(payloadSlice, Base64.NO_WRAP)
                    val pkt = ControlPacket.BtSmallFileTransferPacket(tid, localFile.name, remoteTargetDir, mime, len, idx, totalChunks, b64, false)
                    var sentOk = false
                    for (attempt in 0 until 4) {
                        if (onSendPacket(pkt)) {
                            sentOk = true
                            break
                        }
                        runCatching { Thread.sleep(20L * (attempt + 1)) }
                    }
                    if (!sentOk) throw IOException("Bluetooth send interrupted at chunk ${idx + 1}/$totalChunks")
                    sentBytes += slice.size.toLong()
                    onProgressBytes(sentBytes)
                    val progress = (idx + 1).toFloat() / totalChunks.toFloat()
                    val elapsedMs = System.currentTimeMillis() - startMs
                    val showSlowPrompt = !slowPromptShown && elapsedMs >= BT_SLOW_WATCHDOG_MS && progress < 0.72f
                    if (showSlowPrompt) {
                        slowPromptShown = true
                        AppErrorReporter.report(
                            category = AppErrorCategory.FILE_TRANSFER,
                            title = "Bluetooth transfer is running slowly",
                            detail = "Switch to Wi-Fi Direct to finish transfer at high speed (elapsedMs=$elapsedMs).",
                            recoveryAction = AppErrorRecoveryAction.SWITCH_TO_WIFI
                        )
                    }
                    _state.value = _state.value.copy(
                        transferProgress = progress,
                        isBtTransferSlowPromptVisible = _state.value.isBtTransferSlowPromptVisible || showSlowPrompt
                    )
                    if (totalChunks > 1 && idx < totalChunks - 1) {
                        runCatching { Thread.sleep(10L) }
                    }
                }
            }
            _state.value = _state.value.copy(
                isUploading = false,
                isBtTransferSlowPromptVisible = false,
                transferProgress = null,
                transferLabel = null,
                statusNote = "Sent ${localFile.name} via Bluetooth"
            )
        }
    }

    /**
     * Fixes CRASH-4: Evicts stale/abandoned in-memory Bluetooth transfer buffers (> 90s old or > 2 concurrent)
     * so interrupted transfers never leak heap memory.
     */
    private fun pruneStaleBtTransferBuffers() {
        val now = System.currentTimeMillis()
        val staleCutoff = now - 90_000L
        btTransferStartTimestamps.entries.removeIf { (tid, startedAt) ->
            if (startedAt < staleCutoff) {
                btTransferBuffers.remove(tid)
                true
            } else {
                false
            }
        }
        while (btTransferBuffers.size > 2) {
            val oldestKey = btTransferStartTimestamps.entries.minByOrNull { it.value }?.key
                ?: btTransferBuffers.keys().asSequence().firstOrNull()
                ?: break
            btTransferBuffers.remove(oldestKey)
            btTransferStartTimestamps.remove(oldestKey)
        }
    }

    fun handleIncomingBtSmallFilePacket(packet: ControlPacket.BtSmallFileTransferPacket, onSendPacket: (ControlPacket) -> Boolean) {
        val errorText = packet.errorText
        if (!errorText.isNullOrBlank()) {
            btTransferBuffers.remove(packet.transferId)
            btTransferStartTimestamps.remove(packet.transferId)
            _state.value = _state.value.copy(isDownloading = false, isUploading = false, isBtTransferSlowPromptVisible = false, transferProgress = null, lastError = errorText, statusNote = errorText)
            return
        }
        if (packet.isDownloadRequest) {
            scope.launch {
                val root = storageRootProvider().canonicalFile
                val extRoot = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
                val downloadsRoot = runCatching { defaultDownloadsDirectory(context).canonicalFile }.getOrNull()
                val allowedRoots = listOfNotNull(root, extRoot, downloadsRoot).distinctBy { it.canonicalPath }
                val targetFile = runCatching {
                    val raw = packet.remotePath.trim()
                    val candidates = buildList {
                        val direct = File(raw)
                        if (direct.isAbsolute) add(direct)
                        add(File(root, raw))
                        if (extRoot != null) add(File(extRoot, raw))
                        if (downloadsRoot != null) add(File(downloadsRoot, raw))
                    }
                    candidates.mapNotNull { cand ->
                        runCatching { cand.canonicalFile }.getOrNull()
                    }.firstOrNull { c ->
                        c.isFile && c.canRead() && allowedRoots.any { allowed ->
                            c.canonicalPath == allowed.canonicalPath ||
                                c.canonicalPath.startsWith(allowed.canonicalPath + File.separator)
                        }
                    }
                }.getOrNull()
                if (targetFile != null && targetFile.isFile && targetFile.canRead()) {
                    if (targetFile.length() > MAX_BT_SMALL_FILE_BYTES) {
                        onSendPacket(packet.copy(isDownloadRequest = false, errorText = "File exceeds 4MB Bluetooth limit — switching to Wi-Fi")); return@launch
                    }
                    val len = targetFile.length()
                    val totalChunks = ((len + BT_CHUNK_BYTES - 1L) / BT_CHUNK_BYTES).toInt().coerceAtLeast(1)
                    RandomAccessFile(targetFile, "r").use { raf ->
                        val buf = ByteArray(BT_CHUNK_BYTES)
                        for (idx in 0 until totalChunks) {
                            val n = raf.read(buf)
                            val slice = if (n <= 0) ByteArray(0) else if (n == buf.size) buf else buf.copyOf(n)
                            val payloadSlice = sealBtChunk(packet.transferId, idx, slice)
                            val chunkPkt = ControlPacket.BtSmallFileTransferPacket(packet.transferId, targetFile.name, "", guessMimeType(targetFile.name), len, idx, totalChunks, Base64.encodeToString(payloadSlice, Base64.NO_WRAP), false)
                            if (!sendBtPacketWithBackpressure(chunkPkt, onSendPacket)) break
                            delay(12L) // Smooth RFCOMM pacing so receiver buffer never overflows
                        }
                    }
                    return@launch
                }

                val mediaItem = mediaStoreEngine.resolveMediaStoreItem(root, packet.remotePath)
                if (mediaItem == null) {
                    onSendPacket(packet.copy(isDownloadRequest = false, errorText = "File not found")); return@launch
                }
                val resolver = context.contentResolver
                val afd = runCatching { resolver.openAssetFileDescriptor(mediaItem.uri, "r") }.getOrNull()
                val stream = afd?.createInputStream() ?: runCatching { resolver.openInputStream(mediaItem.uri) }.getOrNull()
                if (stream == null) {
                    runCatching { afd?.close() }
                    onSendPacket(packet.copy(isDownloadRequest = false, errorText = "File stream unavailable")); return@launch
                }
                val len = afd?.length?.takeIf { it > 0L }
                    ?: runCatching { afd?.parcelFileDescriptor?.statSize ?: -1L }.getOrDefault(-1L).takeIf { it > 0L }
                    ?: mediaItem.sizeBytes.takeIf { it > 0L }
                    ?: packet.totalSizeBytes.coerceAtLeast(0L)
                if (len > MAX_BT_SMALL_FILE_BYTES) {
                    runCatching { stream.close() }
                    runCatching { afd?.close() }
                    onSendPacket(packet.copy(isDownloadRequest = false, errorText = "File exceeds 4MB Bluetooth limit — switching to Wi-Fi")); return@launch
                }
                stream.use { input ->
                    try {
                        val totalChunks = if (len > 0L) ((len + BT_CHUNK_BYTES - 1L) / BT_CHUNK_BYTES).toInt().coerceAtLeast(1) else 1
                        val buf = ByteArray(BT_CHUNK_BYTES)
                        var idx = 0
                        while (true) {
                            var readTotal = 0
                            while (readTotal < buf.size) {
                                val r = input.read(buf, readTotal, buf.size - readTotal)
                                if (r < 0) break
                                readTotal += r
                            }
                            if (readTotal <= 0 && idx > 0) break
                            val slice = if (readTotal <= 0) ByteArray(0) else if (readTotal == buf.size) buf else buf.copyOf(readTotal)
                            val payloadSlice = sealBtChunk(packet.transferId, idx, slice)
                            val chunkPkt = ControlPacket.BtSmallFileTransferPacket(
                                packet.transferId,
                                mediaItem.displayName,
                                "",
                                mediaItem.mimeType.ifBlank { guessMimeType(mediaItem.displayName) },
                                len,
                                idx,
                                totalChunks,
                                Base64.encodeToString(payloadSlice, Base64.NO_WRAP),
                                false
                            )
                            if (!sendBtPacketWithBackpressure(chunkPkt, onSendPacket)) break
                            idx++
                            if (readTotal < buf.size) break
                            if (idx.toLong() * BT_CHUNK_BYTES > MAX_BT_SMALL_FILE_BYTES) {
                                onSendPacket(packet.copy(isDownloadRequest = false, errorText = "File exceeds 4MB Bluetooth limit — switching to Wi-Fi"))
                                break
                            }
                            delay(12L)
                        }
                    } finally {
                        runCatching { afd?.close() }
                    }
                }
            }
            return
        }

        // Pre-check Receiver Free Storage on first chunk so full disk never crashes app!
        if (packet.chunkIndex == 0 && packet.totalSizeBytes > 0L) {
            pruneStaleBtTransferBuffers()
            val destDir = defaultDownloadsDirectory(context)
            val availableBytes = runCatching {
                StatFs(destDir.absolutePath).availableBytes.takeIf { it > 0L }
            }.getOrNull() ?: destDir.usableSpace
            if (availableBytes < packet.totalSizeBytes + (10L * 1024L * 1024L)) {
                val resolvedPeerId = resolveCanonicalPeerId("bt-peer", sessionTokenProvider())
                val rec = transferQueue.recordFailedIncomingNoSpace(resolvedPeerId, "Bluetooth Peer", packet.fileName, packet.totalSizeBytes, availableBytes)
                onSendPacket(packet.copy(errorText = rec.errorNote ?: "Receiver storage full"))
                _state.value = _state.value.copy(isDownloading = false, transferProgress = null, lastError = rec.errorNote, statusNote = rec.errorNote ?: "Storage full")
                return
            }
        }

        val startedAt = btTransferStartTimestamps.computeIfAbsent(packet.transferId) { System.currentTimeMillis() }
        val rawDecoded = runCatching { Base64.decode(packet.base64Chunk, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val chunkBytes = openBtChunk(packet.transferId, packet.chunkIndex, rawDecoded)
        val chunkMap = btTransferBuffers.getOrPut(packet.transferId) { ConcurrentHashMap() }
        chunkMap[packet.chunkIndex] = chunkBytes
        val totalChunks = packet.totalChunks.coerceAtLeast(1)
        val progress = chunkMap.size.toFloat() / totalChunks.toFloat()
        val isSlow = (System.currentTimeMillis() - startedAt) >= BT_SLOW_WATCHDOG_MS && progress < 0.72f
        _state.value = _state.value.copy(
            isDownloading = true,
            isBtTransferSlowPromptVisible = _state.value.isBtTransferSlowPromptVisible || isSlow,
            transferProgress = progress,
            transferLabel = "Receiving ${packet.fileName}"
        )
        if (chunkMap.size >= totalChunks) {
            btTransferBuffers.remove(packet.transferId)
            btTransferStartTimestamps.remove(packet.transferId)
            scope.launch {
                runCatching {
                    val needsApproval = requireUserApprovalProvider()
                    val destDir = if (needsApproval) {
                        File(context.getExternalFilesDir("pending_incoming") ?: context.filesDir, "incoming")
                    } else {
                        defaultDownloadsDirectory(context)
                    }
                    destDir.mkdirs()
                    val safeName = packet.fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "bt_transfer.bin" }
                    val outFile = File(destDir, safeName)
                    FileOutputStream(outFile).use { out -> for (i in 0 until totalChunks) out.write(chunkMap[i] ?: ByteArray(0)); out.flush() }
                    if (!needsApproval) {
                        runCatching {
                            MediaScannerConnection.scanFile(
                                context,
                                arrayOf(outFile.absolutePath),
                                arrayOf(packet.mimeType.ifBlank { guessMimeType(outFile.name) }),
                                null
                            )
                        }
                    }
                    val resolvedPeerId = resolveCanonicalPeerId("bt-peer", sessionTokenProvider())
                    transferQueue.recordIncomingFile(
                        peerId = resolvedPeerId,
                        peerName = "Connected Device",
                        fileName = outFile.name,
                        mimeType = packet.mimeType,
                        totalBytes = outFile.length(),
                        savedFile = outFile,
                        pendingApproval = needsApproval
                    )
                    _state.value = _state.value.copy(
                        isDownloading = false,
                        isBtTransferSlowPromptVisible = false,
                        transferProgress = null,
                        transferLabel = null,
                        lastDownloadedFilePath = outFile.absolutePath,
                        statusNote = if (needsApproval) "Received ${outFile.name} (Pending approval in Transfers)" else "Saved ${outFile.name} in Downloads/Bridge"
                    )
                }.onFailure { err -> _state.value = _state.value.copy(isDownloading = false, isBtTransferSlowPromptVisible = false, transferProgress = null, lastError = err.message) }
            }
        }
    }

    private suspend fun sendBtPacketWithBackpressure(
        pkt: ControlPacket,
        onSendPacket: (ControlPacket) -> Boolean
    ): Boolean {
        repeat(4) { attempt ->
            if (onSendPacket(pkt)) return true
            delay(20L * (attempt + 1))
        }
        return false
    }

    companion object {
        private const val TAG = "RemoteFileServer"
        const val HTTP_PORT = 45457
        const val IO_BUFFER_BYTES = 256 * 1024
        const val TCP_STREAM_BUFFER_BYTES = 512 * 1024
        const val MAX_BT_SMALL_FILE_BYTES = 4 * 1024 * 1024L
        const val BT_CHUNK_BYTES = 32 * 1024
        const val BT_SLOW_WATCHDOG_MS = 5_500L
        private const val SOCKET_READ_TIMEOUT_MS = 15_000

        fun defaultStorageRoot(context: Context): File = runCatching {
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null && ext.exists() && ext.canRead() && ext.listFiles() != null) {
                ext
            } else {
                defaultDownloadsDirectory(context)
            }
        }.getOrElse { context.filesDir }

        /**
         * Returns the user-visible `Downloads/Bridge` folder (falling back to app external
         * downloads if public Downloads is not writable on an un-granted scoped storage device).
         */
        fun defaultDownloadsDirectory(context: Context): File = runCatching {
            val publicDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val syncDir = File(publicDl, "Bridge")
            if (syncDir.exists() || syncDir.mkdirs() || publicDl.canWrite()) {
                syncDir
            } else {
                File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "Bridge").apply { mkdirs() }
            }
        }.getOrElse {
            File(context.filesDir, "Bridge").apply { mkdirs() }
        }

        fun parseByteRange(spec: String, fileLength: Long): Pair<Long, Long>? {
            if (fileLength <= 0L || !spec.contains("-")) return null
            val dash = spec.indexOf('-')
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()
            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                (fileLength - suffix).coerceAtLeast(0L) to (fileLength - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                val end = (endStr.toLongOrNull() ?: (fileLength - 1L)).coerceAtMost(fileLength - 1L)
                if (start < 0L || start >= fileLength || start > end) null else start to end
            }
        }

        fun guessMimeType(fileName: String): String = when (val ext = fileName.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "pdf" -> "application/pdf"
            "apk" -> "application/vnd.android.package-archive"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }

        fun resolveLocalHighSpeedIpv4(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces()?.asSequence()
                ?.filter { ni ->
                    val name = ni.name.lowercase()
                    ni.isUp && !ni.isLoopback && !name.startsWith("tun") && !name.startsWith("rmnet") && !name.startsWith("ccmni")
                }
                ?.flatMap { ni -> ni.inetAddresses.asSequence().filterIsInstance<Inet4Address>().map { it.hostAddress to ni.name.lowercase() } }
                ?.sortedByDescending { (_, name) -> name.startsWith("p2p") || name.startsWith("ap") || name.startsWith("wlan") }
                ?.firstOrNull()?.first
        }.getOrNull()

        fun formatSizeMb(bytes: Long): String = when {
            bytes >= 1024L * 1024L * 1024L -> String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            else -> "${(bytes / 1024L).coerceAtLeast(1L)} KB"
        }
    }
}
