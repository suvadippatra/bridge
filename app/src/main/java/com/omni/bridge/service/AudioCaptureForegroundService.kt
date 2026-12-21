package com.omni.bridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.omni.bridge.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Dedicated audio capture foreground service supporting both:
 * - [MODE_MEDIA_PROJECTION] (`FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`) for system audio capture
 * - [MODE_MICROPHONE] (`FOREGROUND_SERVICE_TYPE_MICROPHONE`) for Live Mic and Walkie-Talkie capture
 */
class AudioCaptureForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
            _isCapturing.value = false
            _isForegroundReady.value = false
            if (!foregroundReady.isCompleted) {
                foregroundReady.complete(false)
            }
            foregroundReady = CompletableDeferred()
            if (fromNotification) {
                com.omni.bridge.diagnostics.BugReportRecorder.record(
                    level = com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
                    category = com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST,
                    feature = "AudioCaptureForegroundService",
                    summary = "Audio capture stopped from notification"
                )
                runCatching {
                    val audio = com.omni.bridge.HybridTransportService.activeRouter?.audioEngine
                    audio?.stopSystemAudioCapture()
                    audio?.stopLiveMicCapture()
                }
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val captureMode = intent?.getStringExtra(EXTRA_CAPTURE_MODE) ?: MODE_MEDIA_PROJECTION
        val isMicMode = captureMode == MODE_MICROPHONE
        val notification = buildNotification(isMicMode)
        val startedOk = runCatching {
            if (isMicMode) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrElse {
            runCatching {
                startForeground(NOTIFICATION_ID, notification)
                true
            }.getOrDefault(false)
        }
        if (!startedOk) {
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = com.omni.bridge.diagnostics.BugReportLevel.ERROR,
                category = com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST,
                feature = "AudioCaptureForegroundService",
                summary = "Audio capture foreground service failed to start",
                detail = "mode=$captureMode sdk=${Build.VERSION.SDK_INT}"
            )
            _isCapturing.value = false
            _isForegroundReady.value = false
            if (!foregroundReady.isCompleted) {
                foregroundReady.complete(false)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST,
            feature = "AudioCaptureForegroundService",
            summary = "Audio capture foreground service started",
            detail = "mode=$captureMode"
        )
        _isCapturing.value = true
        _isForegroundReady.value = true
        if (!foregroundReady.isCompleted) {
            foregroundReady.complete(true)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isCapturing.value = false
        _isForegroundReady.value = false
        if (!foregroundReady.isCompleted) {
            foregroundReady.complete(false)
        }
        foregroundReady = CompletableDeferred()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audio Sharing",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when device audio or microphone is being shared to connected devices"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isMicMode: Boolean = false): Notification {
        val openIntent = Intent(this, com.omni.bridge.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = android.app.PendingIntent.getActivity(
            this,
            1002,
            openIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AudioCaptureForegroundService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_FROM_NOTIFICATION, true)
        }
        val stopPi = android.app.PendingIntent.getService(
            this,
            1003,
            stopIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (isMicMode) "Live Microphone Active" else "Sharing Audio")
            .setContentText(
                if (isMicMode) "Streaming live voice to connected device"
                else "Streaming internal audio to connected speakers"
            )
            .setSubText(if (isMicMode) "Live Mic" else "Studio Cast")
            .setSmallIcon(R.drawable.ic_notification_bridge)
            .setColor(com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(this))
            .setContentIntent(contentPi)
            .setOngoing(true)
            .addAction(R.drawable.ic_notification_bridge, if (isMicMode) "Stop Live Mic" else "Stop Audio Cast", stopPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "bridge_audio_capture"
        private const val NOTIFICATION_ID = 1002
        const val ACTION_START = "com.omni.bridge.action.START_AUDIO_CAPTURE"
        const val ACTION_STOP = "com.omni.bridge.action.STOP_AUDIO_CAPTURE"
        const val EXTRA_CAPTURE_MODE = "extra_capture_mode"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"
        const val MODE_MEDIA_PROJECTION = "media_projection"
        const val MODE_MICROPHONE = "microphone"

        private val _isCapturing = MutableStateFlow(false)
        val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        private val _isForegroundReady = MutableStateFlow(false)
        val isForegroundReady: StateFlow<Boolean> = _isForegroundReady.asStateFlow()

        @Volatile
        var foregroundReady: CompletableDeferred<Boolean> = CompletableDeferred()
            private set

        suspend fun awaitForegroundReady(timeoutMs: Long = 3_000L): Boolean {
            if (_isForegroundReady.value) return true
            return withTimeoutOrNull(timeoutMs) { foregroundReady.await() } ?: _isForegroundReady.value
        }

        fun start(context: Context, mode: String = MODE_MEDIA_PROJECTION) {
            if (!_isForegroundReady.value && foregroundReady.isCompleted) {
                foregroundReady = CompletableDeferred()
            }
            com.omni.bridge.AppErrorReporter.runSafely(
                category = com.omni.bridge.AppErrorCategory.AUDIO_STREAM,
                userTitle = "Audio Service Start Deferred",
                defaultValue = Unit
            ) {
                val intent = Intent(context, AudioCaptureForegroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_CAPTURE_MODE, mode)
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                } catch (t: Throwable) {
                    if (!foregroundReady.isCompleted) {
                        foregroundReady.complete(false)
                    }
                    throw t
                }
            }
        }

        fun startMicrophone(context: Context) {
            start(context, MODE_MICROPHONE)
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context, AudioCaptureForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                context.startService(intent)
            }
        }
    }
}
