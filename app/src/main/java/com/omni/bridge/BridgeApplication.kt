package com.omni.bridge

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Custom [Application] installing a global crash shield so background thread/coroutine,
 * socket, OEM reflection, or foreground-service exceptions are surfaced as recoverable
 * in-app alerts via [AppErrorReporter] instead of terminating the process.
 */
class BridgeApplication : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val usbTransferCoordinator: com.omni.bridge.usb.UsbTransferCoordinator by lazy {
        com.omni.bridge.usb.UsbTransferCoordinator(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()
        com.omni.bridge.diagnostics.BugReportRecorder.init(this)
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.SYSTEM,
            feature = "BridgeApplication",
            summary = "App process started"
        )
        installGlobalCrashShield()
        ensureBackgroundTransportServiceIfConfigured()
    }

    private fun ensureBackgroundTransportServiceIfConfigured() {
        applicationScope.launch(Dispatchers.IO) {
            // Yield to first-frame vsync before reading SharedPreferences and starting FGS
            delay(350L)
            runCatching {
                val store = com.omni.bridge.data.BridgeSettingsStore(this@BridgeApplication)
                val hasConfiguredAutoStart = store.backgroundAutoReconnectDefault.value ||
                    store.savedPeers.value.isNotEmpty()
                if (store.hasCompletedPermissionOnboarding.value &&
                    hasConfiguredAutoStart &&
                    isProcessForegroundForFgs()
                ) {
                    HybridTransportService.start(
                        context = this@BridgeApplication,
                        hubMode = store.resolveIsHubRole(),
                        backpackMode = false
                    )
                }
            }
        }
    }

    private fun isProcessForegroundForFgs(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return runCatching {
            val processInfo = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(processInfo)
            processInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }.getOrDefault(false)
    }

    private fun installGlobalCrashShield() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                com.omni.bridge.diagnostics.BugReportRecorder.recordCrash(thread.name, throwable)
                AppErrorReporter.reportException(
                    category = AppErrorCategory.SYSTEM,
                    userTitle = "Internal Error Intercepted",
                    throwable = throwable
                )
            } catch (e: Throwable) {
                Log.e("BridgeApp", "Error reporting uncaught exception", e)
            }

            if (!AppErrorReporter.isMainThread(thread)) {
                // Background worker/socket/codec thread: absorb exception safely so app stays alive
                Log.w(
                    "BridgeApp",
                    "Absorbed non-fatal background exception on thread '${thread.name}': ${throwable.message}"
                )
                return@setDefaultUncaughtExceptionHandler
            }

            // On the main UI thread, recover if it's a non-layout service/permission exception
            if (isRecoverableMainThreadException(throwable)) {
                Log.w("BridgeApp", "Recovered main-thread exception: ${throwable.message}")
                restartMainLooperSafely(previousHandler, thread)
                return@setDefaultUncaughtExceptionHandler
            }

            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun isRecoverableMainThreadException(t: Throwable): Boolean {
        val name = t.javaClass.simpleName
        return t is SecurityException ||
            t is IllegalStateException ||
            name == "ForegroundServiceStartNotAllowedException" ||
            name == "RemoteServiceException" ||
            name == "DeadObjectException"
    }

    private fun restartMainLooperSafely(
        fallbackHandler: Thread.UncaughtExceptionHandler?,
        mainThread: Thread
    ) {
        while (true) {
            try {
                Looper.loop()
            } catch (nextThrowable: Throwable) {
                com.omni.bridge.diagnostics.BugReportRecorder.recordCrash(mainThread.name, nextThrowable)
                AppErrorReporter.reportException(
                    category = AppErrorCategory.SYSTEM,
                    userTitle = "UI Action Recovered",
                    throwable = nextThrowable
                )
                if (!isRecoverableMainThreadException(nextThrowable)) {
                    fallbackHandler?.uncaughtException(mainThread, nextThrowable)
                    break
                }
            }
        }
    }
}
