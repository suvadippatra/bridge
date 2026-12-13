package com.omni.bridge.desktop

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

data class SmartWebcamCameraUiState(
    val isActive: Boolean = false,
    val useFrontCamera: Boolean = true,
    val faceDetected: Boolean = false,
    val zoom: Float = 1.0f,
    val panX: Float = 0.5f,
    val panY: Float = 0.5f,
    val statusMessage: String = "Off"
)

/**
 * Camera2 + [TextureView] + [android.media.FaceDetector] engine feeding detected faces into
 * [SmartWebcamTracker] and applying smooth zoom + `panX`/`panY` crop via `SCALER_CROP_REGION`.
 */
class SmartWebcamCameraEngine(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val tracker = SmartWebcamTracker()
    private val cameraLock = Any()
    private val analyzerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Bridge-SmartWebcam-Analyzer").apply { isDaemon = true }
    }

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var analysisReader: ImageReader? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var cachedFaceDetector: FaceDetector? = null
    private var cachedDetectorWidth: Int = 0
    private var cachedDetectorHeight: Int = 0

    @Volatile
    private var lastAnalyzedAtMs: Long = 0L

    private val _state = MutableStateFlow(SmartWebcamCameraUiState())
    val state: StateFlow<SmartWebcamCameraUiState> = _state.asStateFlow()

    fun start(
        textureView: TextureView,
        useFrontCamera: Boolean = _state.value.useFrontCamera
    ) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _state.update {
                it.copy(isActive = false, statusMessage = "Camera permission required")
            }
            return
        }

        val existingSurface = textureView.surfaceTexture
        if (textureView.isAvailable && existingSurface != null) {
            openCameraWithSurfaceTexture(existingSurface, useFrontCamera)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    openCameraWithSurfaceTexture(surface, useFrontCamera)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    stop()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
    }

    fun resetFraming() {
        val reset = tracker.reset()
        synchronized(cameraLock) {
            applyCropTransformLocked(reset.zoom, reset.panX, reset.panY)
        }
        _state.update {
            it.copy(
                zoom = reset.zoom,
                panX = reset.panX,
                panY = reset.panY,
                faceDetected = false
            )
        }
    }

    fun stop() {
        synchronized(cameraLock) {
            releaseCameraResourcesLocked()
        }
        cachedFaceDetector = null
        cachedDetectorWidth = 0
        cachedDetectorHeight = 0
        val reset = tracker.reset()
        _state.update {
            it.copy(
                isActive = false,
                faceDetected = false,
                zoom = reset.zoom,
                panX = reset.panX,
                panY = reset.panY,
                statusMessage = "Off"
            )
        }
    }

    fun release() {
        stop()
        runCatching { analyzerExecutor.shutdownNow() }
    }

    private fun openCameraWithSurfaceTexture(
        surfaceTexture: SurfaceTexture,
        useFrontCamera: Boolean
    ) {
        val cameraManager: CameraManager = appContext.getSystemService(CameraManager::class.java)
            ?: run {
                _state.update { it.copy(isActive = false, statusMessage = "Camera unavailable: no CameraManager") }
                return
            }

        synchronized(cameraLock) {
            releaseCameraResourcesLocked()

            val selected = selectCamera(cameraManager, useFrontCamera) ?: run {
                _state.update { it.copy(isActive = false, statusMessage = "Camera unavailable: no camera found") }
                return
            }

            val (cameraId, characteristics) = selected
            val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: run {
                    _state.update { it.copy(isActive = false, statusMessage = "Camera unavailable: no stream map") }
                    return
                }

            val previewSize = selectClosestSize(
                streamMap.getOutputSizes(SurfaceTexture::class.java),
                maxWidth = 1280,
                maxHeight = 720
            ) ?: Size(640, 480)

            val analysisSize = selectClosestSize(
                streamMap.getOutputSizes(ImageFormat.YUV_420_888),
                maxWidth = 320,
                maxHeight = 240
            ) ?: Size(320, 240)

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val surface = Surface(surfaceTexture)
            previewSurface = surface
            activeCharacteristics = characteristics

            val thread = HandlerThread("Bridge-SmartWebcam-Camera2").apply { start() }
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler

            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val reader = ImageReader.newInstance(
                analysisSize.width,
                analysisSize.height,
                ImageFormat.YUV_420_888,
                2
            ).apply {
                setOnImageAvailableListener({ imgReader ->
                    val image = imgReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    analyzerExecutor.execute {
                        processImage(image, sensorOrientation, useFrontCamera)
                    }
                }, handler)
            }
            analysisReader = reader

            try {
                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(cameraLock) {
                            if (cameraThread == null) {
                                runCatching { camera.close() }
                                return
                            }
                            cameraDevice = camera
                            createPreviewSessionLocked(camera, surface, reader, handler, useFrontCamera)
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        synchronized(cameraLock) {
                            releaseCameraResourcesLocked()
                        }
                        _state.update { it.copy(isActive = false, statusMessage = "Camera disconnected") }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        synchronized(cameraLock) {
                            releaseCameraResourcesLocked()
                        }
                        _state.update { it.copy(isActive = false, statusMessage = "Camera error ($error)") }
                    }
                }, handler)
            } catch (err: Throwable) {
                releaseCameraResourcesLocked()
                _state.update {
                    it.copy(
                        isActive = false,
                        statusMessage = "Camera unavailable: ${err.message ?: "error"}"
                    )
                }
            }
        }
    }

    private fun createPreviewSessionLocked(
        device: CameraDevice,
        surface: Surface,
        reader: ImageReader,
        handler: Handler,
        useFrontCamera: Boolean
    ) {
        runCatching {
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(surface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(cameraLock) {
                            if (cameraDevice !== device) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                            val initial = tracker.reset()
                            applyCropTransformLocked(initial.zoom, initial.panX, initial.panY)
                            _state.value = SmartWebcamCameraUiState(
                                isActive = true,
                                useFrontCamera = useFrontCamera,
                                faceDetected = false,
                                zoom = initial.zoom,
                                panX = initial.panX,
                                panY = initial.panY,
                                statusMessage = "Auto-framing active"
                            )
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        synchronized(cameraLock) {
                            releaseCameraResourcesLocked()
                        }
                        _state.update { it.copy(isActive = false, statusMessage = "Camera configure failed") }
                    }
                },
                handler
            )
        }.onFailure { err ->
            releaseCameraResourcesLocked()
            _state.update {
                it.copy(isActive = false, statusMessage = "Camera unavailable: ${err.message ?: "error"}")
            }
        }
    }

    private fun processImage(image: Image, rotationDegrees: Int, mirrorX: Boolean) {
        try {
            val now = System.currentTimeMillis()
            if (now - lastAnalyzedAtMs < ANALYZE_INTERVAL_MS) return
            lastAnalyzedAtMs = now

            val rawLuma = yuv420LumaToRgb565(image)
            val rotated = rotateAndConvertToRgb565(
                source = rawLuma,
                rotationDegrees = rotationDegrees,
                mirrorX = mirrorX
            )
            rawLuma.recycle()

            val faceBox = detectPrimaryFace(rotated)
            rotated.recycle()

            val transform = tracker.update(faceBox)
            synchronized(cameraLock) {
                applyCropTransformLocked(transform.zoom, transform.panX, transform.panY)
            }
            _state.update {
                it.copy(
                    faceDetected = transform.faceDetected,
                    zoom = transform.zoom,
                    panX = transform.panX,
                    panY = transform.panY,
                    statusMessage = if (transform.faceDetected) "Face locked" else "Searching face"
                )
            }
        } catch (_: Throwable) {
            // Skip transient frame conversion failures
        } finally {
            image.close()
        }
    }

    private fun applyCropTransformLocked(targetZoom: Float, panX: Float, panY: Float) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val characteristics = activeCharacteristics ?: return
        val surface = previewSurface ?: return
        val readerSurface = analysisReader?.surface ?: return
        val handler = cameraHandler ?: return

        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val maxDigitalZoom = (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
            .coerceAtLeast(1.0f)
        val clampedZoom = targetZoom.coerceIn(1.0f, maxDigitalZoom)

        val cropWidth = (activeArray.width() / clampedZoom).roundToInt().coerceIn(2, activeArray.width())
        val cropHeight = (activeArray.height() / clampedZoom).roundToInt().coerceIn(2, activeArray.height())

        val centerX = activeArray.left + (panX.coerceIn(0f, 1f) * activeArray.width()).roundToInt()
        val centerY = activeArray.top + (panY.coerceIn(0f, 1f) * activeArray.height()).roundToInt()

        val maxLeft = (activeArray.right - cropWidth).coerceAtLeast(activeArray.left)
        val maxTop = (activeArray.bottom - cropHeight).coerceAtLeast(activeArray.top)
        val left = (centerX - cropWidth / 2).coerceIn(activeArray.left, maxLeft)
        val top = (centerY - cropHeight / 2).coerceIn(activeArray.top, maxTop)
        val cropRegion = Rect(left, top, left + cropWidth, top + cropHeight)

        runCatching {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                addTarget(readerSurface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.SCALER_CROP_REGION, cropRegion)
            }
            session.setRepeatingRequest(builder.build(), null, handler)
        }
    }

    private fun releaseCameraResourcesLocked() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        runCatching { analysisReader?.close() }
        analysisReader = null

        runCatching { previewSurface?.release() }
        previewSurface = null

        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null
        activeCharacteristics = null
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

    private fun selectClosestSize(sizes: Array<Size>?, maxWidth: Int, maxHeight: Int): Size? {
        if (sizes.isNullOrEmpty()) return null
        val fitting = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
        return if (fitting.isNotEmpty()) {
            fitting.maxByOrNull { it.width.toLong() * it.height.toLong() }
        } else {
            sizes.minByOrNull { it.width.toLong() * it.height.toLong() }
        }
    }

    private fun yuv420LumaToRgb565(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val yBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val pixels = IntArray(width * height)

        for (row in 0 until height) {
            val rowOffset = row * rowStride
            val outOffset = row * width
            for (col in 0 until width) {
                val y = yBuffer.get(rowOffset + col * pixelStride).toInt() and 0xFF
                pixels[outOffset + col] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
            }
        }
        val argb = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val rgb565 = argb.copy(Bitmap.Config.RGB_565, false)
        argb.recycle()
        return rgb565
    }

    private fun rotateAndConvertToRgb565(
        source: Bitmap,
        rotationDegrees: Int,
        mirrorX: Boolean
    ): Bitmap {
        val matrix = Matrix().apply {
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            if (mirrorX) postScale(-1f, 1f)
        }
        val transformed = if (rotationDegrees != 0 || mirrorX) {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, false)
        } else {
            source
        }
        // FaceDetector requires even width and RGB_565 config
        val evenWidth = (transformed.width and 1.inv()).coerceAtLeast(2)
        val height = transformed.height.coerceAtLeast(2)
        val cropped = if (evenWidth != transformed.width) {
            Bitmap.createBitmap(transformed, 0, 0, evenWidth, height)
        } else {
            transformed
        }
        val rgb565 = cropped.copy(Bitmap.Config.RGB_565, false)
        if (cropped !== transformed) cropped.recycle()
        if (transformed !== source) transformed.recycle()
        return rgb565
    }

    private fun detectPrimaryFace(rgb565: Bitmap): SmartWebcamFaceBox? {
        val faces = arrayOfNulls<FaceDetector.Face>(2)
        val detector = if (cachedFaceDetector != null &&
            cachedDetectorWidth == rgb565.width &&
            cachedDetectorHeight == rgb565.height
        ) {
            cachedFaceDetector!!
        } else {
            FaceDetector(rgb565.width, rgb565.height, faces.size).also {
                cachedFaceDetector = it
                cachedDetectorWidth = rgb565.width
                cachedDetectorHeight = rgb565.height
            }
        }
        val found = detector.findFaces(rgb565, faces)
        if (found <= 0) return null
        val best = faces.filterNotNull().maxByOrNull { it.confidence() } ?: return null
        if (best.confidence() < 0.35f) return null
        val mid = PointF()
        best.getMidPoint(mid)
        val eyeDist = best.eyesDistance().coerceAtLeast(8f)
        val faceW = (eyeDist * 2.4f) / rgb565.width.toFloat()
        val faceH = (eyeDist * 2.8f) / rgb565.height.toFloat()
        return SmartWebcamFaceBox(
            centerX = (mid.x / rgb565.width.toFloat()).coerceIn(0f, 1f),
            centerY = (mid.y / rgb565.height.toFloat()).coerceIn(0f, 1f),
            widthNorm = faceW.coerceIn(0.08f, 1f),
            heightNorm = faceH.coerceIn(0.08f, 1f)
        )
    }

    companion object {
        private const val ANALYZE_INTERVAL_MS = 110L
    }
}
