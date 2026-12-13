package com.omni.bridge.files

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import com.omni.bridge.PacketCodec
import com.omni.bridge.RemoteFileAndStreamServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream

@Serializable
enum class TransferDirection {
    OUTGOING_SEND,
    INCOMING_RECEIVE
}

@Serializable
enum class QueuedTransferStatus(val label: String) {
    WAITING_FOR_CONNECTION("Queued (Waiting for Connect)"),
    WAITING_FOR_WIFI_BOOST("Queued (Waking Wi-Fi for >5MB File)"),
    PENDING_USER_APPROVAL("Pending Receiver Approval"),
    TRANSFERRING("Transferring..."),
    COMPLETED("Completed"),
    FAILED_NO_SPACE("Stopped — Receiver Storage Full"),
    FAILED_ERROR("Interrupted — Will Resume on Next Connect")
}

@Serializable
data class FileTransferRecord(
    val transferId: String,
    val peerId: String,
    val peerName: String,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long,
    val bytesTransferred: Long = 0L,
    val direction: TransferDirection = TransferDirection.OUTGOING_SEND,
    val status: QueuedTransferStatus = QueuedTransferStatus.WAITING_FOR_CONNECTION,
    val remoteTargetDir: String = "",
    val localStagedOrSavedPath: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val errorNote: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Persistent Offline & Deferred File Transfer Queue + Transfer Section History.
 *
 * - Fixes Bug F1: Extracts the real display name (`OpenableColumns.DISPLAY_NAME`) from picked URIs
 *   so uploaded files never arrive named `"upload_temp.bin"`.
 * - Fixes Bug F2 & User Requirement: When two saved devices are disconnected or far apart, picking a file
 *   queues it persistently in [records] (`WAITING_FOR_CONNECTION`) without wasting battery polling.
 *   As soon as the Host or Receiver initiates a connection and links:
 *   - If connected over Wi-Fi/Hotspot, it uploads immediately (with HTTP `X-Resume-Offset` byte resume).
 *   - If connected over Bluetooth only: files `<= 5 MB` send immediately over Bluetooth; files `> 5 MB`
 *     automatically trigger Wi-Fi Direct / Hotspot elevation and send at high speed once connected.
 * - Tracks all received files saved into `Downloads/Bridge` (or staged when privacy confirmation
 *   is enabled) so the Receiver sees them in the Transfers & Queue section of the Files tab.
 */
class OfflineFileTransferQueue(private val context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _records = MutableStateFlow(loadRecordsFromDisk())
    val records: StateFlow<List<FileTransferRecord>> = _records.asStateFlow()

    fun getRecordsForPeer(peerId: String): List<FileTransferRecord> {
        val clean = peerId.trim()
        if (clean.isEmpty()) return _records.value
        return _records.value.filter { it.peerId == clean || it.peerId.isBlank() }
    }

    /**
     * Resolves the real filename and byte size from a picked `content://` or `file://` [uri],
     * copies it to a safe staging file so it remains available even if the peer connects days later,
     * and inserts a [FileTransferRecord] into the queue.
     */
    fun stageOutgoingUriForPeer(
        peerId: String,
        peerName: String,
        sourceUri: Uri,
        remoteTargetDir: String = ""
    ): FileTransferRecord? {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                sourceUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val (resolvedName, resolvedSize) = resolveUriDisplayNameAndSize(context, sourceUri)
        val safeName = sanitizeFileName(resolvedName)
        val mime = context.contentResolver.getType(sourceUri)
            ?: RemoteFileAndStreamServer.guessMimeType(safeName)

        val stageDir = File(
            context.getExternalFilesDir("queued_uploads") ?: context.filesDir,
            peerId.ifBlank { "default_peer" }.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        ).apply { mkdirs() }

        val stagedFile = resolveUniqueStagingFile(stageDir, safeName)
        val copiedBytes = runCatching {
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(stagedFile).use { output ->
                    input.copyTo(output, RemoteFileAndStreamServer.IO_BUFFER_BYTES)
                }
            } ?: -1L
        }.getOrDefault(-1L)

        if (copiedBytes < 0L || !stagedFile.exists()) return null
        val finalSize = if (resolvedSize > 0L) resolvedSize else stagedFile.length()

        val record = FileTransferRecord(
            transferId = "tx-${System.currentTimeMillis()}-${safeName.hashCode() and 0xFFFF}",
            peerId = peerId,
            peerName = peerName,
            fileName = safeName,
            mimeType = mime,
            totalBytes = finalSize,
            bytesTransferred = 0L,
            direction = TransferDirection.OUTGOING_SEND,
            status = QueuedTransferStatus.WAITING_FOR_CONNECTION,
            remoteTargetDir = remoteTargetDir,
            localStagedOrSavedPath = stagedFile.absolutePath,
            timestampMs = System.currentTimeMillis()
        )
        upsertRecord(record)
        return record
    }

    fun recordIncomingFile(
        peerId: String,
        peerName: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        savedFile: File,
        pendingApproval: Boolean = false
    ): FileTransferRecord {
        val record = FileTransferRecord(
            transferId = "rx-${System.currentTimeMillis()}-${fileName.hashCode() and 0xFFFF}",
            peerId = peerId,
            peerName = peerName,
            fileName = fileName,
            mimeType = mimeType,
            totalBytes = totalBytes,
            bytesTransferred = totalBytes,
            direction = TransferDirection.INCOMING_RECEIVE,
            status = if (pendingApproval) QueuedTransferStatus.PENDING_USER_APPROVAL else QueuedTransferStatus.COMPLETED,
            localStagedOrSavedPath = savedFile.absolutePath,
            timestampMs = System.currentTimeMillis()
        )
        upsertRecord(record)
        return record
    }

    fun recordFailedIncomingNoSpace(
        peerId: String,
        peerName: String,
        fileName: String,
        requiredBytes: Long,
        availableBytes: Long
    ): FileTransferRecord {
        val neededMb = (requiredBytes / (1024L * 1024L)).coerceAtLeast(1L)
        val freeMb = (availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
        val msg = "Not enough storage space to receive $fileName (Needs ${neededMb} MB, Free ${freeMb} MB)"
        val record = FileTransferRecord(
            transferId = "rx-nospace-${System.currentTimeMillis()}",
            peerId = peerId,
            peerName = peerName,
            fileName = fileName,
            mimeType = RemoteFileAndStreamServer.guessMimeType(fileName),
            totalBytes = requiredBytes,
            bytesTransferred = 0L,
            direction = TransferDirection.INCOMING_RECEIVE,
            status = QueuedTransferStatus.FAILED_NO_SPACE,
            timestampMs = System.currentTimeMillis(),
            errorNote = msg
        )
        upsertRecord(record)
        return record
    }

    fun approveIncomingPendingFile(transferId: String): Boolean {
        val existing = _records.value.firstOrNull { it.transferId == transferId } ?: return false
        if (existing.status != QueuedTransferStatus.PENDING_USER_APPROVAL) return false
        val staged = File(existing.localStagedOrSavedPath)
        if (!staged.exists()) {
            removeRecord(transferId)
            return false
        }
        val destDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(context).apply { mkdirs() }
        val destCanonical = runCatching { destDir.canonicalFile }.getOrDefault(destDir)
        val safeName = sanitizeFileName(existing.fileName)
        val finalFile = resolveUniqueStagingFile(destCanonical, safeName)
        val finalCanonical = runCatching { finalFile.canonicalFile }.getOrNull() ?: return false
        if (!finalCanonical.path.startsWith(destCanonical.path + File.separator)) {
            return false
        }
        return runCatching {
            staged.copyTo(finalCanonical, overwrite = false)
            staged.delete()
            upsertRecord(
                existing.copy(
                    fileName = finalCanonical.name,
                    status = QueuedTransferStatus.COMPLETED,
                    localStagedOrSavedPath = finalCanonical.absolutePath
                )
            )
            true
        }.getOrDefault(false)
    }

    fun declineOrCancelTransfer(transferId: String) {
        val existing = _records.value.firstOrNull { it.transferId == transferId }
        if (existing != null && existing.status != QueuedTransferStatus.COMPLETED) {
            runCatching {
                val f = File(existing.localStagedOrSavedPath)
                if (f.exists() && (existing.direction == TransferDirection.OUTGOING_SEND || existing.status == QueuedTransferStatus.PENDING_USER_APPROVAL)) {
                    f.delete()
                }
            }
        }
        removeRecord(transferId)
    }

    fun clearCompletedRecords() {
        _records.value
            .filter { it.status == QueuedTransferStatus.COMPLETED }
            .forEach { cleanupStagedUploadFile(it) }
        val filtered = _records.value.filterNot { it.status == QueuedTransferStatus.COMPLETED }
        _records.value = filtered
        persistRecordsToDisk(filtered)
    }

    fun updateTransferProgress(
        transferId: String,
        bytesTransferred: Long,
        status: QueuedTransferStatus = QueuedTransferStatus.TRANSFERRING,
        errorNote: String? = null
    ) {
        val current = _records.value.toMutableList()
        val idx = current.indexOfFirst { it.transferId == transferId }
        if (idx < 0) return
        val updated = current[idx].copy(
            bytesTransferred = bytesTransferred,
            status = status,
            errorNote = errorNote
        )
        if (status == QueuedTransferStatus.COMPLETED) {
            cleanupStagedUploadFile(updated)
        }
        current[idx] = updated
        _records.value = current
        if (status != QueuedTransferStatus.TRANSFERRING) {
            persistRecordsToDisk(current)
        }
    }

    fun pendingOutgoingForPeer(peerId: String): List<FileTransferRecord> {
        return _records.value.filter {
            it.direction == TransferDirection.OUTGOING_SEND &&
                (it.peerId == peerId || it.peerId.isBlank()) &&
                (it.status == QueuedTransferStatus.WAITING_FOR_CONNECTION ||
                    it.status == QueuedTransferStatus.WAITING_FOR_WIFI_BOOST ||
                    it.status == QueuedTransferStatus.FAILED_ERROR)
        }
    }

    fun upsertRecord(record: FileTransferRecord) {
        if (record.status == QueuedTransferStatus.COMPLETED) {
            cleanupStagedUploadFile(record)
        }
        val current = _records.value.toMutableList()
        val idx = current.indexOfFirst { it.transferId == record.transferId }
        if (idx >= 0) {
            current[idx] = record
        } else {
            current.add(0, record)
        }
        val trimmed = current.take(MAX_RECORDS)
        _records.value = trimmed
        persistRecordsToDisk(trimmed)
    }

    private fun resolveUniqueStagingFile(dir: File, fileName: String): File {
        val cleanName = sanitizeFileName(fileName)
        val candidate = File(dir, cleanName)
        if (!candidate.exists()) return candidate
        val dotIdx = cleanName.lastIndexOf('.')
        val base = if (dotIdx > 0) cleanName.substring(0, dotIdx) else cleanName
        val ext = if (dotIdx > 0) cleanName.substring(dotIdx) else ""
        var counter = 1
        while (true) {
            val numbered = File(dir, "$base ($counter)$ext")
            if (!numbered.exists()) return numbered
            counter++
        }
    }

    private fun cleanupStagedUploadFile(record: FileTransferRecord) {
        if (record.direction != TransferDirection.OUTGOING_SEND) return
        val path = record.localStagedOrSavedPath
        if (path.isBlank()) return
        runCatching {
            val f = File(path)
            val queuedRoot = (context.getExternalFilesDir("queued_uploads") ?: context.filesDir).canonicalPath
            val fCanon = f.canonicalPath
            if (f.exists() && f.isFile && (fCanon.startsWith(queuedRoot + File.separator) || path.contains("queued_uploads"))) {
                f.delete()
            }
        }
    }

    fun removeRecord(transferId: String) {
        val updated = _records.value.filterNot { it.transferId == transferId }
        _records.value = updated
        persistRecordsToDisk(updated)
    }

    private fun persistRecordsToDisk(list: List<FileTransferRecord>) {
        val encoded = runCatching { PacketCodec.json.encodeToString(list) }.getOrDefault("[]")
        prefs.edit().putString(KEY_RECORDS_JSON, encoded).apply()
    }

    private fun loadRecordsFromDisk(): List<FileTransferRecord> {
        val raw = prefs.getString(KEY_RECORDS_JSON, "[]").orEmpty()
        return runCatching {
            PacketCodec.json.decodeFromString<List<FileTransferRecord>>(raw)
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "bridge_file_transfer_queue"
        private const val KEY_RECORDS_JSON = "records_json"
        private const val MAX_RECORDS = 80

        fun resolveUriDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
            var displayName: String? = null
            var sizeBytes = -1L
            if (uri.scheme.equals("content", ignoreCase = true)) {
                runCatching {
                    context.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }
            val fallbackName = uri.lastPathSegment
                ?.substringAfterLast('/')
                ?.substringAfterLast(':')
                ?.takeIf { it.isNotBlank() }
                ?: "shared_file_${System.currentTimeMillis()}"
            return (displayName?.takeIf { it.isNotBlank() } ?: fallbackName) to sizeBytes
        }

        fun sanitizeFileName(raw: String): String {
            return raw.substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("[\\r\\n\\t]"), "")
                .trim()
                .ifBlank { "shared_file_${System.currentTimeMillis()}.bin" }
        }
    }
}
