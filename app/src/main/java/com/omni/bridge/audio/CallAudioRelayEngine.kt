package com.omni.bridge.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.omni.bridge.CallAudioRelayMode
import com.omni.bridge.ControlPacket
import com.omni.bridge.telephony.TelecomAudioRouteManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

data class CallAudioRelayStatus(
    val mode: CallAudioRelayMode = CallAudioRelayMode.OFF,
    val isHostRole: Boolean = false,
    val isRunning: Boolean = false,
    val transportLabel: String = "Off",
    val txFrames: Int = 0,
    val rxFrames: Int = 0,
    val lastError: String? = null
)

/**
 * Two-Tier Duplex Remote Call Audio Relay Engine for [com.omni.bridge.AudioRouteTarget.BRIDGE_AUDIO_RELAY]:
 * - **Tier 1 (`BT_HFP_NATIVE`)**: Uses native Bluetooth HFP/SCO or LE Audio headset profile when connected.
 * - **Tier 2 (`DUPLEX_ACOUSTIC_RELAY` / `PRIVILEGED_CAPTURE_RELAY`)**:
 *   Streams 16 kHz mono 4:1 IMA-ADPCM voice frames bidirectionally over UDP `:45460`
 *   (with automatic fallback to control-channel [ControlPacket.CallAudioRelayFramePacket] over BT RFCOMM),
 *   enabling hardware [AcousticEchoCanceler] + [NoiseSuppressor] so a Companion tablet/desktop
 *   can hear and talk on a Host phone's call without requiring root.
 */
