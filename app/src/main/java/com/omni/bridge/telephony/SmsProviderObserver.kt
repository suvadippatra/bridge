package com.omni.bridge.telephony

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 500ms debounced change buffer for ContentObserver notifications.
 * Coalesces bursts of content://sms, content://mms, and content://mms-sms/conversations
 * changes (e.g. multipart SMS arrivals or MMS part insertions) into a single callback.
 */
class SmsProviderChangeBuffer(
    private val scope: CoroutineScope,
    private val debounceMillis: Long = 500L,
    private val onFlush: suspend (Set<Uri>) -> Unit
) {
    private val lock = Any()
    private val pendingUris = LinkedHashSet<Uri>()
    private var flushJob: Job? = null

    fun recordChange(uri: Uri?) {
        val snapshotToSchedule: Boolean
        synchronized(lock) {
            if (uri != null) {
                pendingUris.add(uri)
            } else {
                pendingUris.add(Telephony.Sms.CONTENT_URI)
            }
            flushJob?.cancel()
            snapshotToSchedule = true
        }
        if (snapshotToSchedule) {
            flushJob = scope.launch {
                delay(debounceMillis)
                val drained: Set<Uri>
                synchronized(lock) {
                    drained = pendingUris.toSet()
                    pendingUris.clear()
                }
                if (drained.isNotEmpty()) {
                    runCatching { onFlush(drained) }
                        .onFailure { Log.w("SmsChangeBuffer", "Flush callback error: ${it.message}") }
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            pendingUris.clear()
        }
    }
}

/**
 * Real-time ContentObserver watching SMS, MMS, and MMS-SMS conversations on Android 8+ (SDK 26..35).
 * Uses a 500ms debounced observer buffer integrated with Bridge's reactive pipeline.
 */
class SmsProviderObserver(
    private val context: Context,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    debounceMillis: Long = 500L,
    private val onProviderChanged: suspend (Set<Uri>) -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())) {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val changeBuffer = SmsProviderChangeBuffer(
        scope = scope,
        debounceMillis = debounceMillis,
        onFlush = onProviderChanged
    )

    @Volatile
    private var isRegistered = false

    fun register() {
        if (isRegistered) return
        runCatching {
            val resolver = context.contentResolver
            runCatching { resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, this) }
            runCatching { resolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, this) }
            runCatching {
                resolver.registerContentObserver(
                    Uri.parse("content://mms-sms/conversations"),
                    true,
                    this
                )
            }
            runCatching {
                resolver.registerContentObserver(
                    android.provider.CallLog.Calls.CONTENT_URI,
                    true,
                    this
                )
            }
            runCatching {
                resolver.registerContentObserver(
                    android.provider.ContactsContract.Contacts.CONTENT_URI,
                    true,
                    this
                )
            }
            isRegistered = true
        }.onFailure {
            Log.w("SmsProviderObserver", "Failed to register personal data observer: ${it.message}")
        }
    }

    fun unregister() {
        changeBuffer.clear()
        if (isRegistered) {
            runCatching {
                context.contentResolver.unregisterContentObserver(this)
            }
            isRegistered = false
        }
    }

    fun shutdown() {
        unregister()
        scope.cancel()
    }

    override fun onChange(selfChange: Boolean) {
        onChange(selfChange, null)
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        changeBuffer.recordChange(uri)
    }
}
