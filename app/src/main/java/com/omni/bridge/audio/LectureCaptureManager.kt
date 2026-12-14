package com.omni.bridge.audio

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.omni.bridge.security.BankingAppPauseGuard
import com.omni.bridge.security.LinkCipherSuite
import com.omni.bridge.security.LinkRole
import com.omni.bridge.security.LinkSeal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Encrypted audio chunk produced by [LectureCaptureManager] for live streaming or backfill.
 */
data class LectureChunkPacket(
    val sessionId: String,
    val seq: Long,
    val timestampMs: Long,
    val sampleRateHz: Int,
    val channels: Int,
    val sealedPayload: ByteArray
)

/**
 * Bounded request for missed lecture chunks from a peer device.
 */
data class LectureBackfillRequest(
    val sessionId: String,
    val fromSeq: Long,
    val toSeq: Long
)

data class LectureCaptureUiState(
    val isRecording: Boolean = false,
    val sessionId: String = "",
    val boostDb: Float = 0f,
    val chunkCount: Long = 0L,
    val pausedByPrivacyGuard: Boolean = false,
    val pausedByAudioFocus: Boolean = false,
    val statusMessage: String = "Idle"
)

/**
 * Secondary-phone Lecture Capture engine:
 * - Records microphone PCM16 with configurable `+0..+12 dB` digital gain boost.
 * - Strictly disables local monitor playback (no `AudioTrack` feedback loop).
 * - Displays a persistent notification while active.
 * - Integrates [BankingAppPauseGuard] and [BridgeAudioFocusCoordinator] (`LECTURE_CAPTURE`).
 * - Seals every audio chunk with [LinkSeal] and persists to
 *   `filesDir/lectures/<sanitizedSessionId>/chunk_%06d.enc`.
 * - Streams chunks live and serves bounded [LectureBackfillRequest] queries.
 */
