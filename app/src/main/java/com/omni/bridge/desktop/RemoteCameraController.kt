package com.omni.bridge.desktop

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

enum class RemoteCameraTrustTier {
    OWNER_TRUSTED,
    TRUSTED_PEER,
    GUEST,
    UNTRUSTED
}

data class RemoteCameraCommand(
    val action: String,
    val trustTier: RemoteCameraTrustTier = RemoteCameraTrustTier.UNTRUSTED,
    val useFrontCamera: Boolean? = null,
    val flashEnabled: Boolean? = null,
    val zoomRatio: Float? = null,
    val focusX: Float? = null,
    val focusY: Float? = null,
    val jpegQuality: Int = 72
)

data class RemoteCameraUiState(
    val isActive: Boolean = false,
    val useFrontCamera: Boolean = false,
    val flashEnabled: Boolean = false,
    val flashAvailable: Boolean = false,
    val zoomRatio: Float = 1.0f,
    val minZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 1.0f,
    val previewSize: Size? = null,
    val photoSize: Size? = null,
    val statusMessage: String = "Off (0% battery)"
)

/**
 * On-demand Camera2 Remote Camera Controller.
 *
 * - Idle state keeps Camera2 completely closed (`0%` battery).
 * - Only accepts [RemoteCameraCommand]s from [RemoteCameraTrustTier.OWNER_TRUSTED].
 * - Queries `SCALER_STREAM_CONFIGURATION_MAP` for closest `<= 1280x720` YUV_420_888
 *   and `<= 4000x3000` JPEG sizes.
 * - Throttles preview JPEG frames to `~12 fps` (`>= 80ms` via [AtomicLong]).
 * - Supports Switch Lens, Flash, Zoom, Tap-to-Focus, and Still Photo Capture.
 * - Releases all Camera2 resources on `CAMERA_STOP`, `onDisconnected`, and `onError`.
 */
