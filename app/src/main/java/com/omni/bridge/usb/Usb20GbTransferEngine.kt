package com.omni.bridge.usb

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkSeal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

class InsufficientStorageException(
    val requiredBytes: Long,
    val availableBytes: Long
) : IOException("Insufficient storage: required=$requiredBytes bytes, available=$availableBytes bytes")

data class UsbBlockCheckpoint(
    val blockIndex: Long,
    val offsetBytes: Long,
    val blockLength: Long,
    val sha256Hex: String
)

data class UsbTransferResult(
    val sessionId: String,
    val fileName: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val resumedFromOffset: Long,
    val destinationUri: Uri? = null,
    val destinationFile: File? = null,
    val usedSyncPartFallback: Boolean = false,
    val checkpoints: List<UsbBlockCheckpoint> = emptyList()
)

data class DestinationTarget(
    val channel: FileChannel,
    val uri: Uri?,
    val file: File?,
    val isSyncPartFallback: Boolean,
    private val pfd: ParcelFileDescriptor? = null,
    private val raf: RandomAccessFile? = null
) : Closeable {
    override fun close() {
        runCatching { channel.force(true) }
        runCatching { channel.close() }
        runCatching { pfd?.close() }
        runCatching { raf?.close() }
    }
}

/**
 * High-speed 20 GB+ wired USB transfer engine supporting:
 * - Pre-flight [StatFs.getAvailableBytes] space verification
 * - 1-4 MB direct [ByteBuffer] streaming (< 16 MB RAM footprint)
 * - 64-bit file offsets + 64 MB block SHA-256 checkpoint resume
 * - In-place `MediaStore.Downloads` `"rw"` [FileChannel] with automatic `.syncpart` fallback
 * - [LinkSeal] AES-256-GCM encryption (using [ThreadLocal] [Cipher])
 * - 4-stream parallel TCP helper for USB NCM Ethernet + [UsbOneSecondSpeedMonitor] telemetry
 */
