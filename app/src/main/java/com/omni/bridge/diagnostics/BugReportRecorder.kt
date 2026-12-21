package com.omni.bridge.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class BugReportLevel(val label: String) {
    ACTIVITY("Activity"),
    BACKGROUND("Background"),
    WARNING("Warning"),
    ERROR("Error"),
    CRASH("Crash"),
    MANUAL("Manual")
}

enum class BugReportCategory(val label: String) {
    GENERAL("General"),
    CONNECTION("Connection"),
    PAIRING("Pairing"),
    FILE_TRANSFER("Files"),
    USB("USB"),
    AUDIO_CAST("Audio/Cast"),
    CALLS_SMS("Calls/SMS"),
    UI("UI"),
    SYSTEM("System")
}

@Serializable
data class BugReportEntry(
    val id: String = UUID.randomUUID().toString().take(12),
    val timestampMs: Long = System.currentTimeMillis(),
    val level: BugReportLevel = BugReportLevel.ACTIVITY,
    val category: BugReportCategory = BugReportCategory.GENERAL,
    val feature: String = "",
    val summary: String,
    val detail: String = "",
    val stackTrace: String = "",
    val appVersion: String = "",
    val androidSdk: Int = 0
)

/**
 * Privacy-safe, persistent local bug report and diagnostic activity recorder.
 * Stores a bounded JSONL ring buffer in internal app storage (`filesDir/diagnostics/`).
 * All entries pass through [BugReportRedactor] before entering memory or disk and again on export.
 * Disk hydration runs asynchronously off the main thread while crashes flush synchronously.
 */
object BugReportRecorder {

    private const val PREFS_NAME = "bridge_bug_report_prefs"
    private const val KEY_RECORDING_ENABLED = "recording_enabled"
    private const val DIR_NAME = "diagnostics"
    private const val EXPORT_DIR_NAME = "diagnostics_export"
    private const val FILE_NAME = "bug_report_log.jsonl"
    private const val MAX_ENTRIES = 500
    private const val BURST_DEDUP_MS = 2_000L

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var cachedAppVersion: String = "unknown"

    @Volatile
    private var cachedAndroidSdk: Int = 0

    @Volatile
    private var clearedGeneration: Long = 0L

    private val _entries = MutableStateFlow<List<BugReportEntry>>(emptyList())
    val entries: StateFlow<List<BugReportEntry>> = _entries.asStateFlow()

    private val _isRecordingEnabled = MutableStateFlow(true)
    val isRecordingEnabled: StateFlow<Boolean> = _isRecordingEnabled.asStateFlow()

    fun init(context: Context) {
        val appCtx = context.applicationContext
        val dir = File(appCtx.filesDir, DIR_NAME)
        val versionName = runCatching {
            appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "1.0" }
        val file = File(dir, FILE_NAME)
        val genAtInit: Long
        synchronized(lock) {
            prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            _isRecordingEnabled.value = prefs?.getBoolean(KEY_RECORDING_ENABLED, true) ?: true
            cachedAppVersion = versionName
            cachedAndroidSdk = Build.VERSION.SDK_INT
            if (!dir.exists()) runCatching { dir.mkdirs() }
            logFile = file
            genAtInit = clearedGeneration
        }
        ioScope.launch {
            val loadedFromDisk = loadFromFile(file)
            if (loadedFromDisk.isEmpty()) return@launch
            synchronized(lock) {
                if (clearedGeneration != genAtInit || logFile != file) return@synchronized
                val inMemory = _entries.value
                val knownIds = HashSet<String>(inMemory.size + loadedFromDisk.size)
                val merged = ArrayList<BugReportEntry>(MAX_ENTRIES)
                inMemory.forEach { entry ->
                    if (knownIds.add(entry.id)) merged.add(entry)
                }
                loadedFromDisk.forEach { entry ->
                    if (merged.size < MAX_ENTRIES && knownIds.add(entry.id)) {
                        merged.add(entry)
                    }
                }
                merged.sortByDescending { it.timestampMs }
                val capped = merged.take(MAX_ENTRIES)
                _entries.value = capped
                if (inMemory.isNotEmpty()) {
                    rewriteFileLocked(capped)
                }
            }
        }
    }

    /**
     * Configures storage synchronously for JVM unit tests without requiring an Android Context.
     */
    fun initForTesting(
        directory: File,
        appVersion: String = "test",
        androidSdk: Int = 34
    ) {
        synchronized(lock) {
            prefs = null
            _isRecordingEnabled.value = true
            cachedAppVersion = appVersion
            cachedAndroidSdk = androidSdk
            if (!directory.exists()) runCatching { directory.mkdirs() }
            val file = File(directory, FILE_NAME)
            logFile = file
            _entries.value = loadFromFile(file)
        }
    }

    fun setRecordingEnabled(enabled: Boolean) {
        synchronized(lock) {
            _isRecordingEnabled.value = enabled
            prefs?.edit()?.putBoolean(KEY_RECORDING_ENABLED, enabled)?.apply()
        }
    }

