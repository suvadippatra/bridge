package com.omni.bridge.cast

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Android Camera2 surface capturer for Studio Camera Cast.
 * Streams Front or Rear camera video directly into [HardwareVideoEncoder]'s hardware input [Surface]
 * without requiring MediaProjection screen-capture approval.
 */
class CameraCastSurfaceCapturer(
    private val context: Context,
    private val onStateChanged: (isRunning: Boolean, facingLabel: String, error: String?) -> Unit = { _, _, _ -> }
) {
    private val cameraManager: CameraManager? =
        context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var targetSurface: Surface? = null
    private var useFrontCamera: Boolean = false
    private val running = AtomicBoolean(false)

    val isUsingFrontCamera: Boolean get() = useFrontCamera
    val isRunning: Boolean get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(surface: Surface, preferFrontCamera: Boolean = false): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onStateChanged(false, "", "Camera permission required")
            return false
        }
        val mgr = cameraManager ?: run {
            onStateChanged(false, "", "Camera service unavailable")
            return false
        }
        stop()
        targetSurface = surface
        useFrontCamera = preferFrontCamera

        val cameraId = selectCameraId(mgr, preferFrontCamera) ?: run {
            onStateChanged(false, "", "No suitable camera found")
            return false
        }

        val thread = HandlerThread("Bridge-CameraCast").apply { start() }
        backgroundThread = thread
        val handler = Handler(thread.looper)
        backgroundHandler = handler

        val facingLabel = if (preferFrontCamera) "Front Camera" else "Rear Camera"
        return try {
            mgr.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        createRepeatingSession(camera, surface, handler, facingLabel)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera2 disconnected")
                        stop()
                        onStateChanged(false, facingLabel, "Camera disconnected")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera2 error=$error")
                        stop()
                        onStateChanged(false, facingLabel, "Camera error ($error)")
                    }
                },
                handler
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "openCamera failed: ${t.message}", t)
            stop()
            onStateChanged(false, facingLabel, t.message ?: "Failed to open camera")
            false
        }
    }

    fun toggleCameraFacing(): Boolean {
        val surface = targetSurface ?: return false
        return start(surface = surface, preferFrontCamera = !useFrontCamera)
    }

    @Suppress("DEPRECATION")
    private fun createRepeatingSession(
        camera: CameraDevice,
        surface: Surface,
        handler: Handler,
        facingLabel: String
    ) {
        try {
            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                            running.set(true)
                            onStateChanged(true, facingLabel, null)
                        }.onFailure { err ->
                            Log.e(TAG, "setRepeatingRequest failed: ${err.message}")
                            stop()
                            onStateChanged(false, facingLabel, err.message)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Camera2 session configure failed")
                        stop()
                        onStateChanged(false, facingLabel, "Camera surface configuration failed")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "createRepeatingSession failed: ${t.message}")
            stop()
            onStateChanged(false, facingLabel, t.message)
        }
    }

    fun stop() {
        running.set(false)
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { backgroundThread?.quitSafely() }
        backgroundThread = null
        backgroundHandler = null
    }

    private fun selectCameraId(mgr: CameraManager, wantFront: Boolean): String? {
        val targetFacing = if (wantFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = runCatching { mgr.cameraIdList }.getOrNull().orEmpty()
        return ids.firstOrNull { id ->
            runCatching {
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    }

    companion object {
        private const val TAG = "CameraCastCapturer"
    }
}
