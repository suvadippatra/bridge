package com.omni.bridge

import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

enum class AppErrorCategory(val label: String) {
    TRANSPORT("Connection"),
    FILE_TRANSFER("File Transfer"),
    PERMISSIONS("Permission"),
    AUDIO_STREAM("Audio & Cast"),
    TELECOM("Calls & SMS"),
    SYSTEM("System")
}

enum class AppErrorRecoveryAction(val buttonLabel: String) {
    NONE(""),
    RECONNECT("Reconnect"),
    SWITCH_TO_WIFI("Switch to Wi-Fi"),
    GRANT_PERMISSION("Grant Access"),
    RETRY_SYNC("Retry Sync"),
    OPEN_WEB_DROP("Web Drop")
}

data class AppErrorEvent(
    val id: String = UUID.randomUUID().toString(),
    val category: AppErrorCategory = AppErrorCategory.SYSTEM,
    val title: String,
    val detail: String,
    val recoveryAction: AppErrorRecoveryAction = AppErrorRecoveryAction.NONE,
    val isWarningOnly: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Centralized crash-prevention error reporter and recovery bus.
 * Captures internal exceptions across Bluetooth, Wi-Fi Direct, Telecom, MediaProjection,
 * ContentResolver, and HTTP/FTP transfers so the user receives a non-blocking banner
 * with a 1-tap recovery action instead of an app crash.
 */
object AppErrorReporter {
    private const val TAG = "BridgeErrorShield"

    private val _activeBanner = MutableStateFlow<AppErrorEvent?>(null)
    val activeBanner: StateFlow<AppErrorEvent?> = _activeBanner.asStateFlow()

    private val _recentErrors = MutableStateFlow<List<AppErrorEvent>>(emptyList())
    val recentErrors: StateFlow<List<AppErrorEvent>> = _recentErrors.asStateFlow()

    private val _events = MutableSharedFlow<AppErrorEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<AppErrorEvent> = _events.asSharedFlow()

    val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        reportException(
            category = AppErrorCategory.SYSTEM,
            userTitle = "Background Task Recovered",
            throwable = throwable
        )
    }

    fun report(
        category: AppErrorCategory,
        title: String,
        detail: String,
        recoveryAction: AppErrorRecoveryAction = AppErrorRecoveryAction.NONE,
        isWarningOnly: Boolean = false
    ) {
        val cleanTitle = title.trim().ifBlank { category.label }
        val cleanDetail = detail.trim().ifBlank { "Operation interrupted; tap to retry." }
        val event = AppErrorEvent(
            category = category,
            title = cleanTitle,
            detail = cleanDetail,
            recoveryAction = recoveryAction,
            isWarningOnly = isWarningOnly
        )
        _activeBanner.value = event
        _recentErrors.value = (listOf(event) + _recentErrors.value).take(25)
        _events.tryEmit(event)
        val mappedCat = when (category) {
            AppErrorCategory.TRANSPORT -> com.omni.bridge.diagnostics.BugReportCategory.CONNECTION
            AppErrorCategory.FILE_TRANSFER -> com.omni.bridge.diagnostics.BugReportCategory.FILE_TRANSFER
            AppErrorCategory.PERMISSIONS -> com.omni.bridge.diagnostics.BugReportCategory.SYSTEM
            AppErrorCategory.AUDIO_STREAM -> com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST
            AppErrorCategory.TELECOM -> com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS
            AppErrorCategory.SYSTEM -> com.omni.bridge.diagnostics.BugReportCategory.SYSTEM
        }
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = if (isWarningOnly) com.omni.bridge.diagnostics.BugReportLevel.WARNING else com.omni.bridge.diagnostics.BugReportLevel.ERROR,
            category = mappedCat,
            feature = category.label,
            summary = cleanTitle,
            detail = if (category == AppErrorCategory.TELECOM) "" else cleanDetail
        )
        Log.w(TAG, "[${category.label}] $cleanTitle: $cleanDetail")
    }

    fun reportException(
        category: AppErrorCategory,
        userTitle: String,
        throwable: Throwable,
        recoveryAction: AppErrorRecoveryAction = inferRecoveryAction(category, throwable)
    ) {
        if (throwable is CancellationException) return
        val friendlyDetail = formatFriendlyErrorMessage(throwable)
        report(
            category = category,
            title = userTitle,
            detail = friendlyDetail,
            recoveryAction = recoveryAction,
            isWarningOnly = true
        )
    }

    fun dismissActiveBanner() {
        _activeBanner.value = null
    }

    fun clearAll() {
        _activeBanner.value = null
        _recentErrors.value = emptyList()
    }

    inline fun <T> runSafely(
        category: AppErrorCategory = AppErrorCategory.SYSTEM,
        userTitle: String = "Operation Recovered",
        silent: Boolean = false,
        defaultValue: T,
        block: () -> T
    ): T {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!silent) {
                reportException(category, userTitle, t)
            } else {
                Log.w("BridgeErrorShield", "Silent recovery ($userTitle): ${t.message}")
            }
            defaultValue
        }
    }

    fun CoroutineScope.launchSafely(
        category: AppErrorCategory = AppErrorCategory.SYSTEM,
        userTitle: String = "Background Task Recovered",
        context: CoroutineContext = EmptyCoroutineContext,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        val handler = CoroutineExceptionHandler { _, throwable ->
            if (throwable !is CancellationException) {
                reportException(category, userTitle, throwable)
            }
        }
        return this.launch(context + handler) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                reportException(category, userTitle, t)
            }
        }
    }

    private fun inferRecoveryAction(category: AppErrorCategory, throwable: Throwable): AppErrorRecoveryAction {
        val msg = throwable.message.orEmpty().lowercase()
        return when {
            throwable is SecurityException || msg.contains("permission") -> AppErrorRecoveryAction.GRANT_PERMISSION
            category == AppErrorCategory.FILE_TRANSFER && (msg.contains("bluetooth") || msg.contains("slow") || msg.contains("timeout")) ->
                AppErrorRecoveryAction.SWITCH_TO_WIFI
            category == AppErrorCategory.TRANSPORT -> AppErrorRecoveryAction.RECONNECT
            category == AppErrorCategory.TELECOM -> AppErrorRecoveryAction.RETRY_SYNC
            else -> AppErrorRecoveryAction.NONE
        }
    }

    private fun formatFriendlyErrorMessage(throwable: Throwable): String {
        val raw = throwable.message?.trim().orEmpty()
        return when {
            throwable is SecurityException ->
                "Required Android permission was denied or revoked. Grant access to continue."
            throwable.javaClass.simpleName == "ForegroundServiceStartNotAllowedException" ->
                "Background service start was deferred by Android battery rules. Open Bridge to resume."
            raw.contains("bt socket closed", ignoreCase = true) || raw.contains("read failed", ignoreCase = true) ->
                "Bluetooth socket disconnected. Tap Reconnect or switch to Wi-Fi Direct."
            raw.contains("EADDRINUSE", ignoreCase = true) || raw.contains("Address already in use", ignoreCase = true) ->
                "Local port was busy and automatically rebound."
            raw.isNotBlank() -> raw.take(140)
            else -> throwable.javaClass.simpleName
        }
    }

    fun isMainThread(thread: Thread): Boolean =
        runCatching { Looper.getMainLooper()?.thread === thread }.getOrDefault(false)
}
