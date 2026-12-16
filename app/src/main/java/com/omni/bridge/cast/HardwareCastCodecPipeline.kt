package com.omni.bridge.cast

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy hardware H.264 (video/avc) encoder and decoder pipeline with
 * VirtualDisplay management for both:
 * 1. Standard Screen Cast (via MediaProjection)
 * 2. USB 2.0 DisplayPort-Alt-Mode Workaround / Wireless Desktop Mode
 *    (via DisplayManager.createVirtualDisplay("DesktopScreenCast", ...) + Secondary Home / Vendor Desktop launcher).
 */
class HardwareVideoEncoder(
    private val width: Int = 1920,
    private val height: Int = 1080,
    private val fps: Int = 60,
    private val bitrateBps: Int = 6_000_000,
    private val onSpsPpsConfig: ((ByteArray) -> Unit)? = null,
    private val onProjectionRevoked: (() -> Unit)? = null,
    private val onEncodedNalFrame: (frameBytes: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit
) {
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    @Volatile
    private var cachedSpsPps: ByteArray = ByteArray(0)

    fun getCachedSpsPps(): ByteArray = cachedSpsPps.copyOf()

    private fun registerProjectionCallback(projection: MediaProjection) {
        unregisterProjectionCallback()
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
                onProjectionRevoked?.invoke()
            }
        }
        val mainHandler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
        projection.registerCallback(cb, mainHandler)
        activeProjection = projection
        projectionCallback = cb
    }

    private fun unregisterProjectionCallback() {
        val proj = activeProjection
        val cb = projectionCallback
        activeProjection = null
        projectionCallback = null
        if (proj != null && cb != null) {
            runCatching { proj.unregisterCallback(cb) }
        }
    }

    fun startWithMediaProjection(projection: MediaProjection, dpi: Int = 240): Boolean {
        return try {
            // Android 14+ (API 34+) requires registerCallback() prior to createVirtualDisplay()
            registerProjectionCallback(projection)
            val surface = configureEncoderSurface()
            virtualDisplay = projection.createVirtualDisplay(
                "BridgeScreenCast",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
            startDrainLoop()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start MediaProjection hardware encoder", t)
            stop()
            false
        }
    }

    /**
     * Creates a standalone public/presentation VirtualDisplay for Wireless Desktop / PC Mode
     * and launches the best available desktop/home activity onto that display ID.
     */
    fun startWirelessDesktopDisplay(
        context: Context,
        config: VirtualDesktopConfig,
        mediaProjection: MediaProjection? = null
    ): Pair<Boolean, String?> {
        return try {
            val surface = configureEncoderSurface()
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

            virtualDisplay = try {
                if (mediaProjection != null) {
                    registerProjectionCallback(mediaProjection)
                    mediaProjection.createVirtualDisplay(
                        "DesktopScreenCast",
                        config.width,
                        config.height,
                        config.dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface,
                        null,
                        null
                    )
                } else {
                    displayManager.createVirtualDisplay(
                        "DesktopScreenCast",
                        config.width,
                        config.height,
                        config.dpi,
                        surface,
                        flags
                    )
                }
            } catch (_: SecurityException) {
                displayManager.createVirtualDisplay(
                    "DesktopScreenCast",
                    config.width,
                    config.height,
                    config.dpi,
                    surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                )
            }

            startDrainLoop()
            val displayId = virtualDisplay?.display?.displayId
            val launchedPkg = if (displayId != null && displayId != 0) {
                launchDesktopEnvironmentOnDisplay(context, displayId, config.preferVendorDesktopLauncher)
            } else {
                null
            }
            true to launchedPkg
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Wireless Desktop virtual display", t)
            stop()
            false to null
        }
    }

    private fun configureEncoderSurface(): Surface {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        val mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = mediaCodec.createInputSurface()
        mediaCodec.start()
        codec = mediaCodec
        inputSurface = surface
        return surface
    }

    private fun startDrainLoop() {
        if (!running.compareAndSet(false, true)) return
        drainThread = Thread({
            val bufferInfo = MediaCodec.BufferInfo()
            while (running.get()) {
                val activeCodec = codec ?: break
                try {
                    val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    if (outIndex >= 0) {
                        val encodedBuffer: ByteBuffer? = activeCodec.getOutputBuffer(outIndex)
                        if (encodedBuffer != null && bufferInfo.size > 0) {
                            encodedBuffer.position(bufferInfo.offset)
                            encodedBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            encodedBuffer.get(chunk)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                cachedSpsPps = chunk
                                onSpsPpsConfig?.invoke(chunk)
                            } else {
                                val outPayload = if (isKeyFrame && cachedSpsPps.isNotEmpty()) {
                                    ByteArray(cachedSpsPps.size + chunk.size).also { merged ->
                                        System.arraycopy(cachedSpsPps, 0, merged, 0, cachedSpsPps.size)
                                        System.arraycopy(chunk, 0, merged, cachedSpsPps.size, chunk.size)
                                    }
                                } else {
                                    chunk
                                }
                                onEncodedNalFrame(outPayload, bufferInfo.presentationTimeUs, isKeyFrame)
                            }
                        }
                        activeCodec.releaseOutputBuffer(outIndex, false)
                    }
                } catch (_: IllegalStateException) {
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "Encoder drain warning: ${t.message}")
                }
            }
        }, "Bridge-H264-Encoder").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Initializes the hardware H.264 encoder without a VirtualDisplay and returns its
     * input [Surface] so [CameraCastSurfaceCapturer] can feed Camera2 frames directly.
     */
    fun startForCameraSurface(): Surface? {
        return try {
            val surface = configureEncoderSurface()
            startDrainLoop()
            surface
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Camera2 hardware encoder surface", t)
            stop()
            null
        }
    }

    /**
     * Dynamically adjusts encoder bitrate at runtime via [MediaCodec.PARAMETER_KEY_VIDEO_BITRATE].
     */
    fun updateBitrate(newBitrateBps: Int) {
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrateBps.coerceIn(1_000_000, 16_000_000))
            }
            codec?.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    fun requestImmediateKeyFrame() {
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec?.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        running.set(false)
        try {
            drainThread?.join(350L)
        } catch (_: InterruptedException) {
        }
        drainThread = null
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        unregisterProjectionCallback()
    }

    companion object {
        private const val TAG = "HardwareVideoEncoder"

        private val VENDOR_DESKTOP_COMPONENTS = listOf(
            "com.zui.desktop" to "com.zui.desktop.LauncherActivity",
            "com.lenovo.ideadesktop" to "com.lenovo.ideadesktop.MainActivity",
            "com.motorola.mobiledesktop" to "com.motorola.mobiledesktop.DesktopActivity",
            "com.sec.android.app.desktoplauncher" to "com.android.launcher3.Launcher"
        )

        fun launchDesktopEnvironmentOnDisplay(
            context: Context,
            displayId: Int,
            preferVendorLauncher: Boolean
        ): String? {
            val pm = context.packageManager
            val options = ActivityOptions.makeBasic().apply {
                launchDisplayId = displayId
            }

            if (preferVendorLauncher) {
                for ((pkg, cls) in VENDOR_DESKTOP_COMPONENTS) {
                    try {
                        val intent = Intent().apply {
                            component = ComponentName(pkg, cls)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                        }
                        if (intent.resolveActivity(pm) != null) {
                            context.startActivity(intent, options.toBundle())
                            return pkg
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val secondaryHome = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_SECONDARY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    }
                    val resolved = secondaryHome.resolveActivity(pm)
                    if (resolved != null) {
                        context.startActivity(secondaryHome, options.toBundle())
                        return resolved.packageName
                    }
                } catch (_: Throwable) {
                }
            }
            return null
        }
    }
}