class LectureCaptureManager(
    private val context: Context,
    private val audioFocusCoordinator: BridgeAudioFocusCoordinator = BridgeAudioFocusCoordinator.getShared(context),
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lecturesRootDir = File(appContext.filesDir, "lectures")

    private val _state = MutableStateFlow(LectureCaptureUiState())
    val state: StateFlow<LectureCaptureUiState> = _state.asStateFlow()

    private val _liveChunks = MutableSharedFlow<LectureChunkPacket>(extraBufferCapacity = 32)
    val liveChunks: SharedFlow<LectureChunkPacket> = _liveChunks.asSharedFlow()

    private val isCapturing = AtomicBoolean(false)
    private val sequenceCounter = AtomicLong(0L)

    @Volatile
    private var boostDb: Float = 0f

    @Volatile
    private var pausedByPrivacyGuard: Boolean = false

    @Volatile
    private var pausedByAudioFocus: Boolean = false

    @Volatile
    private var activeSessionId: String = ""

    @Volatile
    private var sessionLinkSeal: LinkSeal? = null

    @Volatile
    private var liveChunkCallback: ((LectureChunkPacket) -> Unit)? = null

    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var captureJob: Job? = null

    private val focusCallbacks = object : BridgeAudioFocusCoordinator.FocusCallbacks {
        override fun onPauseForFocusLoss(isPermanent: Boolean) {
            pausedByAudioFocus = true
            syncPauseState()
            if (isPermanent) {
                stopCapture()
            }
        }

        override fun onResumeFromFocusGain() {
            pausedByAudioFocus = false
            syncPauseState()
        }
    }

    /**
     * Configures the [LinkSeal] used to AEAD-encrypt persisted and streamed lecture chunks.
     */
    fun configureSessionLinkSeal(
        masterKey: ByteArray,
        role: LinkRole,
        sessionSalt: ByteArray = ByteArray(0),
        cipherSuite: LinkCipherSuite = LinkCipherSuite.AES_256_GCM
    ) {
        sessionLinkSeal = LinkSeal(masterKey, role, sessionSalt, cipherSuite)
    }

    fun setSessionLinkSeal(seal: LinkSeal?) {
        sessionLinkSeal = seal
    }

    fun setBoostDb(db: Float) {
        val clamped = db.coerceIn(MIN_BOOST_DB, MAX_BOOST_DB)
        boostDb = clamped
        _state.update { it.copy(boostDb = clamped) }
    }

    /**
     * Starts microphone lecture capture for [rawSessionId] with no local monitor output.
     */
    fun startCapture(
        rawSessionId: String,
        initialBoostDb: Float = boostDb,
        onLiveChunk: ((LectureChunkPacket) -> Unit)? = null
    ): Boolean {
        if (isCapturing.get()) return false
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _state.update { it.copy(isRecording = false, statusMessage = "Microphone permission required") }
            return false
        }

        val sanitizedId = sanitizeSessionId(rawSessionId)
        val sessionDir = resolveSessionDir(sanitizedId) ?: run {
            _state.update { it.copy(isRecording = false, statusMessage = "Invalid session path") }
            return false
        }
        if (!sessionDir.exists() && !sessionDir.mkdirs()) {
            _state.update { it.copy(isRecording = false, statusMessage = "Unable to create lecture directory") }
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            _state.update { it.copy(isRecording = false, statusMessage = "AudioRecord unsupported") }
            return false
        }

        val chunkBytes = (sampleRateHz * CHUNK_DURATION_MS / 1000) * BYTES_PER_SAMPLE
        val bufferSize = maxOf(minBuf * 2, chunkBytes * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (_: SecurityException) {
            _state.update { it.copy(isRecording = false, statusMessage = "Microphone permission denied") }
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            _state.update { it.copy(isRecording = false, statusMessage = "Microphone initialization failed") }
            return false
        }

        attachAudioEffects(record.audioSessionId)
        if (sessionLinkSeal == null) {
            val ephemeralKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
            sessionLinkSeal = LinkSeal(
                masterKey = ephemeralKey,
                role = LinkRole.INITIATOR,
                sessionSalt = sanitizedId.toByteArray(Charsets.UTF_8),
                preferredCipher = LinkCipherSuite.AES_256_GCM
            )
        }

        audioRecord = record
        activeSessionId = sanitizedId
        liveChunkCallback = onLiveChunk
        boostDb = initialBoostDb.coerceIn(MIN_BOOST_DB, MAX_BOOST_DB)
        sequenceCounter.set(nextAvailableSequence(sessionDir))
        pausedByPrivacyGuard = BankingAppPauseGuard.isPaused.value
        pausedByAudioFocus = false
        isCapturing.set(true)

        BankingAppPauseGuard.addProjectionPauseListener(BANKING_GUARD_LISTENER_ID) { paused ->
            pausedByPrivacyGuard = paused
            syncPauseState()
        }
        audioFocusCoordinator.requestFocus(
            BridgeAudioFocusCoordinator.FocusClient.LECTURE_CAPTURE,
            focusCallbacks
        )

        if (!pausedByPrivacyGuard && !pausedByAudioFocus) {
            runCatching { record.startRecording() }
        }

        updatePersistentNotification(
            title = "Lecture Capture Active",
            body = "Recording $sanitizedId (+${boostDb.roundToInt()} dB, no local monitor)"
        )
        _state.value = LectureCaptureUiState(
            isRecording = true,
            sessionId = sanitizedId,
            boostDb = boostDb,
            chunkCount = sequenceCounter.get(),
            pausedByPrivacyGuard = pausedByPrivacyGuard,
            pausedByAudioFocus = pausedByAudioFocus,
            statusMessage = if (pausedByPrivacyGuard) "Paused (Privacy Guard)" else "Recording"
        )

        captureJob = scope.launch {
            runCaptureLoop(record, sessionDir, sanitizedId, chunkBytes)
        }
        return true
    }

    fun stopCapture() {
        if (!isCapturing.getAndSet(false)) return
        captureJob?.cancel()
        captureJob = null
        liveChunkCallback = null

        BankingAppPauseGuard.removeProjectionPauseListener(BANKING_GUARD_LISTENER_ID)
        audioFocusCoordinator.abandonFocus(BridgeAudioFocusCoordinator.FocusClient.LECTURE_CAPTURE)

        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        }
        audioRecord = null
        cancelPersistentNotification()

        _state.update {
            it.copy(
                isRecording = false,
                pausedByPrivacyGuard = false,
                pausedByAudioFocus = false,
                statusMessage = "Stopped"
            )
        }
    }

    /**
     * Serves persisted encrypted chunks for [request], strictly bounding `fromSeq..toSeq`
     * to [MAX_BACKFILL_RANGE] chunks and validating against path traversal.
     */
    fun serveBackfill(
        request: LectureBackfillRequest,
        onChunk: (LectureChunkPacket) -> Unit
    ): Int {
        if (request.fromSeq < 0L || request.toSeq < request.fromSeq) return 0
        val sanitizedId = sanitizeSessionId(request.sessionId)
        val sessionDir = resolveSessionDir(sanitizedId) ?: return 0
        if (!sessionDir.isDirectory) return 0

        val boundedEnd = minOf(request.toSeq, request.fromSeq + MAX_BACKFILL_RANGE - 1L)
        var served = 0
        for (seq in request.fromSeq..boundedEnd) {
            val chunkFile = resolveChunkFile(sessionDir, seq) ?: continue
            if (!chunkFile.isFile) continue
            val sealedBytes = runCatching { chunkFile.readBytes() }.getOrNull() ?: continue
            onChunk(
                LectureChunkPacket(
                    sessionId = sanitizedId,
                    seq = seq,
                    timestampMs = chunkFile.lastModified(),
                    sampleRateHz = sampleRateHz,
                    channels = 1,
                    sealedPayload = sealedBytes
                )
            )
            served++
        }
        return served
    }

    fun release() {
        stopCapture()
        scope.cancel()
    }

    private suspend fun runCaptureLoop(
        record: AudioRecord,
        sessionDir: File,
        sessionId: String,
        chunkBytes: Int
    ) {
        val pcmBuffer = ByteArray(chunkBytes)
        while (scope.isActive && isCapturing.get()) {
            if (pausedByPrivacyGuard || pausedByAudioFocus) {
                kotlinx.coroutines.delay(50L)
                continue
            }
            val bytesRead = readFullChunk(record, pcmBuffer)
            if (bytesRead <= 0) {
                kotlinx.coroutines.delay(15L)
                continue
            }
            val payload = if (bytesRead == pcmBuffer.size) pcmBuffer.copyOf() else pcmBuffer.copyOf(bytesRead)
            applyGainBoostPcm16(payload, boostDb)

            val seq = sequenceCounter.getAndIncrement()
            val seal = sessionLinkSeal ?: continue
            val aad = buildChunkAad(sessionId, seq)
            val sealed = runCatching { seal.seal(payload, aad) }.getOrNull() ?: continue

            resolveChunkFile(sessionDir, seq)?.let { chunkFile ->
                runCatching { chunkFile.writeBytes(sealed) }
            }

            val packet = LectureChunkPacket(
                sessionId = sessionId,
                seq = seq,
                timestampMs = System.currentTimeMillis(),
                sampleRateHz = sampleRateHz,
                channels = 1,
                sealedPayload = sealed
            )
            _liveChunks.tryEmit(packet)
            liveChunkCallback?.invoke(packet)

            _state.update { it.copy(chunkCount = seq + 1L) }
        }
    }

    private fun readFullChunk(record: AudioRecord, out: ByteArray): Int {
        var offset = 0
        while (offset < out.size && isCapturing.get() && !pausedByPrivacyGuard && !pausedByAudioFocus) {
            val read = record.read(out, offset, out.size - offset)
            if (read <= 0) break
            offset += read
        }
        return offset
    }

    private fun applyGainBoostPcm16(pcmBytes: ByteArray, db: Float) {
        if (db <= 0.01f) return
        val linearGain = 10.0.pow((db.coerceIn(MIN_BOOST_DB, MAX_BOOST_DB) / 20.0)).toFloat()
        val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val samples = pcmBytes.size / BYTES_PER_SAMPLE
        for (i in 0 until samples) {
            val sample = buf.getShort(i * 2).toInt()
            val boosted = (sample * linearGain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(i * 2, boosted.toShort())
        }
    }

    private fun syncPauseState() {
        val paused = pausedByPrivacyGuard || pausedByAudioFocus
        val rec = audioRecord
        if (rec != null && isCapturing.get()) {
            runCatching {
                if (paused && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                } else if (!paused && rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    rec.startRecording()
                }
            }
        }
        val status = when {
            pausedByPrivacyGuard -> "Paused (Privacy Guard)"
            pausedByAudioFocus -> "Paused (Audio Focus)"
            isCapturing.get() -> "Recording"
            else -> "Idle"
        }
        if (isCapturing.get()) {
            updatePersistentNotification(
                title = if (paused) "Lecture Capture Paused" else "Lecture Capture Active",
                body = "$status · $activeSessionId"
            )
        }
        _state.update {
            it.copy(
                pausedByPrivacyGuard = pausedByPrivacyGuard,
                pausedByAudioFocus = pausedByAudioFocus,
                statusMessage = status
            )
        }
    }

    private fun attachAudioEffects(audioSessionId: Int) {
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }
        }
    }

    private fun resolveSessionDir(sanitizedSessionId: String): File? {
        if (!lecturesRootDir.exists()) lecturesRootDir.mkdirs()
        val rootCanonical = runCatching { lecturesRootDir.canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(rootCanonical, sanitizedSessionId).canonicalFile }.getOrNull() ?: return null
        val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (candidate.path.startsWith(rootPrefix)) candidate else null
    }

    private fun resolveChunkFile(sessionDir: File, seq: Long): File? {
        if (seq < 0L) return null
        val fileName = String.format(Locale.US, "chunk_%06d.enc", seq)
        val sessionCanonical = runCatching { sessionDir.canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(sessionCanonical, fileName).canonicalFile }.getOrNull() ?: return null
        val dirPrefix = sessionCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        return if (candidate.path.startsWith(dirPrefix)) candidate else null
    }

    private fun nextAvailableSequence(sessionDir: File): Long {
        val existing = sessionDir.listFiles { file ->
            file.isFile && file.name.startsWith("chunk_") && file.name.endsWith(".enc")
        } ?: return 0L
        var maxSeq = -1L
        for (file in existing) {
            val num = file.name.removePrefix("chunk_").removeSuffix(".enc").toLongOrNull()
            if (num != null && num > maxSeq) {
                maxSeq = num
            }
        }
        return maxSeq + 1L
    }

    private fun buildChunkAad(sessionId: String, seq: Long): ByteArray {
        val idBytes = sessionId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(idBytes.size + 8)
            .order(ByteOrder.BIG_ENDIAN)
            .put(idBytes)
            .putLong(seq)
            .array()
    }

    private fun updatePersistentNotification(title: String, body: String) {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Lecture Capture",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent indicator while secondary phone records lecture audio"
            }
            nm.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(appContext))
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun cancelPersistentNotification() {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(NOTIFICATION_ID)
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        const val CHUNK_DURATION_MS = 200
        const val BYTES_PER_SAMPLE = 2
        const val MIN_BOOST_DB = 0f
        const val MAX_BOOST_DB = 12f
        const val MAX_BACKFILL_RANGE = 500L
        private const val MAX_SESSION_ID_LENGTH = 64
        private const val CHANNEL_ID = "bridge_lecture_capture"
        private const val NOTIFICATION_ID = 4721
        private const val BANKING_GUARD_LISTENER_ID = "lecture_capture_manager"

        /**
         * Sanitizes a lecture [rawSessionId] against path traversal (`..`, `/`, `\`, NUL)
         * by restricting to `[A-Za-z0-9_-]` and bounding length.
         */
        fun sanitizeSessionId(rawSessionId: String): String {
            val cleaned = rawSessionId
                .replace("..", "_")
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(MAX_SESSION_ID_LENGTH)
            return if (cleaned.isBlank()) "lecture_default" else cleaned
        }
    }
}