class RemoteCameraController(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val lastPreviewFrameMs = AtomicLong(0L)
    private val cameraLock = Any()

    private val _state = MutableStateFlow(RemoteCameraUiState())
    val state: StateFlow<RemoteCameraUiState> = _state.asStateFlow()

    private val _previewFrames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val previewFrames: SharedFlow<ByteArray> = _previewFrames.asSharedFlow()

    private val _capturedPhotos = MutableSharedFlow<ByteArray>(extraBufferCapacity = 2)
    val capturedPhotos: SharedFlow<ByteArray> = _capturedPhotos.asSharedFlow()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeCameraId: String? = null

    @Volatile
    private var previewJpegQuality: Int = DEFAULT_PREVIEW_JPEG_QUALITY

    @Volatile
    private var onPreviewFrameCallback: ((ByteArray) -> Unit)? = null

    @Volatile
    private var onPhotoCapturedCallback: ((ByteArray) -> Unit)? = null

    fun setCallbacks(
        onPreviewFrame: ((ByteArray) -> Unit)? = null,
        onPhotoCaptured: ((ByteArray) -> Unit)? = null
    ) {
        onPreviewFrameCallback = onPreviewFrame
        onPhotoCapturedCallback = onPhotoCaptured
    }

    /**
     * Dispatches a [RemoteCameraCommand]. Commands from non-`OWNER_TRUSTED` peers are rejected.
     */
    fun handleCommand(command: RemoteCameraCommand): Boolean {
        if (command.trustTier != RemoteCameraTrustTier.OWNER_TRUSTED) {
            return false
        }
        return when (command.action.uppercase()) {
            ACTION_CAMERA_START -> {
                previewJpegQuality = command.jpegQuality.coerceIn(10, 100)
                startCamera(useFrontCamera = command.useFrontCamera ?: _state.value.useFrontCamera)
            }
            ACTION_CAMERA_STOP -> {
                stopCamera()
                true
            }
            ACTION_SWITCH_LENS -> switchLens()
            ACTION_SET_FLASH -> setFlash(command.flashEnabled ?: !_state.value.flashEnabled)
            ACTION_SET_ZOOM -> setZoom(command.zoomRatio ?: 1.0f)
            ACTION_TAP_TO_FOCUS -> tapToFocus(command.focusX ?: 0.5f, command.focusY ?: 0.5f)
            ACTION_CAPTURE_PHOTO -> capturePhoto()
            else -> false
        }
    }

    fun startCamera(useFrontCamera: Boolean = _state.value.useFrontCamera): Boolean {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _state.update { it.copy(isActive = false, statusMessage = "Camera permission required") }
            return false
        }

        val cameraManager: CameraManager = appContext.getSystemService(CameraManager::class.java)
            ?: run {
                _state.update { it.copy(isActive = false, statusMessage = "CameraManager unavailable") }
                return false
            }

        synchronized(cameraLock) {
            releaseCameraResourcesLocked(resetStatus = false)

            val selected = selectCamera(cameraManager, useFrontCamera) ?: run {
                _state.update { it.copy(isActive = false, statusMessage = "No matching camera found") }
                return false
            }

            val (cameraId, characteristics) = selected
            val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: run {
                    _state.update { it.copy(isActive = false, statusMessage = "Stream map unavailable") }
                    return false
                }

            val yuvSize = selectClosestSize(
                streamMap.getOutputSizes(ImageFormat.YUV_420_888),
                maxWidth = MAX_PREVIEW_WIDTH,
                maxHeight = MAX_PREVIEW_HEIGHT
            ) ?: Size(640, 480)

            val jpegSize = selectClosestSize(
                streamMap.getOutputSizes(ImageFormat.JPEG),
                maxWidth = MAX_PHOTO_WIDTH,
                maxHeight = MAX_PHOTO_HEIGHT
            ) ?: Size(1280, 720)

            val (minZoom, maxZoom) = resolveZoomBounds(characteristics)
            val flashAvailable = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            val thread = HandlerThread("Bridge-RemoteCamera2").apply { start() }
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler
            activeCharacteristics = characteristics
            activeCameraId = cameraId
            lastPreviewFrameMs.set(0L)

            val yReader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        val prev = lastPreviewFrameMs.get()
                        if (now - prev >= PREVIEW_THROTTLE_MS && lastPreviewFrameMs.compareAndSet(prev, now)) {
                            val jpeg = yuvToCompressedJpeg(image, previewJpegQuality)
                            if (jpeg.isNotEmpty()) {
                                _previewFrames.tryEmit(jpeg)
                                onPreviewFrameCallback?.invoke(jpeg)
                            }
                        }
                    } catch (_: Throwable) {
                        // Drop malformed transient frame
                    } finally {
                        image.close()
                    }
                }, handler)
            }

            val jReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        _capturedPhotos.tryEmit(bytes)
                        onPhotoCapturedCallback?.invoke(bytes)
                    } catch (_: Throwable) {
                        // Drop transient capture error
                    } finally {
                        image.close()
                    }
                }, handler)
            }

            yuvReader = yReader
            jpegReader = jReader

            _state.update {
                it.copy(
                    isActive = false,
                    useFrontCamera = useFrontCamera,
                    flashEnabled = false,
                    flashAvailable = flashAvailable,
                    zoomRatio = minZoom,
                    minZoomRatio = minZoom,
                    maxZoomRatio = maxZoom,
                    previewSize = yuvSize,
                    photoSize = jpegSize,
                    statusMessage = "Opening Camera2..."
                )
            }

            try {
                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(cameraLock) {
                            if (cameraThread == null) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            createPreviewSessionLocked(camera, yReader, jReader, handler)
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        synchronized(cameraLock) {
                            releaseCameraResourcesLocked(resetStatus = true, status = "Camera disconnected")
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        synchronized(cameraLock) {
                            releaseCameraResourcesLocked(resetStatus = true, status = "Camera error ($error)")
                        }
                    }
                }, handler)
                return true
            } catch (_: SecurityException) {
                releaseCameraResourcesLocked(resetStatus = true, status = "Camera permission denied")
                return false
            } catch (t: Throwable) {
                releaseCameraResourcesLocked(resetStatus = true, status = "Camera open failed: ${t.message ?: "error"}")
                return false
            }
        }
    }

    fun stopCamera() {
        synchronized(cameraLock) {
            releaseCameraResourcesLocked(resetStatus = true, status = "Off (0% battery)")
        }
    }

    fun switchLens(): Boolean {
        val nextFront = !_state.value.useFrontCamera
        return if (_state.value.isActive || cameraDevice != null) {
            startCamera(useFrontCamera = nextFront)
        } else {
            _state.update { it.copy(useFrontCamera = nextFront) }
            true
        }
    }

    fun setFlash(enabled: Boolean): Boolean {
        synchronized(cameraLock) {
            val session = captureSession ?: return false
            val device = cameraDevice ?: return false
            val characteristics = activeCharacteristics ?: return false
            val available = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val actualEnabled = enabled && available
            _state.update { it.copy(flashEnabled = actualEnabled) }
            return applyRepeatingPreviewLocked(device, session)
        }
    }

    fun setZoom(requestedZoom: Float): Boolean {
        synchronized(cameraLock) {
            val session = captureSession ?: return false
            val device = cameraDevice ?: return false
            val cur = _state.value
            val clamped = requestedZoom.coerceIn(cur.minZoomRatio, cur.maxZoomRatio)
            _state.update { it.copy(zoomRatio = clamped) }
            return applyRepeatingPreviewLocked(device, session)
        }
    }

    fun tapToFocus(normX: Float, normY: Float): Boolean {
        synchronized(cameraLock) {
            val session = captureSession ?: return false
            val device = cameraDevice ?: return false
            val characteristics = activeCharacteristics ?: return false
            val ySurface = yuvReader?.surface ?: return false
            val handler = cameraHandler ?: return false
            val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return false

            val clampedX = normX.coerceIn(0f, 1f)
            val clampedY = normY.coerceIn(0f, 1f)
            val centerX = (activeArray.left + clampedX * activeArray.width()).roundToInt()
            val centerY = (activeArray.top + clampedY * activeArray.height()).roundToInt()
            val halfW = (activeArray.width() * 0.1f).roundToInt().coerceAtLeast(16)
            val halfH = (activeArray.height() * 0.1f).roundToInt().coerceAtLeast(16)
            val focusRect = Rect(
                (centerX - halfW).coerceIn(activeArray.left, activeArray.right - 1),
                (centerY - halfH).coerceIn(activeArray.top, activeArray.bottom - 1),
                (centerX + halfW).coerceIn(activeArray.left + 1, activeArray.right),
                (centerY + halfH).coerceIn(activeArray.top + 1, activeArray.bottom)
            )
            val meteringRect = MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1)

            return runCatching {
                val triggerBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(ySurface)
                    applyCommonControls(this, characteristics)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                    set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                }
                session.capture(triggerBuilder.build(), null, handler)
                applyRepeatingPreviewLocked(device, session)
            }.getOrDefault(false)
        }
    }

    fun capturePhoto(): Boolean {
        synchronized(cameraLock) {
            val session = captureSession ?: return false
            val device = cameraDevice ?: return false
            val characteristics = activeCharacteristics ?: return false
            val jSurface = jpegReader?.surface ?: return false
            val handler = cameraHandler ?: return false

            return runCatching {
                val captureBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jSurface)
                    applyCommonControls(this, characteristics)
                    set(CaptureRequest.JPEG_QUALITY, 90.toByte())
                    val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                    set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                    if (_state.value.flashEnabled) {
                        set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    }
                }
                session.capture(captureBuilder.build(), null, handler)
                true
            }.getOrDefault(false)
        }
    }

    fun release() {
        stopCamera()
    }

    /**
     * Converts a `YUV_420_888` [Image] into compressed JPEG bytes, handling arbitrary plane strides.
     */
    fun yuvToCompressedJpeg(image: Image, quality: Int = DEFAULT_PREVIEW_JPEG_QUALITY): ByteArray {
        val nv21 = yuv420ToNv21(image)
        val out = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), quality.coerceIn(10, 100), out)
        return out.toByteArray()
    }

    private fun createPreviewSessionLocked(
        device: CameraDevice,
        yReader: ImageReader,
        jReader: ImageReader,
        handler: Handler
    ) {
        val surfaces = listOf(yReader.surface, jReader.surface)
        runCatching {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    synchronized(cameraLock) {
                        if (cameraDevice !== device) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        if (applyRepeatingPreviewLocked(device, session)) {
                            _state.update { it.copy(isActive = true, statusMessage = "Streaming (~12 fps)") }
                        } else {
                            releaseCameraResourcesLocked(resetStatus = true, status = "Preview start failed")
                        }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    synchronized(cameraLock) {
                        releaseCameraResourcesLocked(resetStatus = true, status = "Session configure failed")
                    }
                }
            }, handler)
        }.onFailure { err ->
            releaseCameraResourcesLocked(
                resetStatus = true,
                status = "Session error: ${err.message ?: "error"}"
            )
        }
    }

    private fun applyRepeatingPreviewLocked(device: CameraDevice, session: CameraCaptureSession): Boolean {
        val ySurface = yuvReader?.surface ?: return false
        val characteristics = activeCharacteristics ?: return false
        val handler = cameraHandler ?: return false
        return runCatching {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(ySurface)
                applyCommonControls(this, characteristics)
            }
            session.setRepeatingRequest(builder.build(), null, handler)
            true
        }.getOrDefault(false)
    }

    private fun applyCommonControls(
        builder: CaptureRequest.Builder,
        characteristics: CameraCharacteristics
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

        val flashMode = if (_state.value.flashEnabled && _state.value.flashAvailable) {
            CaptureRequest.FLASH_MODE_TORCH
        } else {
            CaptureRequest.FLASH_MODE_OFF
        }
        builder.set(CaptureRequest.FLASH_MODE, flashMode)

        val zoom = _state.value.zoomRatio.coerceIn(_state.value.minZoomRatio, _state.value.maxZoomRatio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        } else if (zoom > 1.0f) {
            val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (activeArray != null) {
                val cropW = (activeArray.width() / zoom).roundToInt().coerceAtLeast(1)
                val cropH = (activeArray.height() / zoom).roundToInt().coerceAtLeast(1)
                val left = activeArray.left + (activeArray.width() - cropW) / 2
                val top = activeArray.top + (activeArray.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }
    }

    private fun releaseCameraResourcesLocked(
        resetStatus: Boolean,
        status: String = "Off (0% battery)"
    ) {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        runCatching { yuvReader?.close() }
        yuvReader = null

        runCatching { jpegReader?.close() }
        jpegReader = null

        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null
        activeCharacteristics = null
        activeCameraId = null
        lastPreviewFrameMs.set(0L)

        if (resetStatus) {
            _state.update {
                it.copy(
                    isActive = false,
                    flashEnabled = false,
                    statusMessage = status
                )
            }
        }
    }

    private fun selectCamera(
        manager: CameraManager,
        useFrontCamera: Boolean
    ): Pair<String, CameraCharacteristics>? {
        val desiredFacing = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = runCatching { manager.cameraIdList }.getOrNull().orEmpty()
        var fallback: Pair<String, CameraCharacteristics>? = null
        for (id in ids) {
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            if (fallback == null) fallback = id to chars
            if (chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing) {
                return id to chars
            }
        }
        return fallback
    }

    private fun resolveZoomBounds(characteristics: CameraCharacteristics): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                return range.lower.coerceAtLeast(1.0f) to range.upper.coerceAtLeast(range.lower)
            }
        }
        val maxDigital = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        return 1.0f to maxDigital.coerceAtLeast(1.0f)
    }

    private fun selectClosestSize(sizes: Array<Size>?, maxWidth: Int, maxHeight: Int): Size? {
        if (sizes.isNullOrEmpty()) return null
        val fitting = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
        return if (fitting.isNotEmpty()) {
            fitting.maxByOrNull { it.width.toLong() * it.height.toLong() }
        } else {
            sizes.minByOrNull { it.width.toLong() * it.height.toLong() }
        }
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            if (yPixelStride == 1) {
                yBuffer.position(rowStart)
                yBuffer.get(nv21, pos, width)
                pos += width
            } else {
                for (col in 0 until width) {
                    nv21[pos++] = yBuffer.get(rowStart + col * yPixelStride)
                }
            }
        }

        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uvHeight = height / 2
        val uvWidth = width / 2
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        for (row in 0 until uvHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until uvWidth) {
                nv21[pos++] = vBuffer.get(vRowStart + col * vPixelStride)
                nv21[pos++] = uBuffer.get(uRowStart + col * uPixelStride)
            }
        }
        return nv21
    }

    companion object {
        const val ACTION_CAMERA_START = "CAMERA_START"
        const val ACTION_CAMERA_STOP = "CAMERA_STOP"
        const val ACTION_SWITCH_LENS = "SWITCH_LENS"
        const val ACTION_SET_FLASH = "SET_FLASH"
        const val ACTION_SET_ZOOM = "SET_ZOOM"
        const val ACTION_TAP_TO_FOCUS = "TAP_TO_FOCUS"
        const val ACTION_CAPTURE_PHOTO = "CAPTURE_PHOTO"

        private const val MAX_PREVIEW_WIDTH = 1280
        private const val MAX_PREVIEW_HEIGHT = 720
        private const val MAX_PHOTO_WIDTH = 4000
        private const val MAX_PHOTO_HEIGHT = 3000
        private const val PREVIEW_THROTTLE_MS = 80L
        private const val DEFAULT_PREVIEW_JPEG_QUALITY = 72
    }
}