/**
 * Annex-B H.264 NAL unit parser that records `(startCodeStart, payloadStart)` pairs
 * so 3-byte (`00 00 01`) and 4-byte (`00 00 00 01`) start codes are sliced cleanly
 * without trailing `0x00` bytes, and prepends `00 00 00 01` to `csd-0` (SPS) and `csd-1` (PPS).
 */
object H264NalHelper {
    private val ANNEX_B_4BYTE_START = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    fun extractSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        if (annexB.size < 4) return null to null
        val nalOffsets = ArrayList<Pair<Int, Int>>(4)
        var i = 0
        while (i < annexB.size) {
            if (i + 3 < annexB.size &&
                annexB[i] == 0.toByte() &&
                annexB[i + 1] == 0.toByte() &&
                annexB[i + 2] == 0.toByte() &&
                annexB[i + 3] == 1.toByte()
            ) {
                nalOffsets.add(i to (i + 4))
                i += 4
            } else if (i + 2 < annexB.size &&
                annexB[i] == 0.toByte() &&
                annexB[i + 1] == 0.toByte() &&
                annexB[i + 2] == 1.toByte()
            ) {
                nalOffsets.add(i to (i + 3))
                i += 3
            } else {
                i++
            }
        }
        if (nalOffsets.isEmpty()) return null to null

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in nalOffsets.indices) {
            val payloadStart = nalOffsets[idx].second
            val payloadEnd = if (idx + 1 < nalOffsets.size) nalOffsets[idx + 1].first else annexB.size
            val payloadLen = payloadEnd - payloadStart
            if (payloadLen <= 0) continue
            val nalType = annexB[payloadStart].toInt() and 0x1F
            if (nalType == 7 && sps == null) {
                sps = ByteArray(ANNEX_B_4BYTE_START.size + payloadLen).apply {
                    System.arraycopy(ANNEX_B_4BYTE_START, 0, this, 0, ANNEX_B_4BYTE_START.size)
                    System.arraycopy(annexB, payloadStart, this, ANNEX_B_4BYTE_START.size, payloadLen)
                }
            } else if (nalType == 8 && pps == null) {
                pps = ByteArray(ANNEX_B_4BYTE_START.size + payloadLen).apply {
                    System.arraycopy(ANNEX_B_4BYTE_START, 0, this, 0, ANNEX_B_4BYTE_START.size)
                    System.arraycopy(annexB, payloadStart, this, ANNEX_B_4BYTE_START.size, payloadLen)
                }
            }
            if (sps != null && pps != null) break
        }
        return sps to pps
    }
}

