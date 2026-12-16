package com.omni.bridge.files

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.omni.bridge.HybridTransportService
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.RemoteFileEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

/**
 * Bounded LRU disk cache inside private `context.cacheDir/remote_preview_cache` enabling
 * zero-permission live remote viewing of Photos, PDFs, Text/Code files, and instant local
 * "Save to Downloads" copies without re-transferring bytes over Wi-Fi.
 */
class RemotePreviewCacheManager(
    context: Context,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES
) {
    private val appContext = context.applicationContext
    private val cacheRoot: File = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
    private val cacheMutex = Mutex()

    fun buildCacheKey(peerId: String, entry: RemoteFileEntry): String {
        val raw = "${peerId.trim()}|${entry.path}|${entry.lastModified}|${entry.sizeBytes}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        val ext = entry.name.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(8)
        return if (ext.isNotEmpty()) "$hex.$ext" else "$hex.bin"
    }

    fun getCachedFileIfPresent(peerId: String, entry: RemoteFileEntry): File? {
        val target = File(cacheRoot, buildCacheKey(peerId, entry))
        if (!target.exists() || !target.isFile) return null
        if (entry.sizeBytes > 0L && target.length() != entry.sizeBytes) return null
        target.setLastModified(System.currentTimeMillis())
        return target
    }

    suspend fun getOrFetchCachedFile(
        peerId: String,
        peerHost: String,
        peerPort: Int,
        entry: RemoteFileEntry,
        sessionToken: String?,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val existing = getCachedFileIfPresent(peerId, entry)
        if (existing != null) {
            onProgress(1f)
            return@withContext Result.success(existing)
        }
        if (peerHost.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Connect over Wi-Fi or Wi-Fi Direct to live-view this file"))
        }

        val targetFile = File(cacheRoot, buildCacheKey(peerId, entry))
        val partFile = File(cacheRoot, "${targetFile.name}.part")
        runCatching {
            if (!cacheRoot.exists()) cacheRoot.mkdirs()
            val tlsFactory = HybridTransportService.activeRouter
                ?.deviceTlsKeystore
                ?.buildMutualTlsContext()
                ?.socketFactory
            val scheme = if (tlsFactory != null) "https" else "http"
            val url = if (entry.sealedResourceToken.isNotBlank()) {
                val encId = URLEncoder.encode(entry.sealedResourceToken, StandardCharsets.UTF_8.name())
                URL("$scheme://$peerHost:$peerPort/api/resource?id=$encId")
            } else {
                val encPath = URLEncoder.encode(entry.path, StandardCharsets.UTF_8.name())
                URL("$scheme://$peerHost:$peerPort/api/stream?path=$encPath")
            }

            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 20_000
                if (this is HttpsURLConnection && tlsFactory != null) {
                    sslSocketFactory = tlsFactory
                    hostnameVerifier = HostnameVerifier { _, _ -> true }
                }
                if (!sessionToken.isNullOrBlank()) {
                    setRequestProperty("X-Bridge-Token", sessionToken)
                }
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Remote preview unavailable (HTTP $code)")
                }
                val expectedTotal = conn.contentLengthLong.takeIf { it > 0L } ?: entry.sizeBytes.coerceAtLeast(1L)
                var copied = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copied += read
                            onProgress((copied.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 0.99f))
                        }
                        output.flush()
                    }
                }
                if (copied <= 0L) {
                    partFile.delete()
                    throw IllegalStateException("Empty preview response")
                }
            } finally {
                conn.disconnect()
            }

            cacheMutex.withLock {
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                targetFile.setLastModified(System.currentTimeMillis())
                evictLruLocked()
            }
            onProgress(1f)
            targetFile
        }.onFailure {
            runCatching { partFile.delete() }
        }
    }

    /**
     * Copies an already-cached preview file straight into `Downloads/Bridge` with zero network traffic.
     */
    suspend fun saveCachedFileToDownloads(
        cachedFile: File,
        displayName: String
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(cachedFile.exists() && cachedFile.isFile) { "Cached file no longer available" }
            val safeName = OfflineFileTransferQueue.sanitizeFileName(displayName)
            val dlDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).apply { mkdirs() }
            val dest = resolveUniqueDestination(dlDir, safeName)
            cachedFile.copyTo(dest, overwrite = false)
            MediaScannerConnection.scanFile(appContext, arrayOf(dest.absolutePath), null, null)
            dest
        }
    }

    /**
     * If Media3's [SimpleCache] already holds 100% of [streamUrl], copies the media straight
     * into `Downloads/Bridge` with zero network re-transfer; returns null if not completely cached.
     */
    @OptIn(UnstableApi::class)
    suspend fun exportCachedMediaStreamToDownloads(
        streamUrl: String,
        displayName: String
    ): Result<File?> = withContext(Dispatchers.IO) {
        runCatching {
            if (streamUrl.isBlank()) return@runCatching null
            val cache = getOrCreateMediaSimpleCache(appContext) ?: return@runCatching null
            val uri = Uri.parse(streamUrl)
            val cacheKey = uri.toString()
            val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
            if (contentLength <= 0L || !cache.isCached(cacheKey, 0L, contentLength)) {
                return@runCatching null
            }
            val safeName = OfflineFileTransferQueue.sanitizeFileName(displayName)
            val dlDir = RemoteFileAndStreamServer.defaultDownloadsDirectory(appContext).apply { mkdirs() }
            val dest = resolveUniqueDestination(dlDir, safeName)
            val cacheDataSource = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(null)
                .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
                .createDataSource()
            try {
                cacheDataSource.open(DataSpec(uri))
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = cacheDataSource.read(buf, 0, buf.size)
                        if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                throw t
            } finally {
                runCatching { cacheDataSource.close() }
            }
            MediaScannerConnection.scanFile(appContext, arrayOf(dest.absolutePath), null, null)
            dest
        }
    }

    fun cacheSizeBytes(): Long {
        val fileCacheBytes = if (!cacheRoot.exists()) {
            0L
        } else {
            cacheRoot.listFiles()
                ?.filter { it.isFile }
                ?.sumOf { it.length() }
                ?: 0L
        }
        return fileCacheBytes + mediaCacheSizeBytes(appContext)
    }

    fun cachedFileCount(): Int {
        val fileCount = if (!cacheRoot.exists()) {
            0
        } else {
            cacheRoot.listFiles()?.count { it.isFile && !it.name.endsWith(".part") } ?: 0
        }
        return fileCount + mediaCachedKeyCount()
    }

    suspend fun clearAllCache(): Long = withContext(Dispatchers.IO) {
        cacheMutex.withLock {
            val freed = cacheSizeBytes()
            cacheRoot.listFiles()?.forEach { runCatching { it.delete() } }
            clearMediaSimpleCache(appContext)
            freed
        }
    }

    private fun evictLruLocked() {
        val files = cacheRoot.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        for (file in files) {
            if (total <= maxCacheBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }

    private fun resolveUniqueDestination(dir: File, fileName: String): File {
        val initial = File(dir, fileName)
        if (!initial.exists()) return initial
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 1
        while (true) {
            val candidate = File(dir, "$base ($counter)$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
    }

    companion object {
        const val CACHE_DIR_NAME = "remote_preview_cache"
        const val MEDIA_CACHE_DIR_NAME = "remote_media_stream_cache"
        const val DEFAULT_MAX_CACHE_BYTES = 200L * 1024L * 1024L // 200 MB LRU cap
        const val DEFAULT_MEDIA_CACHE_BYTES = 200L * 1024L * 1024L // 200 MB Media3 SimpleCache LRU cap

        private val mediaCacheLock = Any()

        @Volatile
        private var mediaSimpleCache: SimpleCache? = null

        @OptIn(UnstableApi::class)
        fun getOrCreateMediaSimpleCache(
            context: Context,
            maxBytes: Long = DEFAULT_MEDIA_CACHE_BYTES
        ): SimpleCache? {
            mediaSimpleCache?.let { return it }
            return synchronized(mediaCacheLock) {
                mediaSimpleCache?.let { return@synchronized it }
                runCatching {
                    val appCtx = context.applicationContext
                    val dir = File(appCtx.cacheDir, MEDIA_CACHE_DIR_NAME).apply { mkdirs() }
                    val evictor = LeastRecentlyUsedCacheEvictor(maxBytes)
                    val dbProvider = StandaloneDatabaseProvider(appCtx)
                    SimpleCache(dir, evictor, dbProvider).also { mediaSimpleCache = it }
                }.getOrNull()
            }
        }

        @OptIn(UnstableApi::class)
        fun mediaCacheSizeBytes(context: Context): Long {
            synchronized(mediaCacheLock) {
                mediaSimpleCache?.let { return runCatching { it.cacheSpace }.getOrDefault(0L) }
            }
            val dir = File(context.applicationContext.cacheDir, MEDIA_CACHE_DIR_NAME)
            return if (dir.exists()) directorySizeBytes(dir) else 0L
        }

        @OptIn(UnstableApi::class)
        fun mediaCachedKeyCount(): Int {
            synchronized(mediaCacheLock) {
                return mediaSimpleCache?.let { runCatching { it.keys.size }.getOrDefault(0) } ?: 0
            }
        }

        @OptIn(UnstableApi::class)
        fun clearMediaSimpleCache(context: Context) {
            synchronized(mediaCacheLock) {
                val active = mediaSimpleCache
                if (active != null) {
                    runCatching {
                        active.keys.toList().forEach { key ->
                            runCatching { active.removeResource(key) }
                        }
                    }
                    return
                }
            }
            val dir = File(context.applicationContext.cacheDir, MEDIA_CACHE_DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
            }
        }

        @OptIn(UnstableApi::class)
        fun releaseMediaSimpleCacheForTests() {
            synchronized(mediaCacheLock) {
                runCatching { mediaSimpleCache?.release() }
                mediaSimpleCache = null
            }
        }

        private fun directorySizeBytes(root: File): Long {
            var total = 0L
            root.listFiles()?.forEach { child ->
                total += if (child.isDirectory) directorySizeBytes(child) else child.length()
            }
            return total
        }

        fun isImageEntry(entry: RemoteFileEntry): Boolean {
            if (entry.isDirectory) return false
            val lower = entry.name.lowercase()
            return entry.mimeType.startsWith("image/") ||
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") || lower.endsWith(".webp") ||
                lower.endsWith(".gif") || lower.endsWith(".bmp") ||
                lower.endsWith(".heic")
        }

        fun isPdfEntry(entry: RemoteFileEntry): Boolean {
            if (entry.isDirectory) return false
            return entry.mimeType.equals("application/pdf", ignoreCase = true) ||
                entry.name.lowercase().endsWith(".pdf")
        }

        fun isTextOrCodeEntry(entry: RemoteFileEntry): Boolean {
            if (entry.isDirectory) return false
            val ext = entry.name.substringAfterLast('.', "").lowercase()
            return entry.mimeType.startsWith("text/") ||
                entry.mimeType == "application/json" ||
                entry.mimeType == "application/xml" ||
                ext in TEXT_EXTENSIONS
        }

        fun isMediaStreamEntry(entry: RemoteFileEntry): Boolean {
            if (entry.isDirectory) return false
            val lower = entry.name.lowercase()
            return entry.mimeType.startsWith("video/") ||
                entry.mimeType.startsWith("audio/") ||
                lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ||
                lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".wav") ||
                lower.endsWith(".m4a") || lower.endsWith(".ogg")
        }

        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "markdown", "json", "xml", "log", "csv",
            "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx",
            "html", "css", "yaml", "yml", "toml", "ini", "cfg",
            "properties", "sh", "gradle", "sql", "c", "cpp", "h"
        )
    }
}