class CallAudioRelayEngine(
    private val context: Context,
    private val audioRouteManager: TelecomAudioRouteManager,
    private val onSendControlPacket: (ControlPacket) -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(CallAudioRelayStatus())
    val status: StateFlow<CallAudioRelayStatus> = _status.asStateFlow()

    private var captureJob: Job? = null
    private var udpRxJob: Job? = null
    private var udpSocket: DatagramSocket? = null
    private var audioTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private val seqCounter = AtomicInteger(0)

    @Volatile
    private var currentPeerIp: String? = null

    @Volatile
    private var currentUdpPort: Int = DEFAULT_UDP_PORT

    /**
     * Activates Host-side call audio relay. Automatically picks Tier 1 (BT HFP Native)
     * when available, or upgrades to Privileged Voice Call capture if permitted, or falls back
     * seamlessly to Speakerphone + AEC Duplex Acoustic Relay.
     */
    fun startAsHost(
        peerIp: String?,
        udpPort: Int = DEFAULT_UDP_PORT,
        preferBtHfp: Boolean = true
    ): CallAudioRelayMode {
        stop()
        currentPeerIp = peerIp?.takeIf { it.isNotBlank() }
        currentUdpPort = udpPort

        if (preferBtHfp && audioRouteManager.isBluetoothHfpSinkAvailable()) {
            audioRouteManager.applyRoute(com.omni.bridge.AudioRouteTarget.BLUETOOTH_HEADSET)
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.BT_HFP_NATIVE,
                isHostRole = true,
                isRunning = true,
                transportLabel = "BT HFP Native"
            )
            onSendControlPacket(
                ControlPacket.CallAudioRelayControlPacket(
                    enable = true,
                    role = "HOST_ACTIVE",
                    activeMode = CallAudioRelayMode.BT_HFP_NATIVE,
                    udpPort = udpPort
                )
            )
            return CallAudioRelayMode.BT_HFP_NATIVE
        }

        if (!hasRecordAudioPermission()) {
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.OFF,
                isHostRole = true,
                isRunning = false,
                transportLabel = "Mic permission required",
                lastError = "Grant RECORD_AUDIO on Host to relay call audio"
            )
            return CallAudioRelayMode.OFF
        }

        val hasPrivilegedCapture = ContextCompat.checkSelfPermission(
            context,
            "android.permission.CAPTURE_AUDIO_OUTPUT"
        ) == PackageManager.PERMISSION_GRANTED

        val selectedMode = if (hasPrivilegedCapture) {
            CallAudioRelayMode.PRIVILEGED_CAPTURE_RELAY
        } else {
            audioRouteManager.routeForAcousticRelay()
            CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY
        }

        val started = startDuplexLoops(
            isHost = true,
            mode = selectedMode,
            audioSource = if (hasPrivilegedCapture) {
                MediaRecorder.AudioSource.VOICE_CALL
            } else {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
        )
        if (!started) return CallAudioRelayMode.OFF

        onSendControlPacket(
            ControlPacket.CallAudioRelayControlPacket(
                enable = true,
                role = "HOST_ACTIVE",
                activeMode = selectedMode,
                udpPort = udpPort
            )
        )
        return selectedMode
    }

    /**
     * Activates Companion-side duplex relay (plays incoming Host call audio on this device's
     * speaker/headset and streams this device's mic back to the Host phone).
     */
    fun startAsCompanion(
        hostIp: String?,
        mode: CallAudioRelayMode = CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY,
        udpPort: Int = DEFAULT_UDP_PORT
    ): Boolean {
        stop()
        currentPeerIp = hostIp?.takeIf { it.isNotBlank() }
        currentUdpPort = udpPort

        if (mode == CallAudioRelayMode.BT_HFP_NATIVE) {
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.BT_HFP_NATIVE,
                isHostRole = false,
                isRunning = true,
                transportLabel = "BT HFP Native"
            )
            return true
        }

        if (!hasRecordAudioPermission()) {
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.OFF,
                isHostRole = false,
                isRunning = false,
                transportLabel = "Mic permission required",
                lastError = "Grant RECORD_AUDIO on this device to speak on relayed calls"
            )
            return false
        }

        return startDuplexLoops(
            isHost = false,
            mode = mode,
            audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
    }

    /**
     * Feeds a control-channel ADPCM voice frame received over Bluetooth RFCOMM / TCP fallback.
     */
    fun onInboundControlAudioFrame(packet: ControlPacket.CallAudioRelayFramePacket) {
        if (!_status.value.isRunning) return
        val adpcm = runCatching { Base64.decode(packet.payloadBase64, Base64.NO_WRAP) }.getOrNull() ?: return
        playDecodedAdpcmFrame(adpcm)
    }

    @SuppressLint("MissingPermission")
    private fun startDuplexLoops(
        isHost: Boolean,
        mode: CallAudioRelayMode,
        audioSource: Int
    ): Boolean {
        val minRecBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_PCM_BYTES * 2)

        val minPlayBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_PCM_BYTES * 2)

        val record = runCatching {
            AudioRecord(
                audioSource,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf
            )
        }.getOrNull()

        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.OFF,
                isHostRole = isHost,
                isRunning = false,
                transportLabel = "AudioRecord unavailable",
                lastError = "Could not open call audio capture"
            )
            return false
        }

        // Attach hardware AEC & NoiseSuppressor to prevent acoustic feedback loops
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }
        }

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minPlayBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            record.release()
            track?.release()
            _status.value = CallAudioRelayStatus(
                mode = CallAudioRelayMode.OFF,
                isHostRole = isHost,
                isRunning = false,
                transportLabel = "AudioTrack unavailable",
                lastError = "Could not open call audio playback"
            )
            return false
        }

        audioRecord = record
        audioTrack = track
        runCatching {
            udpSocket = DatagramSocket(currentUdpPort).apply {
                soTimeout = 500
                reuseAddress = true
            }
        }.onFailure {
            Log.w(TAG, "UDP port $currentUdpPort busy, using ephemeral/control fallback: ${it.message}")
            udpSocket = runCatching { DatagramSocket().apply { soTimeout = 500 } }.getOrNull()
        }

        record.startRecording()
        track.play()

        val label = when {
            currentPeerIp != null && mode == CallAudioRelayMode.PRIVILEGED_CAPTURE_RELAY -> "Direct Relay (Wi-Fi)"
            currentPeerIp != null -> "Duplex Relay (Wi-Fi)"
            else -> "Duplex Relay (BT)"
        }
        _status.value = CallAudioRelayStatus(
            mode = mode,
            isHostRole = isHost,
            isRunning = true,
            transportLabel = label
        )

        // Capture & TX loop
        captureJob = scope.launch {
            val pcmBuf = ByteArray(FRAME_PCM_BYTES)
            val peerAddress = currentPeerIp?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
            try {
                while (isActive && _status.value.isRunning) {
                    val read = record.read(pcmBuf, 0, pcmBuf.size)
                    if (read <= 0) continue
                    val slice = if (read == pcmBuf.size) pcmBuf else pcmBuf.copyOf(read)
                    val adpcm = ImaAdpcmCodec.encodePcm16Le(slice)
                    val seq = seqCounter.incrementAndGet()
                    val sock = udpSocket
                    if (sock != null && peerAddress != null) {
                        val wire = packUdpFrame(seq, isHost, adpcm)
                        runCatching {
                            sock.send(DatagramPacket(wire, wire.size, peerAddress, currentUdpPort))
                        }
                    } else {
                        onSendControlPacket(
                            ControlPacket.CallAudioRelayFramePacket(
                                seq = seq,
                                fromHost = isHost,
                                sampleRateHz = SAMPLE_RATE_HZ,
                                payloadBase64 = Base64.encodeToString(adpcm, Base64.NO_WRAP)
                            )
                        )
                    }
                    _status.value = _status.value.copy(txFrames = _status.value.txFrames + 1)
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                Log.w(TAG, "CallAudioRelay TX loop ended: ${t.message}")
            }
        }

        // UDP RX loop
        udpRxJob = scope.launch {
            val rxBuf = ByteArray(2048)
            val packet = DatagramPacket(rxBuf, rxBuf.size)
            try {
                while (isActive && _status.value.isRunning) {
                    val sock = udpSocket ?: break
                    try {
                        sock.receive(packet)
                        if (packet.length > UDP_HEADER_BYTES) {
                            val magic = ((rxBuf[0].toInt() and 0xFF) shl 8) or (rxBuf[1].toInt() and 0xFF)
                            if (magic == UDP_MAGIC) {
                                val adpcm = rxBuf.copyOfRange(UDP_HEADER_BYTES, packet.length)
                                playDecodedAdpcmFrame(adpcm)
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // normal poll
                    }
                }
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                Log.w(TAG, "CallAudioRelay RX loop ended: ${t.message}")
            }
        }

        return true
    }

    private fun playDecodedAdpcmFrame(adpcm: ByteArray) {
        val track = audioTrack ?: return
        val pcm = ImaAdpcmCodec.decodeToPcm16Le(adpcm)
        if (pcm.isEmpty()) return
        runCatching {
            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
            _status.value = _status.value.copy(rxFrames = _status.value.rxFrames + 1)
        }
    }

    fun stop(notifyPeer: Boolean = false) {
        val wasRunning = _status.value.isRunning
        val wasHost = _status.value.isHostRole
        _status.value = CallAudioRelayStatus()
        captureJob?.cancel()
        captureJob = null
        udpRxJob?.cancel()
        udpRxJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
        if (wasHost && wasRunning) {
            audioRouteManager.releaseRouteOverrides()
        }
        if (notifyPeer && wasRunning) {
            onSendControlPacket(
                ControlPacket.CallAudioRelayControlPacket(
                    enable = false,
                    role = if (wasHost) "HOST_STOP" else "COMPANION_STOP",
                    activeMode = CallAudioRelayMode.OFF
                )
            )
        }
    }

    fun shutdown() {
        stop(notifyPeer = false)
        scope.cancel()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "CallAudioRelayEngine"
        const val DEFAULT_UDP_PORT = 45460
        const val SAMPLE_RATE_HZ = 16_000
        // 20 ms frame at 16 kHz mono 16-bit PCM = 320 samples = 640 bytes -> ~164 bytes ADPCM
        const val FRAME_PCM_BYTES = 640
        private const val UDP_MAGIC = 0xB7C4
        private const val UDP_HEADER_BYTES = 7

        fun packUdpFrame(seq: Int, fromHost: Boolean, adpcm: ByteArray): ByteArray {
            val out = ByteArray(UDP_HEADER_BYTES + adpcm.size)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
            bb.putShort(UDP_MAGIC.toShort())
            bb.putInt(seq)
            bb.put(if (fromHost) 1.toByte() else 0.toByte())
            System.arraycopy(adpcm, 0, out, UDP_HEADER_BYTES, adpcm.size)
            return out
        }
    }
}