class Usb20GbTransferEngine(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_BYTES
) {
    init {
        require(chunkSizeBytes in MIN_CHUNK_BYTES..MAX_CHUNK_BYTES) {
            "chunkSizeBytes must be between $MIN_CHUNK_BYTES and $MAX_CHUNK_BYTES (got $chunkSizeBytes)"
        }
    }

    /**
     * Verifies via [StatFs.getAvailableBytes] that [targetDir] has at least [requiredBytes] free.
     */
    @Throws(InsufficientStorageException::class)
    fun verifyAvailableStorage(targetDir: File, requiredBytes: Long) {
        if (requiredBytes <= 0L) return
        val probeDir = if (targetDir.exists()) targetDir else (targetDir.parentFile ?: targetDir)
        if (!probeDir.exists()) {
            probeDir.mkdirs()
        }
        val statAvailable = runCatching { StatFs(probeDir.absolutePath).availableBytes }.getOrDefault(0L)
        val available = if (statAvailable > 0L) statAvailable else probeDir.usableSpace
        if (available < requiredBytes) {
            throw InsufficientStorageException(requiredBytes = requiredBytes, availableBytes = available)
        }
    }

    /**
     * Computes SHA-256 digests for every 64 MB block in [channel] using a bounded 1 MB buffer.
     */
    @Throws(IOException::class)
    fun computeBlockCheckpoints(
        channel: FileChannel,
        totalBytes: Long,
        blockSize: Long = CHECKPOINT_BLOCK_BYTES
    ): List<UsbBlockCheckpoint> {
        val checkpoints = mutableListOf<UsbBlockCheckpoint>()
        val buf = ByteBuffer.allocateDirect(MIN_CHUNK_BYTES)
        var offset = 0L
        var blockIdx = 0L
        while (offset < totalBytes) {
            val len = min(blockSize, totalBytes - offset)
            val digest = sha256Block(channel, offset, len, buf)
            checkpoints.add(
                UsbBlockCheckpoint(
                    blockIndex = blockIdx,
                    offsetBytes = offset,
                    blockLength = len,
                    sha256Hex = digest
                )
            )
            offset += len
            blockIdx++
        }
        return checkpoints
    }

    /**
     * Verifies existing 64 MB blocks on disk against [expectedCheckpoints] and returns the
     * highest contiguous verified 64-bit byte offset from which transfer can resume.
     */
    @Throws(IOException::class)
    fun verifyResumeOffset(
        channel: FileChannel,
        expectedCheckpoints: List<UsbBlockCheckpoint>
    ): Long {
        if (expectedCheckpoints.isEmpty()) return 0L
        val fileSize = channel.size()
        val buf = ByteBuffer.allocateDirect(MIN_CHUNK_BYTES)
        var verifiedOffset = 0L
        for (cp in expectedCheckpoints.sortedBy { it.offsetBytes }) {
            if (cp.offsetBytes != verifiedOffset) break
            if (cp.offsetBytes + cp.blockLength > fileSize) break
            val actualHash = sha256Block(channel, cp.offsetBytes, cp.blockLength, buf)
            if (!actualHash.equals(cp.sha256Hex, ignoreCase = true)) break
            verifiedOffset += cp.blockLength
        }
        return verifiedOffset
    }

    /**
     * Opens an in-place `"rw"` [FileChannel] in `MediaStore.Downloads` (API 29+), automatically
     * falling back to `<fallbackDir>/<fileName>.syncpart` if the OEM rejects `"rw"` mode.
     */
    @Throws(IOException::class)
    fun openDestinationChannel(
        context: Context,
        fileName: String,
        mimeType: String = "application/octet-stream",
        totalBytes: Long,
        fallbackDir: File? = null
    ): DestinationTarget {
        val resolvedFallbackDir = fallbackDir
            ?: context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "downloads")
        verifyAvailableStorage(resolvedFallbackDir, totalBytes)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fallbackDir == null) {
            val resolver = context.contentResolver
            val existingUri = findPendingMediaStoreDownload(context, fileName)
            val uri = existingUri ?: run {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            }

            if (uri != null) {
                val pfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
                if (pfd != null) {
                    val channel = ParcelFileDescriptor.AutoCloseOutputStream(pfd).channel
                    return DestinationTarget(
                        channel = channel,
                        uri = uri,
                        file = null,
                        isSyncPartFallback = false,
                        pfd = pfd,
                        raf = null
                    )
                } else if (existingUri == null) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }

        if (!resolvedFallbackDir.exists()) {
            resolvedFallbackDir.mkdirs()
        }
        val syncPartFile = File(resolvedFallbackDir, "$fileName$SYNCPART_SUFFIX")
        val raf = RandomAccessFile(syncPartFile, "rw")
        return DestinationTarget(
            channel = raf.channel,
            uri = null,
            file = syncPartFile,
            isSyncPartFallback = true,
            pfd = null,
            raf = raf
        )
    }

    /**
     * Finalizes a [DestinationTarget] after transfer completion: clears `IS_PENDING` on
     * `MediaStore.Downloads` or renames `.syncpart` to the final filename.
     */
    fun finalizeDestination(context: Context, target: DestinationTarget, finalFileName: String): File? {
        target.close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.uri != null && !target.isSyncPartFallback) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(target.uri, values, null, null) }
            return null
        }
        val partFile = target.file ?: return null
        val finalFile = File(partFile.parentFile, finalFileName)
        if (finalFile.exists()) {
            finalFile.delete()
        }
        return if (partFile.renameTo(finalFile)) finalFile else partFile
    }

    /**
     * Streams a large file over a [WiredUsbLink] (Host or Accessory AOA) using a single
     * 1-4 MB direct buffer, optional [LinkSeal] AES-256-GCM encryption, and 1,000 ms telemetry.
     */
    suspend fun sendFileOverUsbLink(
        link: WiredUsbLink,
        sourceFile: File,
        sessionId: String,
        linkSeal: LinkSeal? = null,
        scope: CoroutineScope,
        startOffset: Long = 0L,
        onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null
    ): UsbTransferResult = withContext(Dispatchers.IO) {
        val totalBytes = sourceFile.length()
        val effectiveStart = startOffset.coerceIn(0L, totalBytes)
        val monitor = UsbOneSecondSpeedMonitor(
            sessionId = sessionId,
            fileName = sourceFile.name,
            linkMode = "USB_AOA",
            totalBytes = totalBytes
        )
        monitor.start(scope, initialBytes = effectiveStart, onTelemetry = onTelemetry)

        val directBuf = ByteBuffer.allocateDirect(chunkSizeBytes)
        val scratchHeap = ByteArray(chunkSizeBytes)
        val checkpoints = mutableListOf<UsbBlockCheckpoint>()
        val blockDigest = MessageDigest.getInstance("SHA-256")
        var blockStart = effectiveStart
        var bytesInBlock = 0L
        var offset = effectiveStart

        try {
            RandomAccessFile(sourceFile, "r").use { raf ->
                val channel = raf.channel
                channel.position(effectiveStart)
                while (offset < totalBytes) {
                    directBuf.clear()
                    val toRead = min(chunkSizeBytes.toLong(), totalBytes - offset).toInt()
                    directBuf.limit(toRead)
                    val read = channel.read(directBuf)
                    if (read <= 0) break
                    directBuf.flip()
                    directBuf.get(scratchHeap, 0, read)

                    val plainSlice = if (read == scratchHeap.size) scratchHeap else scratchHeap.copyOf(read)
                    blockDigest.update(plainSlice, 0, read)
                    bytesInBlock += read

                    val payload = if (linkSeal != null) {
                        require(linkSeal.preferredCipher == LinkCipherSuite.AES_256_GCM) {
                            "USB engine expects AES_256_GCM LinkSeal"
                        }
                        linkSeal.sealAesGcm(plainSlice, offsetAad(offset))
                    } else {
                        plainSlice
                    }

                    val frame = encodeChunkFrame(offset, payload, encrypted = linkSeal != null)
                    link.writeChunk(frame, frame.size)

                    offset += read
                    monitor.recordBytes(read.toLong())

                    if (bytesInBlock >= CHECKPOINT_BLOCK_BYTES || offset == totalBytes) {
                        checkpoints.add(
                            UsbBlockCheckpoint(
                                blockIndex = blockStart / CHECKPOINT_BLOCK_BYTES,
                                offsetBytes = blockStart,
                                blockLength = bytesInBlock,
                                sha256Hex = blockDigest.digest().toHexString()
                            )
                        )
                        blockStart = offset
                        bytesInBlock = 0L
                    }
                }
            }
        } finally {
            monitor.stop(emitFinal = true, onTelemetry = onTelemetry)
        }

        UsbTransferResult(
            sessionId = sessionId,
            fileName = sourceFile.name,
            bytesTransferred = offset,
            totalBytes = totalBytes,
            resumedFromOffset = effectiveStart,
            checkpoints = checkpoints
        )
    }

    /**
     * Receives a large file over a [WiredUsbLink] into `MediaStore.Downloads` `"rw"` [FileChannel]
     * (falling back to `.syncpart`), verifying 64 MB block checkpoints for resume.
     */
    suspend fun receiveFileOverUsbLink(
        context: Context,
        link: WiredUsbLink,
        sessionId: String,
        fileName: String,
        totalBytes: Long,
        linkSeal: LinkSeal? = null,
        scope: CoroutineScope,
        checkpoints: List<UsbBlockCheckpoint> = emptyList(),
        fallbackDir: File? = null,
        onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null
    ): UsbTransferResult = withContext(Dispatchers.IO) {
        val target = openDestinationChannel(
            context = context,
            fileName = fileName,
            totalBytes = totalBytes,
            fallbackDir = fallbackDir
        )
        val resumeOffset = verifyResumeOffset(target.channel, checkpoints)
        val monitor = UsbOneSecondSpeedMonitor(
            sessionId = sessionId,
            fileName = fileName,
            linkMode = "USB_AOA",
            totalBytes = totalBytes
        )
        monitor.start(scope, initialBytes = resumeOffset, onTelemetry = onTelemetry)

        val readBuf = ByteArray(chunkSizeBytes + FRAME_OVERHEAD_RESERVE)
        var currentOffset = resumeOffset

        try {
            while (currentOffset < totalBytes) {
                val n = link.readChunk(readBuf)
                if (n <= 0) break
                val (chunkOffset, payload, encrypted) = decodeChunkFrame(readBuf, n)
                val plain = if (encrypted) {
                    val seal = linkSeal ?: throw IOException("Encrypted USB frame received without LinkSeal")
                    seal.open(payload, offsetAad(chunkOffset))
                        ?: throw IOException("LinkSeal AES-256-GCM authentication failed at offset=$chunkOffset")
                } else {
                    payload
                }

                val writeBuf = ByteBuffer.wrap(plain)
                var writtenTotal = 0
                while (writeBuf.hasRemaining()) {
                    writtenTotal += target.channel.write(writeBuf, chunkOffset + writtenTotal)
                }
                currentOffset = maxOf(currentOffset, chunkOffset + plain.size)
                monitor.recordBytes(plain.size.toLong())
            }
        } finally {
            monitor.stop(emitFinal = true, onTelemetry = onTelemetry)
        }

        val finalFile = if (currentOffset >= totalBytes) {
            finalizeDestination(context, target, fileName)
        } else {
            target.close()
            target.file
        }
        UsbTransferResult(
            sessionId = sessionId,
            fileName = fileName,
            bytesTransferred = currentOffset,
            totalBytes = totalBytes,
            resumedFromOffset = resumeOffset,
            destinationUri = target.uri,
            destinationFile = finalFile ?: target.file,
            usedSyncPartFallback = target.isSyncPartFallback
        )
    }

    /**
     * 4-stream parallel TCP sender for USB NCM / RNDIS Ethernet (`TRANSPORT_ETHERNET`).
     * Caps per-stream buffer allocation so total RAM remains `< 16 MB`.
     */
    suspend fun sendFileParallelNcmTcp(
        host: String,
        port: Int,
        sourceFile: File,
        sessionId: String,
        streamCount: Int = DEFAULT_NCM_STREAMS,
        linkSealFactory: (() -> LinkSeal)? = null,
        scope: CoroutineScope,
        onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null
    ): UsbTransferResult = withContext(Dispatchers.IO) {
        val totalBytes = sourceFile.length()
        val streams = streamCount.coerceIn(1, MAX_NCM_STREAMS)
        val perStreamChunk = min(chunkSizeBytes, MAX_TOTAL_RAM_BUDGET / streams)
            .coerceAtLeast(MIN_CHUNK_BYTES)

        val monitor = UsbOneSecondSpeedMonitor(
            sessionId = sessionId,
            fileName = sourceFile.name,
            linkMode = "USB_NCM_${streams}X_TCP",
            totalBytes = totalBytes
        )
        monitor.start(scope, initialBytes = 0L, onTelemetry = onTelemetry)

        try {
            coroutineScope {
                val sliceSize = (totalBytes + streams - 1) / streams
                (0 until streams).map { idx ->
                    val rangeStart = idx * sliceSize
                    val rangeEnd = min(totalBytes, rangeStart + sliceSize)
                    async(Dispatchers.IO) {
                        if (rangeStart >= rangeEnd) return@async 0L
                        val seal = linkSealFactory?.invoke()
                        val directBuf = ByteBuffer.allocateDirect(perStreamChunk)
                        val heapBuf = ByteArray(perStreamChunk)
                        var sent = 0L
                        Socket().use { socket ->
                            socket.tcpNoDelay = true
                            socket.sendBufferSize = perStreamChunk
                            socket.connect(InetSocketAddress(host, port), TCP_CONNECT_TIMEOUT_MS)
                            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 64 * 1024))
                            RandomAccessFile(sourceFile, "r").use { raf ->
                                val channel = raf.channel
                                var pos = rangeStart
                                while (pos < rangeEnd) {
                                    directBuf.clear()
                                    val toRead = min(perStreamChunk.toLong(), rangeEnd - pos).toInt()
                                    directBuf.limit(toRead)
                                    val read = channel.read(directBuf, pos)
                                    if (read <= 0) break
                                    directBuf.flip()
                                    directBuf.get(heapBuf, 0, read)
                                    val plain = if (read == heapBuf.size) heapBuf else heapBuf.copyOf(read)
                                    val payload = seal?.sealAesGcm(plain, offsetAad(pos)) ?: plain
                                    out.writeLong(pos)
                                    out.writeBoolean(seal != null)
                                    out.writeInt(payload.size)
                                    out.write(payload)
                                    pos += read
                                    sent += read
                                    monitor.recordBytes(read.toLong())
                                }
                                out.writeLong(-1L) // stream EOF marker
                                out.flush()
                            }
                        }
                        sent
                    }
                }.awaitAll()
            }
        } finally {
            monitor.stop(emitFinal = true, onTelemetry = onTelemetry)
        }

        UsbTransferResult(
            sessionId = sessionId,
            fileName = sourceFile.name,
            bytesTransferred = totalBytes,
            totalBytes = totalBytes,
            resumedFromOffset = 0L
        )
    }

    /**
     * 4-stream parallel TCP receiver for USB NCM / RNDIS Ethernet, writing each stream directly
     * at its 64-bit offset into the shared [DestinationTarget].
     */
    suspend fun receiveFileParallelNcmTcp(
        context: Context,
        serverSocket: ServerSocket,
        sessionId: String,
        fileName: String,
        totalBytes: Long,
        streamCount: Int = DEFAULT_NCM_STREAMS,
        linkSealFactory: (() -> LinkSeal)? = null,
        scope: CoroutineScope,
        fallbackDir: File? = null,
        onTelemetry: ((UsbTransferTelemetry) -> Unit)? = null
    ): UsbTransferResult = withContext(Dispatchers.IO) {
        val streams = streamCount.coerceIn(1, MAX_NCM_STREAMS)
        val target = openDestinationChannel(
            context = context,
            fileName = fileName,
            totalBytes = totalBytes,
            fallbackDir = fallbackDir
        )
        val monitor = UsbOneSecondSpeedMonitor(
            sessionId = sessionId,
            fileName = fileName,
            linkMode = "USB_NCM_${streams}X_TCP",
            totalBytes = totalBytes
        )
        monitor.start(scope, initialBytes = 0L, onTelemetry = onTelemetry)

        var totalReceived = 0L
        try {
            val counts = coroutineScope {
                (0 until streams).map {
                    val client = serverSocket.accept()
                    async(Dispatchers.IO) {
                        var streamBytes = 0L
                        val seal = linkSealFactory?.invoke()
                        client.use { socket ->
                            socket.tcpNoDelay = true
                            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
                            while (true) {
                                val offset = input.readLong()
                                if (offset < 0L) break
                                val encrypted = input.readBoolean()
                                val len = input.readInt()
                                if (len <= 0 || len > MAX_CHUNK_BYTES + FRAME_OVERHEAD_RESERVE) {
                                    throw IOException("Invalid USB NCM chunk length: $len")
                                }
                                val payload = ByteArray(len)
                                input.readFully(payload)
                                val plain = if (encrypted) {
                                    val activeSeal = seal ?: throw IOException("Encrypted NCM frame without LinkSeal")
                                    activeSeal.open(payload, offsetAad(offset))
                                        ?: throw IOException("LinkSeal auth failed at NCM offset=$offset")
                                } else {
                                    payload
                                }
                                val writeBuf = ByteBuffer.wrap(plain)
                                var pos = offset
                                while (writeBuf.hasRemaining()) {
                                    pos += target.channel.write(writeBuf, pos)
                                }
                                streamBytes += plain.size
                                monitor.recordBytes(plain.size.toLong())
                            }
                        }
                        streamBytes
                    }
                }.awaitAll()
            }
            totalReceived = counts.sum()
        } finally {
            monitor.stop(emitFinal = true, onTelemetry = onTelemetry)
        }

        val finalFile = if (totalReceived >= totalBytes) {
            finalizeDestination(context, target, fileName)
        } else {
            target.close()
            target.file
        }
        UsbTransferResult(
            sessionId = sessionId,
            fileName = fileName,
            bytesTransferred = totalReceived,
            totalBytes = totalBytes,
            resumedFromOffset = 0L,
            destinationUri = target.uri,
            destinationFile = finalFile ?: target.file,
            usedSyncPartFallback = target.isSyncPartFallback
        )
    }

    /**
     * Thread-safe AES-256-GCM helper using per-call [Cipher] instantiation (Conscrypt AEAD-safe).
     */
    fun sealChunkAes256Gcm(key32: ByteArray, nonce12: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    fun openChunkAes256Gcm(key32: ByteArray, nonce12: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(sealed)
    }

    private fun sha256Block(channel: FileChannel, offset: Long, length: Long, buf: ByteBuffer): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = length
        var pos = offset
        val tmp = ByteArray(MIN_CHUNK_BYTES)
        while (remaining > 0L) {
            buf.clear()
            val toRead = min(remaining, buf.capacity().toLong()).toInt()
            buf.limit(toRead)
            val read = channel.read(buf, pos)
            if (read <= 0) break
            buf.flip()
            buf.get(tmp, 0, read)
            digest.update(tmp, 0, read)
            pos += read
            remaining -= read
        }
        return digest.digest().toHexString()
    }

    private fun findPendingMediaStoreDownload(context: Context, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.IS_PENDING} = 1"
        val args = arrayOf(fileName)
        return runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun encodeChunkFrame(offset: Long, payload: ByteArray, encrypted: Boolean): ByteArray {
        val buf = ByteBuffer.allocate(FRAME_HEADER_BYTES + payload.size)
        buf.putInt(FRAME_MAGIC)
        buf.putLong(offset)
        buf.put(if (encrypted) 1.toByte() else 0.toByte())
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    private fun decodeChunkFrame(raw: ByteArray, length: Int): Triple<Long, ByteArray, Boolean> {
        if (length < FRAME_HEADER_BYTES) {
            throw IOException("Truncated USB chunk frame ($length bytes)")
        }
        val buf = ByteBuffer.wrap(raw, 0, length)
        val magic = buf.int
        if (magic != FRAME_MAGIC) {
            throw IOException("Invalid USB chunk frame magic: 0x${magic.toString(16)}")
        }
        val offset = buf.long
        val encrypted = buf.get().toInt() != 0
        val payloadLen = buf.int
        if (payloadLen < 0 || FRAME_HEADER_BYTES + payloadLen > length) {
            throw IOException("Invalid USB chunk payload length: $payloadLen")
        }
        val payload = ByteArray(payloadLen)
        buf.get(payload)
        return Triple(offset, payload, encrypted)
    }

    private fun offsetAad(offset: Long): ByteArray {
        return ByteBuffer.allocate(8).putLong(offset).array()
    }

    private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

    companion object {
        const val MIN_CHUNK_BYTES = 1 * 1024 * 1024 // 1 MB
        const val DEFAULT_CHUNK_BYTES = 2 * 1024 * 1024 // 2 MB
        const val MAX_CHUNK_BYTES = 4 * 1024 * 1024 // 4 MB
        const val MAX_TOTAL_RAM_BUDGET = 15 * 1024 * 1024 // < 16 MB RAM
        const val CHECKPOINT_BLOCK_BYTES = 64L * 1024L * 1024L // 64 MB
        const val DEFAULT_NCM_STREAMS = 4
        const val MAX_NCM_STREAMS = 4
        private const val SYNCPART_SUFFIX = ".syncpart"
        private const val FRAME_MAGIC = 0x53425531 // "SBU1"
        private const val FRAME_HEADER_BYTES = 4 + 8 + 1 + 4
        private const val FRAME_OVERHEAD_RESERVE = 1024
        private const val TCP_CONNECT_TIMEOUT_MS = 10_000
    }
}