    fun record(
        level: BugReportLevel,
        category: BugReportCategory,
        summary: String,
        detail: String = "",
        feature: String = "",
        stackTrace: String = "",
        forceRecord: Boolean = false
    ) {
        val alwaysRecord = forceRecord || level == BugReportLevel.CRASH || level == BugReportLevel.MANUAL
        if (!alwaysRecord && !_isRecordingEnabled.value) return

        val safeSummary = BugReportRedactor.redact(summary, 200).ifBlank { return }
        val safeDetail = BugReportRedactor.redact(detail, 500)
        val safeFeature = BugReportRedactor.redact(feature, 80)
        val safeStack = if (stackTrace.isBlank()) "" else BugReportRedactor.redact(stackTrace, 2_400)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            val current = _entries.value
            if (!alwaysRecord) {
                val head = current.firstOrNull()
                if (head != null &&
                    head.level == level &&
                    head.category == category &&
                    head.summary == safeSummary &&
                    head.detail == safeDetail &&
                    (now - head.timestampMs) in 0L..BURST_DEDUP_MS
                ) {
                    return
                }
            }

            val entry = BugReportEntry(
                id = "br-${now}-${UUID.randomUUID().toString().take(6)}",
                timestampMs = now,
                level = level,
                category = category,
                feature = safeFeature,
                summary = safeSummary,
                detail = safeDetail,
                stackTrace = safeStack,
                appVersion = cachedAppVersion,
                androidSdk = cachedAndroidSdk
            )

            val updated = (listOf(entry) + current).take(MAX_ENTRIES)
            _entries.value = updated
            if (updated.size < current.size + 1 || updated.size == MAX_ENTRIES) {
                rewriteFileLocked(updated)
            } else {
                appendEntryLocked(entry)
            }
        }
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        val safeThread = BugReportRedactor.redact(threadName, 60).ifBlank { "unknown" }
        val stack = BugReportRedactor.redactStackTrace(throwable)
        val safeCauseMsg = BugReportRedactor.redact(throwable.message.orEmpty(), 220)
        record(
            level = BugReportLevel.CRASH,
            category = BugReportCategory.SYSTEM,
            feature = "thread:$safeThread",
            summary = "Crash: ${throwable.javaClass.simpleName}",
            detail = safeCauseMsg,
            stackTrace = stack,
            forceRecord = true
        )
    }

    fun addManualReport(
        category: BugReportCategory,
        feature: String,
        summary: String,
        description: String
    ): Boolean {
        val cleanSummary = summary.trim()
        if (cleanSummary.isEmpty()) return false
        record(
            level = BugReportLevel.MANUAL,
            category = category,
            feature = feature,
            summary = cleanSummary,
            detail = description,
            forceRecord = true
        )
        return true
    }

    fun clearAll() {
        synchronized(lock) {
            clearedGeneration++
            _entries.value = emptyList()
            logFile?.let { file ->
                runCatching {
                    if (file.exists()) file.writeText("")
                }
            }
        }
    }

    fun exportFormattedReport(filterLevel: BugReportLevel? = null): String {
        val snapshot = synchronized(lock) {
            if (filterLevel == null) _entries.value
            else _entries.value.filter { it.level == filterLevel }
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("=== Bridge Diagnostic Bug Report ===")
        sb.appendLine("Android API: $cachedAndroidSdk | App: $cachedAppVersion")
        sb.appendLine("Privacy: contacts, phones, emails, OTPs, IPs, URLs, paths & secrets redacted")
        sb.appendLine("Entries: ${snapshot.size}")
        sb.appendLine()
        if (snapshot.isEmpty()) {
            sb.appendLine("(No entries recorded)")
            return sb.toString()
        }
        snapshot.forEach { e ->
            val ts = fmt.format(Date(e.timestampMs))
            val feature = BugReportRedactor.redact(e.feature, 80)
            val summary = BugReportRedactor.redact(e.summary, 200)
            val detail = BugReportRedactor.redact(e.detail, 500)
            val stack = if (e.stackTrace.isBlank()) "" else BugReportRedactor.redact(e.stackTrace, 2_400)

            sb.append("[$ts] [${e.level.label.uppercase(Locale.US)}] [${e.category.label}]")
            if (feature.isNotBlank()) sb.append(" ($feature)")
            sb.appendLine(" $summary")
            if (detail.isNotBlank()) sb.appendLine("  Detail: $detail")
            if (stack.isNotBlank()) {
                stack.lines().forEach { line ->
                    sb.appendLine("  | $line")
                }
            }
        }
        return sb.toString()
    }

    fun exportReportToCacheFile(context: Context, filterLevel: BugReportLevel? = null): File? {
        return runCatching {
            val dir = File(context.cacheDir, EXPORT_DIR_NAME).apply {
                if (!exists()) mkdirs()
            }
            dir.listFiles()?.forEach { old ->
                if (old.isFile) old.delete()
            }
            val outFile = File(dir, "bridge_bug_report_${System.currentTimeMillis()}.txt")
            outFile.writeText(exportFormattedReport(filterLevel))
            outFile
        }.getOrNull()
    }

    private fun loadFromFile(file: File): List<BugReportEntry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines()
                .asSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    runCatching { json.decodeFromString<BugReportEntry>(line) }.getOrNull()
                }
                .toList()
                .asReversed()
                .take(MAX_ENTRIES)
        }.getOrDefault(emptyList())
    }

    private fun appendEntryLocked(entry: BugReportEntry) {
        val file = logFile ?: return
        runCatching {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val line = json.encodeToString(entry) + "\n"
            file.appendText(line)
        }
    }

    private fun rewriteFileLocked(newestFirst: List<BugReportEntry>) {
        val file = logFile ?: return
        runCatching {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.bufferedWriter().use { writer ->
                newestFirst.asReversed().forEach { entry ->
                    writer.write(json.encodeToString(entry))
                    writer.newLine()
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}
