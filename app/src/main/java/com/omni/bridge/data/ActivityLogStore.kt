package com.omni.bridge.data

import android.content.Context
import android.content.SharedPreferences
import com.omni.bridge.PacketCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

enum class ActivityLogCategory(val label: String) {
    ALL("All"),
    HEALS("Heals"),
    CALLS("Calls"),
    FILES("Files")
}

@Serializable
data class ActivityLogEntry(
    val id: String,
    val timestampMs: Long,
    val category: ActivityLogCategory,
    val title: String,
    val detail: String = "",
    val peerName: String = "",
    val isError: Boolean = false
)

/**
 * Bounded persistent log of background auto-heal recoveries, wake queue flushes,
 * incoming/missed call alerts, and file transfer results.
 */
class ActivityLogStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_ACTIVITY_LOG, Context.MODE_PRIVATE)

    private val lock = Any()
    private val _entries = MutableStateFlow(loadFromDisk())
    val entries: StateFlow<List<ActivityLogEntry>> = _entries.asStateFlow()

    fun log(
        category: ActivityLogCategory,
        title: String,
        detail: String = "",
        peerName: String = "",
        isError: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val resolvedCat = if (category == ActivityLogCategory.ALL) ActivityLogCategory.HEALS else category
        synchronized(lock) {
            val prev = _entries.value
            // Deduplicate identical consecutive burst events within 3 seconds
            val head = prev.firstOrNull()
            if (head != null &&
                head.category == resolvedCat &&
                head.title == cleanTitle &&
                head.detail == detail.trim() &&
                (timestampMs - head.timestampMs) in 0L..3_000L
            ) {
                return
            }
            val entry = ActivityLogEntry(
                id = "log-$timestampMs-${seqCounter++}",
                timestampMs = timestampMs,
                category = resolvedCat,
                title = cleanTitle,
                detail = detail.trim(),
                peerName = peerName.trim(),
                isError = isError
            )
            val updated = (listOf(entry) + prev).take(MAX_LOG_ENTRIES)
            _entries.value = updated
            persistLocked(updated)
            val bugCat = when (resolvedCat) {
                ActivityLogCategory.CALLS -> com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS
                ActivityLogCategory.FILES -> com.omni.bridge.diagnostics.BugReportCategory.FILE_TRANSFER
                ActivityLogCategory.HEALS, ActivityLogCategory.ALL -> com.omni.bridge.diagnostics.BugReportCategory.CONNECTION
            }
            com.omni.bridge.diagnostics.BugReportRecorder.record(
                level = if (isError) com.omni.bridge.diagnostics.BugReportLevel.ERROR else com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
                category = bugCat,
                feature = "ActivityLog",
                summary = if (resolvedCat == ActivityLogCategory.CALLS) "Call event processed" else cleanTitle,
                detail = if (resolvedCat == ActivityLogCategory.CALLS) "" else detail.trim()
            )
        }
    }

    fun refreshFromDisk() {
        synchronized(lock) {
            _entries.value = loadFromDisk()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _entries.value = emptyList()
            prefs.edit().remove(KEY_ENTRIES_JSON).apply()
        }
    }

    private fun loadFromDisk(): List<ActivityLogEntry> {
        val raw = prefs.getString(KEY_ENTRIES_JSON, "[]").orEmpty()
        return runCatching {
            PacketCodec.json.decodeFromString<List<ActivityLogEntry>>(raw)
        }.getOrDefault(emptyList()).take(MAX_LOG_ENTRIES)
    }

    private fun persistLocked(list: List<ActivityLogEntry>) {
        val encoded = runCatching {
            PacketCodec.json.encodeToString(list)
        }.getOrDefault("[]")
        prefs.edit().putString(KEY_ENTRIES_JSON, encoded).apply()
    }

    companion object {
        const val PREFS_ACTIVITY_LOG = "bridge_activity_log"
        private const val KEY_ENTRIES_JSON = "entries_json"
        private const val MAX_LOG_ENTRIES = 150

        @Volatile
        private var seqCounter = 0L
    }
}
