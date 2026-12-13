package com.omni.bridge.files

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size
import android.webkit.MimeTypeMap
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.security.ResourceKind
import com.omni.bridge.security.ResourceTokenSealer
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Categorized media bucket filter for remote and local file indexing.
 */
enum class MediaBucketFilter(val label: String) {
    ALL("All Files"),
    IMAGES("Images"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    DOCUMENTS("Documents")
}

data class MediaStoreResolvedItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long
)

/**
 * Indexed MediaStore Files & Buckets Engine with XChaCha20-Poly1305 ResourceTokenSealer.
 * Supports Android 8.0/8.1 (SDK 26..27) and Android 9..15 (SDK 28..35).
 */
class OmniMediaStoreIndexEngine(
    private val context: Context
) {
    companion object {
        private const val TAG = "OmniMediaStoreEngine"
        private val DOCUMENT_EXTENSIONS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "txt", "md", "csv", "json", "xml", "zip", "rar", "7z", "apk"
        )
    }

    /**
     * Returns a fast revision fingerprint of MediaStore + external storage so peers can skip
     * redundant re-indexing when no media has changed.
     */
    fun getMediaStoreRevision(): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val version = MediaStore.getVersion(context)
                val gen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    0L
                }
                "$version:$gen"
            } else {
                // Android 8.0..9 (SDK 26..28) fallback revision stamp
                val root = Environment.getExternalStorageDirectory()
                "legacy:${root.lastModified()}:${root.freeSpace / (1024 * 1024)}"
            }
        }.getOrDefault("rev:0")
    }

    /**
     * Lists directory entries enriched with batch child counts (for subfolders) and
     * XChaCha20-Poly1305 sealed resource tokens for files and thumbnails.
     */
    fun listDirectoryWithChildCounts(
        directoryPath: String,
        bucketFilter: MediaBucketFilter = MediaBucketFilter.ALL,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken
    ): List<RemoteFileEntry> {
        if (bucketFilter != MediaBucketFilter.ALL) {
            return queryMediaBucketEntries(
                bucketFilter = bucketFilter,
                sessionSecret = sessionSecret,
                limit = 220
            )
        }

        val rootDir = Environment.getExternalStorageDirectory()
        val resolvedDir = when {
            directoryPath.isBlank() || directoryPath == "/" -> rootDir
            directoryPath.startsWith(rootDir.absolutePath) -> File(directoryPath)
            else -> File(rootDir, directoryPath.removePrefix("/"))
        }

        if (!resolvedDir.exists() || !resolvedDir.isDirectory) return emptyList()
        val children = resolvedDir.listFiles().orEmpty()

        return children
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
            .map { file ->
                val isDir = file.isDirectory
                val mime = if (isDir) "inode/directory" else resolveMimeType(file)
                val childCount = if (isDir) {
                    runCatching { file.list()?.size ?: 0 }.getOrDefault(0)
                } else {
                    0
                }
                val sealedFileToken = ResourceTokenSealer.sealResource(
                    sessionSecret = sessionSecret,
                    kind = ResourceKind.FILE,
                    targetPathOrUri = file.absolutePath,
                    mimeType = mime
                )
                val isThumbCapable = !isDir && (mime.startsWith("image/") || mime.startsWith("video/"))
                val sealedThumbToken = if (isThumbCapable) {
                    ResourceTokenSealer.sealResource(
                        sessionSecret = sessionSecret,
                        kind = ResourceKind.THUMBNAIL,
                        targetPathOrUri = file.absolutePath,
                        mimeType = "image/jpeg"
                    )
                } else {
                    ""
                }

                RemoteFileEntry(
                    name = file.name,
                    path = file.absolutePath,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else file.length(),
                    lastModified = file.lastModified(),
                    mimeType = mime,
                    childCount = childCount,
                    bucketName = file.parentFile?.name ?: "Storage",
                    sealedResourceToken = sealedFileToken,
                    sealedThumbnailToken = sealedThumbToken
                )
            }
    }

    /**
     * Queries indexed MediaStore buckets (IMAGES, VIDEOS, AUDIO, DOCUMENTS) across the entire device.
     */
    @Suppress("DEPRECATION")
    fun queryMediaBucketEntries(
        bucketFilter: MediaBucketFilter,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken,
        limit: Int = 220
    ): List<RemoteFileEntry> {
        val entries = mutableListOf<RemoteFileEntry>()
        val filesUri = MediaStore.Files.getContentUri("external")

        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.RELATIVE_PATH,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
        } else {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.MEDIA_TYPE
            )
        }

        val selection: String? = when (bucketFilter) {
            MediaBucketFilter.IMAGES ->
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}"
            MediaBucketFilter.VIDEOS ->
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}"
            MediaBucketFilter.AUDIO ->
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO}"
            MediaBucketFilter.DOCUMENTS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    "(${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_DOCUMENT} OR " +
                        "${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'application/%' OR " +
                        "${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'text/%')"
                } else {
                    "(${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'application/%' OR " +
                        "${MediaStore.Files.FileColumns.MIME_TYPE} LIKE 'text/%')"
                }
            }
            MediaBucketFilter.ALL -> null
        }

        runCatching {
            context.contentResolver.query(
                filesUri,
                projection,
                selection,
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
                } else -1
                val sizeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val dateIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                val typeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)

                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val dataPath = (if (dataIdx >= 0) cursor.getString(dataIdx) else null)?.trim().orEmpty()
                    val relPath = (if (relIdx >= 0) cursor.getString(relIdx) else null)?.trim()?.replace('\\', '/').orEmpty()
                    val mediaType = if (typeIdx >= 0) cursor.getInt(typeIdx) else MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                    val baseUri = when (mediaType) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        else -> filesUri
                    }
                    val contentUriStr = if (id >= 0L) ContentUris.withAppendedId(baseUri, id).toString() else ""
                    val targetRef = contentUriStr.ifBlank { dataPath }
                    if (targetRef.isBlank()) continue

                    val file = dataPath.takeIf { it.isNotBlank() }?.let { File(it) }
                    if (file?.isDirectory == true) continue
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else (file?.length() ?: 0L)
                    if (size <= 0L && (file == null || !file.exists()) && contentUriStr.isBlank()) continue

                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.takeIf { it.isNotBlank() }
                        ?: file?.name
                        ?: "item_$id"
                    val modifiedSec = if (dateIdx >= 0) cursor.getLong(dateIdx) else ((file?.lastModified() ?: 0L) / 1000L)
                    val mime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)?.takeIf { it.isNotBlank() }
                        ?: resolveMimeType(File(name))

                    if (bucketFilter == MediaBucketFilter.DOCUMENTS) {
                        val ext = name.substringAfterLast('.', "").lowercase()
                        if (ext !in DOCUMENT_EXTENSIONS && !mime.startsWith("application/pdf") && !mime.startsWith("text/")) {
                            continue
                        }
                    }

                    val sealedFileToken = ResourceTokenSealer.sealResource(
                        sessionSecret = sessionSecret,
                        kind = ResourceKind.FILE,
                        targetPathOrUri = targetRef,
                        mimeType = mime
                    )
                    val isThumbCapable = mime.startsWith("image/") || mime.startsWith("video/")
                    val sealedThumbToken = if (isThumbCapable) {
                        ResourceTokenSealer.sealResource(
                            sessionSecret = sessionSecret,
                            kind = ResourceKind.THUMBNAIL,
                            targetPathOrUri = targetRef,
                            mimeType = "image/jpeg"
                        )
                    } else {
                        ""
                    }

                    val bucketLabel = relPath.trim('/').substringAfterLast('/', "").ifBlank {
                        file?.parentFile?.name ?: bucketFilter.label
                    }

                    entries.add(
                        RemoteFileEntry(
                            name = name,
                            path = targetRef,
                            isDirectory = false,
                            sizeBytes = size,
                            lastModified = modifiedSec * 1000L,
                            mimeType = mime,
                            childCount = 0,
                            bucketName = bucketLabel,
                            sealedResourceToken = sealedFileToken,
                            sealedThumbnailToken = sealedThumbToken
                        )
                    )
                    count++
                }
            }
        }.onFailure {
            Log.w(TAG, "queryMediaBucketEntries fallback to filesystem scan: ${it.message}")
        }

        // Fallback filesystem scan if MediaStore returned empty (e.g. emulator or unindexed volume)
        if (entries.isEmpty()) {
            val root = Environment.getExternalStorageDirectory()
            scanBucketFromFilesystem(root, bucketFilter, sessionSecret, entries, maxDepth = 8, limit = limit)
        }

        return entries
    }

    /**
     * Queries MediaStore for files and immediate subdirectories inside a specific directory
     * (e.g., Download, DCIM, Pictures, Documents, Movies, Music, or nested subfolders) so
     * remote folder browsing never shows an empty folder when Scoped Storage restricts File.listFiles().
     */
    @Suppress("DEPRECATION")
    fun queryDirectoryFallbackEntries(
        directoryFile: File,
        rootDir: File,
        sessionSecret: String = ResourceTokenSealer.runtimeFallbackSecretToken,
        compactForBluetooth: Boolean = false,
        limit: Int = 350
    ): List<RemoteFileEntry> {
        val dirCanon = runCatching { directoryFile.canonicalPath }.getOrDefault(directoryFile.absolutePath).trimEnd('/')
        val rootCanon = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath).trimEnd('/')
        val relDir = if (dirCanon == rootCanon) "" else dirCanon.removePrefix("$rootCanon/").trim('/')

        val directFiles = LinkedHashMap<String, RemoteFileEntry>()
        val discoveredSubdirCounts = LinkedHashMap<String, Int>()
        val discoveredSubdirModified = LinkedHashMap<String, Long>()

        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.RELATIVE_PATH,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE
            )
        } else {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE
            )
        }

        val selection: String
        val selectionArgs: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && relDir.isNotEmpty()) {
            selection = "(${MediaStore.Files.FileColumns.DATA} LIKE ? OR ${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.Files.FileColumns.RELATIVE_PATH} = ?)"
            selectionArgs = arrayOf("$dirCanon/%", "$relDir/%", "$relDir/")
        } else {
            selection = "${MediaStore.Files.FileColumns.DATA} LIKE ?"
            selectionArgs = arrayOf("$dirCanon/%")
        }

        runCatching {
            context.contentResolver.query(
                filesUri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val relIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
                } else -1
                val sizeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val dateIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)

                while (cursor.moveToNext() && directFiles.size < limit) {
                    val dataPath = (if (dataIdx >= 0) cursor.getString(dataIdx) else null)?.trim().orEmpty()
                    val displayName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim().orEmpty()
                    val relPathCol = (if (relIdx >= 0) cursor.getString(relIdx) else null)?.trim()?.replace('\\', '/').orEmpty()

                    val subPathInsideDir: String = when {
                        dataPath.startsWith("$dirCanon/") ->
                            dataPath.removePrefix("$dirCanon/").trimStart('/')
                        relPathCol.isNotEmpty() && displayName.isNotEmpty() -> {
                            val fullRel = "${relPathCol.trim('/')}/$displayName".trimStart('/')
                            if (relDir.isEmpty()) fullRel
                            else if (fullRel.startsWith("$relDir/", ignoreCase = true)) fullRel.substring(relDir.length + 1).trimStart('/')
                            else ""
                        }
                        else -> ""
                    }
                    if (subPathInsideDir.isBlank()) continue

                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modifiedMs = (if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L) * 1000L

                    if ('/' in subPathInsideDir) {
                        val childFolder = subPathInsideDir.substringBefore('/').trim()
                        if (childFolder.isNotEmpty() && !childFolder.startsWith(".")) {
                            discoveredSubdirCounts[childFolder] = (discoveredSubdirCounts[childFolder] ?: 0) + 1
                            val prevMod = discoveredSubdirModified[childFolder] ?: 0L
                            if (modifiedMs > prevMod) discoveredSubdirModified[childFolder] = modifiedMs
                        }
                    } else {
                        val fileObj = if (dataPath.isNotBlank()) File(dataPath) else File(directoryFile, subPathInsideDir)
                        if (fileObj.isDirectory) {
                            val folderName = fileObj.name
                            if (folderName.isNotEmpty() && !folderName.startsWith(".")) {
                                discoveredSubdirCounts[folderName] = (discoveredSubdirCounts[folderName] ?: 0)
                            }
                            continue
                        }
                        val effectiveSize = if (size > 0L) size else fileObj.length()
                        if (!fileObj.exists() && effectiveSize <= 0L) continue
                        val fileName = displayName.ifBlank { fileObj.name }
                        val relToRoot = if (relDir.isEmpty()) fileName else "$relDir/$fileName"
                        val mime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)?.takeIf { it.isNotBlank() }
                            ?: resolveMimeType(fileObj)
                        val sealedRes = if (compactForBluetooth) "" else ResourceTokenSealer.sealResource(
                            sessionSecret = sessionSecret,
                            kind = ResourceKind.FILE,
                            targetPathOrUri = relToRoot,
                            mimeType = mime
                        )
                        val sealedThumb = if (!compactForBluetooth && (mime.startsWith("image/") || mime.startsWith("video/"))) {
                            ResourceTokenSealer.sealResource(
                                sessionSecret = sessionSecret,
                                kind = ResourceKind.THUMBNAIL,
                                targetPathOrUri = relToRoot,
                                mimeType = "image/webp"
                            )
                        } else ""

                        directFiles.putIfAbsent(
                            relToRoot,
                            RemoteFileEntry(
                                name = fileName,
                                path = relToRoot,
                                isDirectory = false,
                                sizeBytes = effectiveSize,
                                lastModified = if (modifiedMs > 0L) modifiedMs else fileObj.lastModified(),
                                mimeType = mime,
                                childCount = 0,
                                bucketName = directoryFile.name.ifBlank { "Storage" },
                                sealedResourceToken = sealedRes,
                                sealedThumbnailToken = sealedThumb
                            )
                        )
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "queryDirectoryFallbackEntries warning for $dirCanon: ${it.message}")
        }

        val subdirEntries = discoveredSubdirCounts.entries.map { (folderName, count) ->
            val relToRoot = if (relDir.isEmpty()) folderName else "$relDir/$folderName"
            val sealedRes = if (compactForBluetooth) "" else ResourceTokenSealer.sealResource(
                sessionSecret = sessionSecret,
                kind = ResourceKind.FILE,
                targetPathOrUri = relToRoot,
                mimeType = "inode/directory"
            )
            RemoteFileEntry(
                name = folderName,
                path = relToRoot,
                isDirectory = true,
                sizeBytes = 0L,
                lastModified = discoveredSubdirModified[folderName] ?: 0L,
                mimeType = "inode/directory",
                childCount = count,
                bucketName = directoryFile.name.ifBlank { "Storage" },
                sealedResourceToken = sealedRes,
                sealedThumbnailToken = ""
            )
        }.sortedBy { it.name.lowercase() }

        return subdirEntries + directFiles.values
    }

    private fun scanBucketFromFilesystem(
        dir: File,
        filter: MediaBucketFilter,
        sessionSecret: String,
        out: MutableList<RemoteFileEntry>,
        maxDepth: Int,
        limit: Int
    ) {
        if (maxDepth < 0 || out.size >= limit || !dir.exists() || !dir.isDirectory) return
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (out.size >= limit) return
            if (file.name.startsWith(".")) continue
            if (file.isDirectory) {
                scanBucketFromFilesystem(file, filter, sessionSecret, out, maxDepth - 1, limit)
            } else {
                val mime = resolveMimeType(file)
                val matches = when (filter) {
                    MediaBucketFilter.ALL -> true
                    MediaBucketFilter.IMAGES -> mime.startsWith("image/")
                    MediaBucketFilter.VIDEOS -> mime.startsWith("video/")
                    MediaBucketFilter.AUDIO -> mime.startsWith("audio/")
                    MediaBucketFilter.DOCUMENTS -> file.extension.lowercase() in DOCUMENT_EXTENSIONS || mime.startsWith("text/")
                }
                if (matches) {
                    val sealedFileToken = ResourceTokenSealer.sealResource(
                        sessionSecret = sessionSecret,
                        kind = ResourceKind.FILE,
                        targetPathOrUri = file.absolutePath,
                        mimeType = mime
                    )
                    val isThumb = mime.startsWith("image/") || mime.startsWith("video/")
                    val sealedThumbToken = if (isThumb) {
                        ResourceTokenSealer.sealResource(
                            sessionSecret = sessionSecret,
                            kind = ResourceKind.THUMBNAIL,
                            targetPathOrUri = file.absolutePath,
                            mimeType = "image/jpeg"
                        )
                    } else {
                        ""
                    }
                    out.add(
                        RemoteFileEntry(
                            name = file.name,
                            path = file.absolutePath,
                            isDirectory = false,
                            sizeBytes = file.length(),
                            lastModified = file.lastModified(),
                            mimeType = mime,
                            childCount = 0,
                            bucketName = file.parentFile?.name ?: filter.label,
                            sealedResourceToken = sealedFileToken,
                            sealedThumbnailToken = sealedThumbToken
                        )
                    )
                }
            }
        }
    }

    /**
     * Generates a compressed JPEG thumbnail across Android 8.0..15 (SDK 26..35)
     * for images and videos referenced either by file path or content:// URI.
     */
    @Suppress("DEPRECATION")
    fun loadThumbnailJpegBytes(
        pathOrUri: String,
        maxDimension: Int = 256
    ): ByteArray? {
        return runCatching {
            val bitmap: Bitmap? = if (pathOrUri.startsWith("content://")) {
                val uri = Uri.parse(pathOrUri)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(uri, Size(maxDimension, maxDimension), null)
                } else {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }
            } else {
                val file = File(pathOrUri)
                if (!file.exists() || !file.isFile) return null
                val mime = resolveMimeType(file)
                if (mime.startsWith("video/")) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ThumbnailUtils.createVideoThumbnail(file, Size(maxDimension, maxDimension), null)
                    } else {
                        ThumbnailUtils.createVideoThumbnail(
                            file.absolutePath,
                            MediaStore.Video.Thumbnails.MINI_KIND
                        )
                    }
                } else if (mime.startsWith("image/")) {
                    decodeSampledBitmapFromFile(file, maxDimension, maxDimension)
                } else {
                    null
                }
            }

            bitmap?.let { bmp ->
                try {
                    val out = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    out.toByteArray()
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }.onFailure {
            Log.w(TAG, "loadThumbnailJpegBytes error for $pathOrUri: ${it.message}")
        }.getOrNull()
    }

    private fun decodeSampledBitmapFromFile(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        var inSampleSize = 1
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    fun resolveMimeType(file: File): String {
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "mkv" -> "video/x-matroska"
            "flac" -> "audio/flac"
            "opus" -> "audio/opus"
            "json" -> "application/json"
            "md", "txt", "log" -> "text/plain"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    /**
     * Resolves a path (relative to rootDir / external storage, or absolute) or content:// URI
     * into a readable MediaStore content URI when direct java.io.File reads are blocked by Scoped Storage.
     */
    @Suppress("DEPRECATION")
    fun resolveMediaStoreItem(rootDir: File, rawPathOrUri: String?): MediaStoreResolvedItem? {
        val clean = rawPathOrUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.startsWith("content://")) {
            val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return null
            return runCatching {
                var name = uri.lastPathSegment ?: "shared_file"
                var size = -1L
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0) c.getString(nIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                        if (sIdx >= 0) size = c.getLong(sIdx)
                    }
                }
                val mime = context.contentResolver.getType(uri) ?: resolveMimeType(File(name))
                MediaStoreResolvedItem(uri = uri, displayName = name, mimeType = mime, sizeBytes = size)
            }.getOrNull()
        }

        val extRootCanon = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
        val rootCanon = runCatching { rootDir.canonicalFile }.getOrDefault(rootDir.absoluteFile)
        val allowedRoots = listOfNotNull(rootCanon, extRootCanon).distinctBy { it.absolutePath }

        val candidateFiles = buildList {
            val rawFile = File(clean)
            if (rawFile.isAbsolute) {
                add(rawFile)
            } else {
                add(File(rootCanon, clean.removePrefix("/")))
                if (extRootCanon != null && extRootCanon.absolutePath != rootCanon.absolutePath) {
                    add(File(extRootCanon, clean.removePrefix("/")))
                }
            }
        }.mapNotNull { cand ->
            runCatching { cand.canonicalFile }.getOrNull()
        }.filter { canon ->
            allowedRoots.any { allowed ->
                canon.path == allowed.path || canon.path.startsWith(allowed.path + File.separator)
            }
        }

        val dataPaths = candidateFiles.map { it.absolutePath }.distinct()
        if (dataPaths.isEmpty()) return null

        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.RELATIVE_PATH
            )
        } else {
            arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.Files.FileColumns.DATA
            )
        }

        // 1. Exact DATA path match
        val dataPlaceholders = dataPaths.joinToString(",") { "?" }
        querySingleMediaStoreItem(
            filesUri = filesUri,
            projection = projection,
            selection = "${MediaStore.Files.FileColumns.DATA} IN ($dataPlaceholders)",
            selectionArgs = dataPaths.toTypedArray()
        )?.let { return it }

        // 2. Scoped Storage API 29+ RELATIVE_PATH + DISPLAY_NAME match
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPairs = buildList {
                candidateFiles.forEach { cf ->
                    if (extRootCanon != null && cf.path.startsWith(extRootCanon.path + File.separator)) {
                        val relToExt = cf.relativeTo(extRootCanon).path.replace('\\', '/').trim('/')
                        val name = relToExt.substringAfterLast('/', relToExt)
                        val parentRel = relToExt.substringBeforeLast('/', "").trim('/')
                        if (name.isNotBlank()) {
                            add((if (parentRel.isEmpty()) "" else "$parentRel/") to name)
                            if (parentRel.isNotEmpty()) add(parentRel to name)
                        }
                    }
                }
                val cleanNoSlash = clean.replace('\\', '/').trim('/')
                if (cleanNoSlash.isNotEmpty() && !cleanNoSlash.startsWith("storage/") && !cleanNoSlash.startsWith("sdcard/")) {
                    val name = cleanNoSlash.substringAfterLast('/', cleanNoSlash)
                    val parentRel = cleanNoSlash.substringBeforeLast('/', "").trim('/')
                    if (name.isNotBlank()) {
                        add((if (parentRel.isEmpty()) "" else "$parentRel/") to name)
                        if (parentRel.isNotEmpty()) add(parentRel to name)
                    }
                }
            }.distinct()

            for ((relDir, displayName) in relPairs) {
                querySingleMediaStoreItem(
                    filesUri = filesUri,
                    projection = projection,
                    selection = "${MediaStore.Files.FileColumns.RELATIVE_PATH} = ? AND ${MediaStore.Files.FileColumns.DISPLAY_NAME} = ?",
                    selectionArgs = arrayOf(relDir, displayName)
                )?.let { return it }
            }
        }

        return null
    }

    private fun querySingleMediaStoreItem(
        filesUri: Uri,
        projection: Array<String>,
        selection: String,
        selectionArgs: Array<String>
    ): MediaStoreResolvedItem? {
        return runCatching {
            context.contentResolver.query(
                filesUri,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val idIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val typeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                if (idIdx < 0) return@use null

                val id = cursor.getLong(idIdx)
                val mediaType = if (typeIdx >= 0) cursor.getInt(typeIdx) else MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
                val baseUri = when (mediaType) {
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    else -> filesUri
                }
                val itemUri = ContentUris.withAppendedId(baseUri, id)
                val displayName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                    ?.takeIf { it.isNotBlank() }
                    ?: "file_$id"
                val mimeType = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)
                    ?.takeIf { it.isNotBlank() }
                    ?: context.contentResolver.getType(itemUri)
                    ?: resolveMimeType(File(displayName))
                val sizeBytes = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else -1L
                MediaStoreResolvedItem(
                    uri = itemUri,
                    displayName = displayName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes
                )
            }
        }.getOrNull()
    }
}
