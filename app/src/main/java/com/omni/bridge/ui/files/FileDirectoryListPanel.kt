package com.omni.bridge.ui.files

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.HybridTransportService
import com.omni.bridge.R
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.files.RemotePreviewCacheManager
import com.omni.bridge.ui.MediaBucketFilterRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

private object RemoteThumbnailMemoryCache {
    val lru = LruCache<String, ImageBitmap>(100)
    val fetchSemaphore = Semaphore(4)

    fun decodeDownsampledBytes(bytes: ByteArray, maxDimPx: Int = 180): ImageBitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxDimPx * 2 || (h / sample) > maxDimPx * 2) sample *= 2
        if ((w / sample) > maxDimPx || (h / sample) > maxDimPx) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample.coerceAtLeast(1)
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
}

@Composable
fun UnifiedFilterAndFolderStrip(
    activeBucketFilter: MediaBucketFilter,
    currentPath: String,
    fileSortMode: String,
    isGridView: Boolean,
    itemCount: Int,
    onSelectBucketFilter: (MediaBucketFilter) -> Unit,
    onOpenDirectory: (String) -> Unit,
    onSelectSortMode: (String) -> Unit,
    onToggleGridView: () -> Unit
) {
    val quickFolders = remember {
        listOf(
            "Root" to "",
            "Download" to "Download",
            "DCIM" to "DCIM",
            "Pictures" to "Pictures",
            "Documents" to "Documents",
            "Movies" to "Movies",
            "Music" to "Music"
        )
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("files_unified_filter_folder_strip")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MediaBucketFilterRow(
                selectedFilter = activeBucketFilter,
                onSelectFilter = onSelectBucketFilter
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                quickFolders.forEach { (label, folderPath) ->
                    val isSelected = activeBucketFilter == MediaBucketFilter.ALL &&
                        currentPath.equals(folderPath, ignoreCase = true)
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable {
                                if (activeBucketFilter != MediaBucketFilter.ALL) {
                                    onSelectBucketFilter(MediaBucketFilter.ALL)
                                }
                                onOpenDirectory(folderPath)
                            }
                            .testTag("quick_folder_${label.lowercase()}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_swap_vert),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    listOf("NAME" to "Name", "NEWEST" to "Newest", "LARGEST" to "Largest").forEach { (mode, label) ->
                        val active = fileSortMode == mode
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            modifier = Modifier
                                .clickable { onSelectSortMode(mode) }
                                .testTag("files_sort_${mode.lowercase()}")
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "$itemCount items",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                    IconButton(
                        onClick = onToggleGridView,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("files_view_mode_toggle")
                    ) {
                        Icon(
                            painter = if (isGridView) painterResource(R.drawable.ic_view_list) else painterResource(R.drawable.ic_grid_view),
                            contentDescription = if (isGridView) "Switch to List View" else "Switch to Grid View",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun CleanFilesToolbarAndBreadcrumbsCard(
    currentPath: String,
    freeSpaceBytes: Long,
    totalSpaceBytes: Long,
    peerLabel: String,
    onOpenDirectory: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onRefreshDirectory: () -> Unit,
    onRequestUploadFile: () -> Unit
) {
    val breadcrumbs = remember(currentPath) { buildFileBreadcrumbs(currentPath) }
    val usedFraction = remember(freeSpaceBytes, totalSpaceBytes) {
        if (totalSpaceBytes <= 0L) 0.25f
        else ((totalSpaceBytes - freeSpaceBytes).toFloat() / totalSpaceBytes.toFloat()).coerceIn(0.05f, 0.98f)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("file_explorer_toolbar_card"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                breadcrumbs.forEachIndexed { index, (label, path) ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (index == breadcrumbs.lastIndex) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenDirectory(path) }
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (index == breadcrumbs.lastIndex) FontWeight.Bold else FontWeight.Medium,
                            color = if (index == breadcrumbs.lastIndex) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                    if (index < breadcrumbs.lastIndex) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_storage),
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "${formatFileSizeBytes(freeSpaceBytes)} free · $peerLabel",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        modifier = Modifier
                            .fillMaxWidth(0.85f)
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp))
                    )
                }

                val canNavigateUp = currentPath.trim('/').isNotBlank()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    AnimatedVisibility(
                        visible = canNavigateUp,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        IconButton(
                            onClick = onNavigateUp,
                            modifier = Modifier.testTag("file_nav_up_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_upward),
                                contentDescription = "Up Folder"
                            )
                        }
                    }
                    IconButton(
                        onClick = onRefreshDirectory,
                        modifier = Modifier.testTag("file_refresh_button")
                    ) {
                        Icon(imageVector = Icons.Default.Refresh, contentDescription = "Refresh Folder")
                    }
                    FilledTonalButton(
                        onClick = onRequestUploadFile,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("file_upload_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_upload),
                            contentDescription = "Upload File",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Upload", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
fun rememberRemoteThumbnailBitmap(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?
): ImageBitmap? {
    val isThumbnailSupported = !entry.isDirectory && (
        entry.mimeType.startsWith("image/") ||
            entry.mimeType.startsWith("video/") ||
            RemotePreviewCacheManager.isPdfEntry(entry)
        )

    var thumbnailBitmap by remember(entry.path, peerHost) {
        val key = "${peerHost.orEmpty()}:${entry.path}"
        mutableStateOf(RemoteThumbnailMemoryCache.lru.get(key))
    }

    if (isThumbnailSupported && !peerHost.isNullOrBlank() && thumbnailBitmap == null) {
        LaunchedEffect(entry.path, peerHost, peerPort, sessionToken) {
            val cacheKey = "$peerHost:${entry.path}"
            val cached = synchronized(RemoteThumbnailMemoryCache.lru) {
                RemoteThumbnailMemoryCache.lru.get(cacheKey)
            }
            if (cached != null) {
                thumbnailBitmap = cached
                return@LaunchedEffect
            }
            val loaded = withContext(Dispatchers.IO) {
                RemoteThumbnailMemoryCache.fetchSemaphore.withPermit {
                    synchronized(RemoteThumbnailMemoryCache.lru) {
                        RemoteThumbnailMemoryCache.lru.get(cacheKey)
                    }?.let { return@withPermit it }

                    runCatching {
                        val tlsFactory = HybridTransportService.activeRouter
                            ?.deviceTlsKeystore
                            ?.buildMutualTlsContext()
                            ?.socketFactory
                        val scheme = if (tlsFactory != null) "https" else "http"
                        val url = if (entry.sealedThumbnailToken.isNotBlank()) {
                            val encId = URLEncoder.encode(entry.sealedThumbnailToken, StandardCharsets.UTF_8.name())
                            URL("$scheme://$peerHost:$peerPort/api/resource?id=$encId")
                        } else {
                            val encPath = URLEncoder.encode(entry.path, StandardCharsets.UTF_8.name())
                            URL("$scheme://$peerHost:$peerPort/api/thumbnail?path=$encPath")
                        }
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 2_500
                            readTimeout = 3_500
                            if (this is HttpsURLConnection && tlsFactory != null) {
                                sslSocketFactory = tlsFactory
                                hostnameVerifier = HostnameVerifier { _, _ -> true }
                            }
                            if (!sessionToken.isNullOrBlank()) {
                                setRequestProperty("X-Bridge-Token", sessionToken)
                            }
                        }
                        try {
                            if (conn.responseCode in 200..299) {
                                val bytes = conn.inputStream.use { it.readBytes() }
                                RemoteThumbnailMemoryCache.decodeDownsampledBytes(bytes, maxDimPx = 180)
                            } else null
                        } finally {
                            conn.disconnect()
                        }
                    }.getOrNull()
                }
            }
            if (loaded != null) {
                synchronized(RemoteThumbnailMemoryCache.lru) {
                    RemoteThumbnailMemoryCache.lru.put(cacheKey, loaded)
                }
                thumbnailBitmap = loaded
            }
        }
    }
    return thumbnailBitmap
}

@Composable
fun FileGridEntryCard(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?,
    onOpenFolder: () -> Unit,
    onPlayMedia: () -> Unit,
    onLivePreview: () -> Unit,
    onSelectOtherFile: () -> Unit,
    onDownloadDirect: () -> Unit
) {
    val isStreamableMedia = RemotePreviewCacheManager.isMediaStreamEntry(entry)
    val isLivePreviewable = RemotePreviewCacheManager.isImageEntry(entry) ||
        RemotePreviewCacheManager.isPdfEntry(entry) ||
        RemotePreviewCacheManager.isTextOrCodeEntry(entry)
    val (iconRes, iconBgColor, iconTint) = resolveFileVisuals(entry)
    val thumbnailBitmap = rememberRemoteThumbnailBitmap(entry, peerHost, peerPort, sessionToken)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                when {
                    entry.isDirectory -> onOpenFolder()
                    isStreamableMedia -> onPlayMedia()
                    isLivePreviewable -> onLivePreview()
                    else -> onSelectOtherFile()
                }
            }
            .testTag("file_grid_entry_${entry.name}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = iconBgColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .testTag("file_thumbnail_box_${entry.name}")
            ) {
                if (thumbnailBitmap != null) {
                    Image(
                        bitmap = thumbnailBitmap,
                        contentDescription = "${entry.name} thumbnail",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(iconRes),
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
            }

            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val metaText = when {
                    entry.isDirectory && entry.childCount > 0 -> "${entry.childCount} items"
                    entry.isDirectory -> "Folder"
                    entry.sizeBytes > 0L -> formatFileSizeBytes(entry.sizeBytes)
                    else -> "File"
                }
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
                if (!entry.isDirectory) {
                    IconButton(
                        onClick = if (isStreamableMedia) onPlayMedia else onDownloadDirect,
                        modifier = Modifier
                            .size(32.dp)
                            .testTag("grid_action_file_${entry.name}")
                    ) {
                        Icon(
                            painter = if (isStreamableMedia) rememberVectorPainter(Icons.Default.PlayArrow) else painterResource(R.drawable.ic_download),
                            contentDescription = if (isStreamableMedia) "Stream ${entry.name}" else "Download ${entry.name}",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun FileListEntryRow(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?,
    onOpenFolder: () -> Unit,
    onPlayMedia: () -> Unit,
    onLivePreview: () -> Unit,
    onSelectOtherFile: () -> Unit,
    onDownloadDirect: () -> Unit
) {
    val isStreamableMedia = RemotePreviewCacheManager.isMediaStreamEntry(entry)
    val isLivePreviewable = RemotePreviewCacheManager.isImageEntry(entry) ||
        RemotePreviewCacheManager.isPdfEntry(entry) ||
        RemotePreviewCacheManager.isTextOrCodeEntry(entry)
    val (iconRes, iconBgColor, iconTint) = resolveFileVisuals(entry)
    val thumbnailBitmap = rememberRemoteThumbnailBitmap(entry, peerHost, peerPort, sessionToken)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                when {
                    entry.isDirectory -> onOpenFolder()
                    isStreamableMedia -> onPlayMedia()
                    isLivePreviewable -> onLivePreview()
                    else -> onSelectOtherFile()
                }
            }
            .testTag("file_entry_${entry.name}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = iconBgColor,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .testTag("file_thumbnail_box_${entry.name}")
                ) {
                    if (thumbnailBitmap != null) {
                        Image(
                            bitmap = thumbnailBitmap,
                            contentDescription = "${entry.name} thumbnail",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(iconRes),
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (entry.isDirectory && entry.childCount > 0) {
                        Text(
                            text = "${entry.childCount} items",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    } else if (!entry.isDirectory && entry.sizeBytes > 0L) {
                        Text(
                            text = formatFileSizeBytes(entry.sizeBytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            if (!entry.isDirectory) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isStreamableMedia) {
                        IconButton(
                            onClick = onPlayMedia,
                            modifier = Modifier.testTag("stream_file_${entry.name}")
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Stream ${entry.name}",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    IconButton(
                        onClick = onDownloadDirect,
                        modifier = Modifier.testTag("download_file_${entry.name}")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_download),
                            contentDescription = "Download ${entry.name}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open Folder",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun resolveFileVisuals(entry: RemoteFileEntry): Triple<Int, Color, Color> {
    val lower = entry.name.lowercase(Locale.getDefault())
    val scheme = MaterialTheme.colorScheme
    return when {
        entry.isDirectory -> Triple(R.drawable.ic_folder, scheme.primaryContainer, scheme.onPrimaryContainer)
        entry.mimeType.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ->
            Triple(R.drawable.ic_movie, scheme.tertiaryContainer, scheme.onTertiaryContainer)
        entry.mimeType.startsWith("audio/") || lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".wav") ->
            Triple(R.drawable.ic_audiotrack, scheme.secondaryContainer, scheme.onSecondaryContainer)
        entry.mimeType.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") ->
            Triple(R.drawable.ic_image, scheme.primaryContainer, scheme.onPrimaryContainer)
        lower.endsWith(".pdf") -> Triple(R.drawable.ic_description, scheme.tertiaryContainer, scheme.onTertiaryContainer)
        lower.endsWith(".apk") -> Triple(R.drawable.ic_android, scheme.secondaryContainer, scheme.onSecondaryContainer)
        else -> Triple(R.drawable.ic_insert_drive_file, scheme.surfaceContainerHigh, scheme.onSurfaceVariant)
    }
}

private fun buildFileBreadcrumbs(rawPath: String): List<Pair<String, String>> {
    val clean = rawPath.trim()
    if (clean.isEmpty() || clean == "/") {
        return listOf("Internal Storage" to "/storage/emulated/0")
    }
    val rootPrefix = "/storage/emulated/0"
    if (clean.startsWith(rootPrefix)) {
        val result = mutableListOf("Internal Storage" to rootPrefix)
        val remainder = clean.removePrefix(rootPrefix).trim('/')
        if (remainder.isNotEmpty()) {
            var running = rootPrefix
            remainder.split('/').forEach { segment ->
                running = "$running/$segment"
                result.add(segment to running)
            }
        }
        return result
    }
    val segments = clean.trim('/').split('/').filter { it.isNotBlank() }
    val result = mutableListOf<Pair<String, String>>()
    var running = ""
    segments.forEach { seg ->
        running = "$running/$seg"
        result.add(seg to running)
    }
    return if (result.isEmpty()) listOf("Internal Storage" to clean) else result
}