/**
 * Low-latency hardware H.264 (video/avc) decoder rendering directly to a Receiver Surface.
 * Defers `MediaCodec.configure()` until `(outputSurface != null && sps != null && pps != null)`
 * and uses `decoder.setOutputSurface(surface)` on surface changes to avoid codec teardown.
 */
class HardwareVideoDecoder(
    private val width: Int = 1920,
    private val height: Int = 1080
) {
    private var decoder: MediaCodec? = null
    private var outputSurface: Surface? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private val running = AtomicBoolean(false)
    private val lock = Any()

    fun start(outputSurface: Surface): Boolean {
        synchronized(lock) {
            val existingDecoder = decoder
            if (existingDecoder != null && running.get()) {
                if (this.outputSurface === outputSurface) {
                    return true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val switched = runCatching {
                        existingDecoder.setOutputSurface(outputSurface)
                        this.outputSurface = outputSurface
                    }.isSuccess
                    if (switched) return true
                }
                releaseCodecOnlyLocked()
            }
            this.outputSurface = outputSurface
            maybeConfigureAndStartLocked()
            return true
        }
    }

    private fun maybeConfigureAndStartLocked(): Boolean {
        val surface = outputSurface ?: return false
        val csd0 = sps ?: return false
        val csd1 = pps ?: return false
        if (decoder != null && running.get()) return true
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            val mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mediaCodec.configure(format, surface, null, 0)
            mediaCodec.start()
            decoder = mediaCodec
            running.set(true)
            true
        } catch (t: Throwable) {
            Log.e("HardwareVideoDecoder", "Failed to start H.264 decoder", t)
            releaseCodecOnlyLocked()
            false
        }
    }

    fun feedAccessUnit(
        nalBytes: ByteArray,
        ptsUs: Long = System.nanoTime() / 1_000L,
        isCodecConfig: Boolean = false
    ): Boolean {
        if (nalBytes.isEmpty()) return false
        val (extractedSps, extractedPps) = H264NalHelper.extractSpsPps(nalBytes)
        synchronized(lock) {
            if (extractedSps != null) sps = extractedSps
            if (extractedPps != null) pps = extractedPps
            if (!running.get() || decoder == null) {
                if (!maybeConfigureAndStartLocked()) {
                    return false
                }
                if (isCodecConfig) {
                    return true
                }
            }
        }
        val activeDecoder = decoder ?: return false
        if (!running.get()) return false
        return try {
            val inIdx = activeDecoder.dequeueInputBuffer(8_000L)
            if (inIdx >= 0) {
                val inputBuf = activeDecoder.getInputBuffer(inIdx)
                if (inputBuf != null) {
                    inputBuf.clear()
                    val count = nalBytes.size.coerceAtMost(inputBuf.remaining())
                    inputBuf.put(nalBytes, 0, count)
                    val flags = if (isCodecConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                    activeDecoder.queueInputBuffer(inIdx, 0, count, ptsUs, flags)
                }
            }
            val info = MediaCodec.BufferInfo()
            var outIdx = activeDecoder.dequeueOutputBuffer(info, 0L)
            while (outIdx >= 0) {
                activeDecoder.releaseOutputBuffer(outIdx, true)
                outIdx = activeDecoder.dequeueOutputBuffer(info, 0L)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun releaseCodecOnlyLocked() {
        running.set(false)
        try {
            decoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            decoder?.release()
        } catch (_: Throwable) {
        }
        decoder = null
    }

    fun stop() {
        synchronized(lock) {
            releaseCodecOnlyLocked()
            outputSurface = null
            sps = null
            pps = null
        }
    }
}
