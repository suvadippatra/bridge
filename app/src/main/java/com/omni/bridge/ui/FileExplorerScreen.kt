package com.omni.bridge.ui

import com.omni.bridge.HybridTransportService
import com.omni.bridge.R
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.files.FileTransferRecord
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.files.QueuedTransferStatus
import com.omni.bridge.files.TransferDirection
import com.omni.bridge.ui.components.CompactSearchBar
import com.omni.bridge.ui.components.ResizableSplitPane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private object RemoteThumbnailMemoryCache {
    val lru = LruCache<String, ImageBitmap>(80)
    val fetchSemaphore = Semaphore(4)

    fun decodeDownsampledBytes(bytes: ByteArray, maxDimPx: Int = 160): ImageBitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) > maxDimPx * 2 || (h / sample) > maxDimPx * 2) {
            sample *= 2
        }
        if ((w / sample) > maxDimPx || (h / sample) > maxDimPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample.coerceAtLeast(1)
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
}

@Composable
fun FileExplorerScreen(
    fileState: FileExplorerUiState,
    peers: List<PeerDeviceState>,
    isExpanded: Boolean = false,
    exoPlayer: ExoPlayer? = null,
    playbackProgressFraction: Float = 0f,
    onRefreshDirectory: () -> Unit,
    onOpenDirectory: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onPlayStreamEntry: (RemoteFileEntry) -> Unit,
    onCloseStreamEntry: () -> Unit,
    onDownloadEntry: (RemoteFileEntry) -> Unit,
    onRequestUploadFile: () -> Unit,
    onTriggerTransportElevation: () -> Unit,
    onGoToDevicesTab: () -> Unit = {},
    onOpenQuickDrop: () -> Unit = {},
    onCastEntryToStudio: (RemoteFileEntry) -> Unit = {},
    onToggleRequireFileAcceptConfirmation: (Boolean) -> Unit = {},
    onApproveIncomingTransfer: (String) -> Unit = {},
    onCancelOrRemoveTransfer: (String) -> Unit = {},
    onClearCompletedTransfers: () -> Unit = {},
    onRequestHostStorageAccess: () -> Unit = onRefreshDirectory,
    onSelectBucketFilter: (MediaBucketFilter) -> Unit = {},
    dismissedFilesStorageNotice: Boolean = false,
    onDismissFilesStorageNotice: () -> Unit = {}
) {
    var selectedOtherFileForDownload by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var isDraggingStreamSlider by remember { mutableStateOf(false) }
    var streamScrubProgress by remember { mutableFloatStateOf(0f) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var localDismissedStorageNotice by rememberSaveable { mutableStateOf(false) }
    var dismissedSlowBtNotice by rememberSaveable { mutableStateOf(false) }
    var dismissedElevationBanner by rememberSaveable { mutableStateOf(false) }

    val primaryPeer = peers.firstOrNull()
    val hasRemotePeer = peers.isNotEmpty() || fileState.selectedPeerHost != null
    val hasStorageAccess = hasRemotePeer && (primaryPeer?.capabilities?.hasStoragePermission != false)
    val effectivePeerHost = fileState.selectedPeerHost?.takeIf { it.isNotBlank() }
        ?: primaryPeer?.ipAddress?.takeIf { it.isNotBlank() }
    val effectivePeerPort = if (primaryPeer != null && primaryPeer.httpStreamPort > 0) {
        primaryPeer.httpStreamPort
    } else {
        fileState.listeningPort
    }

    // Fetch initial directory when peer connects and auto-elevate Bluetooth connection to Wi-Fi Direct P2P
    LaunchedEffect(hasRemotePeer, primaryPeer?.deviceId) {
        if (hasRemotePeer) {
            if (fileState.entries.isEmpty() && !fileState.isLoading) {
                onRefreshDirectory()
            }
            if (fileState.isBluetoothFallbackActive && !fileState.isTransportElevating) {
                onTriggerTransportElevation()
            }
        }
    }

    val showTransfersCard = fileState.transferRecords.isNotEmpty() ||
        (!fileState.lastError.isNullOrBlank() && fileState.lastError.contains("storage", ignoreCase = true))

    // Offline Files surface: keep local Quick Drop & active/queued transfers visible while hiding remote peer browser
    if (!hasRemotePeer) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("files_offline_local_list"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .testTag("files_not_connected_card"),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(56.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_folder_open),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                        Text(
                            text = "Local Quick Drop",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Button(
                            onClick = onOpenQuickDrop,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("files_open_quick_drop_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_qr_code_2),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Open Quick Drop Portal", maxLines = 1, softWrap = false)
                        }
                        FilledTonalButton(
                            onClick = onGoToDevicesTab,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("go_to_devices_button")
                        ) {
                            Text("Connect a Device", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            item {
                AnimatedVisibility(
                    visible = showTransfersCard,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Box(modifier = Modifier.widthIn(max = 520.dp)) {
                        TransfersAndOfflineQueueCard(
                            transferRecords = fileState.transferRecords,
                            requireConfirmation = fileState.requireFileAcceptConfirmation,
                            lastError = fileState.lastError,
                            onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                            onApproveTransfer = onApproveIncomingTransfer,
                            onCancelTransfer = onCancelOrRemoveTransfer,
                            onClearCompleted = onClearCompletedTransfers,
                            onQueueNewFile = onRequestUploadFile
                        )
                    }
                }
            }
        }
        return
    }

    var fileSortMode by rememberSaveable { mutableStateOf("NAME") } // NAME, NEWEST, LARGEST
    var isGridView by rememberSaveable(isExpanded) { mutableStateOf(isExpanded) }

    val filteredEntries = remember(fileState.entries, searchQuery, fileSortMode) {
        val clean = searchQuery.trim()
        val base = if (clean.isEmpty()) fileState.entries
        else fileState.entries.filter { entry ->
            entry.name.contains(clean, ignoreCase = true)
        }
        when (fileSortMode) {
            "NEWEST" -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenByDescending { it.lastModified })
            "LARGEST" -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenByDescending { it.sizeBytes })
            else -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }
    val activeTransferCount = remember(fileState.transferRecords) {
        fileState.transferRecords.count {
            it.status == QueuedTransferStatus.TRANSFERRING ||
                it.status == QueuedTransferStatus.WAITING_FOR_CONNECTION ||
                it.status == QueuedTransferStatus.WAITING_FOR_WIFI_BOOST ||
                it.status == QueuedTransferStatus.PENDING_USER_APPROVAL
        }
    }
    val hasPreviewOrStream = !fileState.activeStreamUrl.isNullOrBlank() ||
        (fileState.transferProgress ?: 0f) > 0f ||
        selectedOtherFileForDownload != null

    @Composable
    fun ExplorerListContent(includeInlineDetailCards: Boolean) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("file_explorer_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Clean Toolbar & Breadcrumbs (always visible when a device is connected)
            item {
                CleanFilesToolbarAndBreadcrumbsCard(
                    currentPath = fileState.currentPath,
                    freeSpaceBytes = fileState.freeSpaceBytes,
                    totalSpaceBytes = fileState.totalSpaceBytes,
                    peerLabel = primaryPeer?.deviceName ?: "Saved Device",
                    onOpenDirectory = onOpenDirectory,
                    onNavigateUp = onNavigateUp,
                    onRefreshDirectory = onRefreshDirectory,
                    onRequestUploadFile = onRequestUploadFile
                )
            }

            // 1A. Universal Compact Search Bar for Files
            item {
                CompactSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = "Search files...",
                    testTag = "files_search_input"
                )
            }

            // 1A-2. Unified Filter + Quick Folder + Sort + List/Grid Strip
            item(key = "files_unified_filter_folder_strip") {
                UnifiedFilterAndFolderStrip(
                    activeBucketFilter = fileState.activeBucketFilter,
                    currentPath = fileState.currentPath,
                    fileSortMode = fileSortMode,
                    isGridView = isGridView,
                    itemCount = filteredEntries.size,
                    onSelectBucketFilter = onSelectBucketFilter,
                    onOpenDirectory = onOpenDirectory,
                    onSelectSortMode = { fileSortMode = it },
                    onToggleGridView = { isGridView = !isGridView }
                )
            }

            // 1A-3. Non-blocking Inline File Permission Banner (safe fallback when storage permission is missing)
            val isPermissionDeniedError = fileState.lastError?.let {
                it.contains("allow file access", ignoreCase = true) ||
                    it.contains("permission", ignoreCase = true) ||
                    it.contains("403", ignoreCase = true)
            } == true
            if ((!hasStorageAccess || isPermissionDeniedError) && !dismissedFilesStorageNotice && !localDismissedStorageNotice) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("files_storage_permission_card")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_storage),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Ask host or receiver to allow file access",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            FilledTonalButton(
                                onClick = onRequestHostStorageAccess,
                                modifier = Modifier.testTag("request_host_storage_access_button"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("Ask Access", maxLines = 1, softWrap = false)
                            }
                            IconButton(
                                onClick = {
                                    localDismissedStorageNotice = true
                                    onDismissFilesStorageNotice()
                                },
                                modifier = Modifier
                                    .size(32.dp)
                                    .testTag("dismiss_files_storage_notice_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss storage notice",
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 1A-4. Slow Bluetooth Transfer Speed Watchdog Prompt ("Switch to Wi-Fi Direct?")
            if (fileState.isBtTransferSlowPromptVisible && !dismissedSlowBtNotice) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("bt_slow_transfer_switch_wifi_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_storage),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Slow over Bluetooth — switch to Wi-Fi Direct?",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Button(
                                onClick = onTriggerTransportElevation,
                                modifier = Modifier.testTag("switch_slow_bt_to_wifi_button"),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("Switch to Wi-Fi", maxLines = 1, softWrap = false)
                            }
                            IconButton(
                                onClick = { dismissedSlowBtNotice = true },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss slow Bluetooth notice",
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 1B. Active Transfers Card (inline on phone)
            if (includeInlineDetailCards && showTransfersCard) {
                item {
                    TransfersAndOfflineQueueCard(
                        transferRecords = fileState.transferRecords,
                        requireConfirmation = fileState.requireFileAcceptConfirmation,
                        lastError = fileState.lastError,
                        onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                        onApproveTransfer = onApproveIncomingTransfer,
                        onCancelTransfer = onCancelOrRemoveTransfer,
                        onClearCompleted = onClearCompletedTransfers,
                        onQueueNewFile = onRequestUploadFile
                    )
                }
            }

            // 2. Single Sleek Animated Auto-Elevation Progress Banner when Connected via Bluetooth Only
            if ((fileState.isTransportElevating || fileState.isBluetoothFallbackActive) && !dismissedElevationBanner) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("transport_elevation_banner")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_speed),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Boosting speed to Wi-Fi Direct / Hotspot...",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                        Text(
                                            text = "Bluetooth browsing & small files (<= 5 MB) ready now",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                        )
                                    }
                                }
                                FilledTonalButton(
                                    onClick = onTriggerTransportElevation,
                                    modifier = Modifier.testTag("boost_transport_button")
                                ) {
                                    Text("Boost Now", maxLines = 1)
                                }
                                IconButton(
                                    onClick = { dismissedElevationBanner = true },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss boost banner",
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            if (fileState.isTransportElevating) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                )
                            }
                        }
                    }
                }
            }

            // 3. Expandable Media3 ExoPlayer Sheet (inline on phone)
            if (includeInlineDetailCards && !fileState.activeStreamUrl.isNullOrBlank()) {
                item {
                    ActiveStreamPlayerCard(
                        fileState = fileState,
                        exoPlayer = exoPlayer,
                        playbackProgressFraction = playbackProgressFraction,
                        isDraggingStreamSlider = isDraggingStreamSlider,
                        streamScrubProgress = streamScrubProgress,
                        onDraggingChange = { isDraggingStreamSlider = it },
                        onScrubProgressChange = { streamScrubProgress = it },
                        onCloseStreamEntry = onCloseStreamEntry,
                        onCastEntryToStudio = onCastEntryToStudio
                    )
                }
            }

            // 4. Non-Media Preview Bar & Download Progress Banner (inline on phone)
            if (includeInlineDetailCards && ((fileState.transferProgress ?: 0f) > 0f || selectedOtherFileForDownload != null)) {
                item {
                    SelectedFilePreviewAndProgressCard(
                        fileState = fileState,
                        selectedOtherFileForDownload = selectedOtherFileForDownload,
                        onClearSelection = { selectedOtherFileForDownload = null },
                        onDownloadEntry = onDownloadEntry,
                        onCastEntryToStudio = onCastEntryToStudio
                    )
                }
            }

            // 5. File & Folder List or Grid
            if (filteredEntries.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (fileState.entries.isEmpty()) "Folder is empty" else "No matching files",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            FilledTonalButton(onClick = onRefreshDirectory) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Reload")
                            }
                        }
                    }
                }
            } else if (isGridView) {
                val columns = if (isExpanded) 2 else 2
                items(
                    items = filteredEntries.chunked(columns),
                    key = { chunk -> "grid_row_${chunk.first().path}" }
                ) { rowEntries ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("files_grid_row"),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowEntries.forEach { entry ->
                            Box(modifier = Modifier.weight(1f)) {
                                GoogleFilesGridEntryCard(
                                    entry = entry,
                                    peerHost = effectivePeerHost,
                                    peerPort = effectivePeerPort,
                                    sessionToken = fileState.sessionAuthToken,
                                    onOpenFolder = { onOpenDirectory(entry.path) },
                                    onPlayMedia = { onPlayStreamEntry(entry) },
                                    onSelectOtherFile = { selectedOtherFileForDownload = entry },
                                    onDownloadDirect = { onDownloadEntry(entry) }
                                )
                            }
                        }
                        if (rowEntries.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            } else {
                items(filteredEntries, key = { it.path }) { entry ->
                    GoogleFilesStyleEntryRow(
                        entry = entry,
                        peerHost = effectivePeerHost,
                        peerPort = effectivePeerPort,
                        sessionToken = fileState.sessionAuthToken,
                        onOpenFolder = { onOpenDirectory(entry.path) },
                        onPlayMedia = { onPlayStreamEntry(entry) },
                        onSelectOtherFile = { selectedOtherFileForDownload = entry },
                        onDownloadDirect = { onDownloadEntry(entry) }
                    )
                }
            }
        }
    }

    if (isExpanded) {
        ResizableSplitPane(
            initialSplitFraction = 0.58f,
            minSplitFraction = 0.40f,
            maxSplitFraction = 0.72f,
            splitKey = "tablet_files_split_pane",
            modifier = Modifier
                .fillMaxSize()
                .testTag("tablet_files_split_pane"),
            leftPane = {
                ExplorerListContent(includeInlineDetailCards = false)
            },
            rightPane = {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!fileState.activeStreamUrl.isNullOrBlank()) {
                        ActiveStreamPlayerCard(
                            fileState = fileState,
                            exoPlayer = exoPlayer,
                            playbackProgressFraction = playbackProgressFraction,
                            isDraggingStreamSlider = isDraggingStreamSlider,
                            streamScrubProgress = streamScrubProgress,
                            onDraggingChange = { isDraggingStreamSlider = it },
                            onScrubProgressChange = { streamScrubProgress = it },
                            onCloseStreamEntry = onCloseStreamEntry,
                            onCastEntryToStudio = onCastEntryToStudio
                        )
                    }
                    if ((fileState.transferProgress ?: 0f) > 0f || selectedOtherFileForDownload != null) {
                        SelectedFilePreviewAndProgressCard(
                            fileState = fileState,
                            selectedOtherFileForDownload = selectedOtherFileForDownload,
                            onClearSelection = { selectedOtherFileForDownload = null },
                            onDownloadEntry = onDownloadEntry,
                            onCastEntryToStudio = onCastEntryToStudio
                        )
                    }
                    if (showTransfersCard) {
                        TransfersAndOfflineQueueCard(
                            transferRecords = fileState.transferRecords,
                            requireConfirmation = fileState.requireFileAcceptConfirmation,
                            lastError = fileState.lastError,
                            onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                            onApproveTransfer = onApproveIncomingTransfer,
                            onCancelTransfer = onCancelOrRemoveTransfer,
                            onClearCompleted = onClearCompletedTransfers,
                            onQueueNewFile = onRequestUploadFile
                        )
                    }
                    if (!hasPreviewOrStream && !showTransfersCard) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("tablet_files_detail_placeholder")
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_folder),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                }
                                Text(
                                    text = "Select a file to preview, stream, or download",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center
                                )
                                TransferStatusPill(activeCount = activeTransferCount)
                            }
                        }
                    }
                }
            }
        )
    } else {
        ExplorerListContent(includeInlineDetailCards = true)
    }
}

@Composable
private fun TransferStatusPill(
    activeCount: Int = 0,
    modifier: Modifier = Modifier
) {
    val isActive = activeCount > 0
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.testTag("transfer_status_pill")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_download),
                contentDescription = null,
                tint = if (isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = if (isActive) "$activeCount active · Downloads/Bridge" else "Downloads/Bridge",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun UnifiedFilterAndFolderStrip(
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
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        modifier = Modifier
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
                            .size(32.dp)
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
private fun ActiveStreamPlayerCard(
    fileState: FileExplorerUiState,
    exoPlayer: ExoPlayer?,
    playbackProgressFraction: Float,
    isDraggingStreamSlider: Boolean,
    streamScrubProgress: Float,
    onDraggingChange: (Boolean) -> Unit,
    onScrubProgressChange: (Float) -> Unit,
    onCloseStreamEntry: () -> Unit,
    onCastEntryToStudio: (RemoteFileEntry) -> Unit
) {
    val streamTitle = fileState.activeStreamTitle ?: "Remote Media Stream"
    val streamMime = fileState.activeStreamMimeType ?: "video/mp4"
    val isVideo = streamMime.startsWith("video/")
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_stream_player_card"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = if (isVideo) painterResource(R.drawable.ic_movie) else painterResource(R.drawable.ic_audiotrack),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = streamTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "HTTP 206 Byte-Range Stream · Zero Local Storage",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.78f)
                        )
                    }
                }
                IconButton(
                    onClick = onCloseStreamEntry,
                    modifier = Modifier.testTag("close_stream_player_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Stream Player"
                    )
                }
            }

            if (isVideo) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp)
                        .testTag("remote_video_surface_container"),
                    shape = RoundedCornerShape(14.dp),
                    color = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.overlayScrim
                ) {
                    com.omni.bridge.audio.ProportionalPlayerView(
                        exoPlayer = exoPlayer,
                        modifier = Modifier
                            .fillMaxSize()
                            .aspectRatio(16f / 9f)
                    )
                }
            }

            Slider(
                value = if (isDraggingStreamSlider) streamScrubProgress else playbackProgressFraction,
                onValueChange = { fraction ->
                    onDraggingChange(true)
                    onScrubProgressChange(fraction)
                    val dur = exoPlayer?.duration ?: 0L
                    if (dur > 0L) {
                        exoPlayer?.seekTo((dur * fraction).toLong())
                    }
                },
                onValueChangeFinished = {
                    onDraggingChange(false)
                },
                valueRange = 0f..1f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("remote_stream_scrub_slider")
            )

            Button(
                onClick = {
                    val matchingEntry = fileState.entries.firstOrNull { e ->
                        e.name == streamTitle
                    } ?: RemoteFileEntry(
                        name = streamTitle,
                        path = fileState.currentPath + "/" + streamTitle,
                        isDirectory = false,
                        sizeBytes = 0L,
                        lastModified = System.currentTimeMillis(),
                        mimeType = streamMime
                    )
                    onCastEntryToStudio(matchingEntry)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cast_to_studio_button"),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_cast),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Cast to Multi-Speaker Studio")
            }
        }
    }
}

@Composable
private fun SelectedFilePreviewAndProgressCard(
    fileState: FileExplorerUiState,
    selectedOtherFileForDownload: RemoteFileEntry?,
    onClearSelection: () -> Unit,
    onDownloadEntry: (RemoteFileEntry) -> Unit,
    onCastEntryToStudio: (RemoteFileEntry) -> Unit
) {
    val progress = fileState.transferProgress ?: 0f
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("non_media_preview_bar")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (selectedOtherFileForDownload != null && progress <= 0f) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = selectedOtherFileForDownload.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = formatBytes(selectedOtherFileForDownload.sizeBytes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TransferStatusPill()
                        }
                    }
                    IconButton(onClick = onClearSelection) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel"
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            onDownloadEntry(selectedOtherFileForDownload)
                            onClearSelection()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("confirm_download_file_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Download to This Device", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    OutlinedButton(
                        onClick = {
                            onCastEntryToStudio(selectedOtherFileForDownload)
                            onClearSelection()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("cast_selected_file_to_studio_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_cast),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Cast to Studio Group", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                Text(
                    text = fileState.transferLabel ?: fileState.statusNote,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
            }
        }
    }
}

@Composable
private fun TransfersAndOfflineQueueCard(
    transferRecords: List<FileTransferRecord>,
    requireConfirmation: Boolean,
    lastError: String?,
    onToggleRequireConfirmation: (Boolean) -> Unit,
    onApproveTransfer: (String) -> Unit,
    onCancelTransfer: (String) -> Unit,
    onClearCompleted: () -> Unit,
    onQueueNewFile: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfers_and_offline_queue_card"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_swap_vert),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Transfers & Offline Queue",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        TransferStatusPill(
                            activeCount = transferRecords.count {
                                it.status == QueuedTransferStatus.TRANSFERRING ||
                                    it.status == QueuedTransferStatus.WAITING_FOR_CONNECTION ||
                                    it.status == QueuedTransferStatus.WAITING_FOR_WIFI_BOOST ||
                                    it.status == QueuedTransferStatus.PENDING_USER_APPROVAL
                            }
                        )
                    }
                }
                AnimatedVisibility(
                    visible = transferRecords.any { it.status == QueuedTransferStatus.COMPLETED },
                    enter = fadeIn() + expandHorizontally(),
                    exit = fadeOut() + shrinkHorizontally()
                ) {
                    TextButton(
                        onClick = onClearCompleted,
                        modifier = Modifier.testTag("clear_completed_transfers_button")
                    ) {
                        Text("Clear Done", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Privacy Switch: Ask confirmation before accepting incoming files (Off by default per user request)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Ask confirmation before saving received files (Privacy)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = requireConfirmation,
                    onCheckedChange = onToggleRequireConfirmation,
                    modifier = Modifier.testTag("require_file_accept_confirmation_switch")
                )
            }

            if (!lastError.isNullOrBlank() && lastError.contains("storage", ignoreCase = true)) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = lastError,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            if (transferRecords.isEmpty()) {
                Text(
                    text = "No queued or recent file transfers. Tap Upload to send now or queue for next connect.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                transferRecords.take(6).forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("transfer_record_${item.fileName}")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${if (item.direction == TransferDirection.OUTGOING_SEND) "↑ " else "↓ "}${item.fileName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${formatBytes(item.totalBytes)} · ${item.errorNote ?: item.status.label}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.status == QueuedTransferStatus.FAILED_NO_SPACE) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (item.status == QueuedTransferStatus.PENDING_USER_APPROVAL) {
                                        FilledTonalButton(
                                            onClick = { onApproveTransfer(item.transferId) },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                            modifier = Modifier.height(30.dp)
                                        ) {
                                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("Accept", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    IconButton(
                                        onClick = { onCancelTransfer(item.transferId) },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Remove transfer",
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }
                            }
                            if (item.status == QueuedTransferStatus.TRANSFERRING) {
                                LinearProgressIndicator(
                                    progress = { item.progressFraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanFilesToolbarAndBreadcrumbsCard(
    currentPath: String,
    freeSpaceBytes: Long,
    totalSpaceBytes: Long,
    peerLabel: String,
    onOpenDirectory: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onRefreshDirectory: () -> Unit,
    onRequestUploadFile: () -> Unit
) {
    val breadcrumbs = remember(currentPath) {
        buildBreadcrumbs(currentPath)
    }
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
                        color = if (index == breadcrumbs.lastIndex) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onOpenDirectory(path) }
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (index == breadcrumbs.lastIndex) FontWeight.Bold else FontWeight.Medium,
                            color = if (index == breadcrumbs.lastIndex) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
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
                            text = "${formatBytes(freeSpaceBytes)} free on $peerLabel",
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
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Folder"
                        )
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
                        Text(
                            text = "Upload",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberRemoteThumbnailBitmap(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?
): ImageBitmap? {
    val isThumbnailSupported = !entry.isDirectory &&
        (entry.mimeType.startsWith("image/") || entry.mimeType.startsWith("video/"))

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
                                val bytes = conn.inputStream.use { stream ->
                                    stream.readBytes()
                                }
                                RemoteThumbnailMemoryCache.decodeDownsampledBytes(bytes, maxDimPx = 160)
                            } else {
                                null
                            }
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
private fun GoogleFilesGridEntryCard(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?,
    onOpenFolder: () -> Unit,
    onPlayMedia: () -> Unit,
    onSelectOtherFile: () -> Unit,
    onDownloadDirect: () -> Unit
) {
    val isStreamableMedia = entry.mimeType.startsWith("video/") || entry.mimeType.startsWith("audio/")
    val (iconRes, iconBgColor, iconTint) = resolveFileVisuals(entry)
    val thumbnailBitmap = rememberRemoteThumbnailBitmap(entry, peerHost, peerPort, sessionToken)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                when {
                    entry.isDirectory -> onOpenFolder()
                    isStreamableMedia -> onPlayMedia()
                    else -> onSelectOtherFile()
                }
            }
            .testTag("file_grid_entry_${entry.name}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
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
                    entry.sizeBytes > 0L -> formatBytes(entry.sizeBytes)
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
                            .size(28.dp)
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
private fun GoogleFilesStyleEntryRow(
    entry: RemoteFileEntry,
    peerHost: String?,
    peerPort: Int,
    sessionToken: String?,
    onOpenFolder: () -> Unit,
    onPlayMedia: () -> Unit,
    onSelectOtherFile: () -> Unit,
    onDownloadDirect: () -> Unit
) {
    val isStreamableMedia = entry.mimeType.startsWith("video/") || entry.mimeType.startsWith("audio/")
    val (iconRes, iconBgColor, iconTint) = resolveFileVisuals(entry)
    val thumbnailBitmap = rememberRemoteThumbnailBitmap(entry, peerHost, peerPort, sessionToken)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                when {
                    entry.isDirectory -> onOpenFolder()
                    isStreamableMedia -> onPlayMedia()
                    else -> onSelectOtherFile()
                }
            }
            .testTag("file_entry_${entry.name}"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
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
                    val loadedBmp = thumbnailBitmap
                    if (loadedBmp != null) {
                        Image(
                            bitmap = loadedBmp,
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
                            text = formatBytes(entry.sizeBytes),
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
        entry.isDirectory -> Triple(
            R.drawable.ic_folder,
            scheme.primaryContainer,
            scheme.onPrimaryContainer
        )
        entry.mimeType.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") -> Triple(
            R.drawable.ic_movie,
            scheme.tertiaryContainer,
            scheme.onTertiaryContainer
        )
        entry.mimeType.startsWith("audio/") || lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".wav") -> Triple(
            R.drawable.ic_audiotrack,
            scheme.secondaryContainer,
            scheme.onSecondaryContainer
        )
        entry.mimeType.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") -> Triple(
            R.drawable.ic_image,
            scheme.primaryContainer,
            scheme.onPrimaryContainer
        )
        lower.endsWith(".pdf") -> Triple(
            R.drawable.ic_description,
            scheme.tertiaryContainer,
            scheme.onTertiaryContainer
        )
        lower.endsWith(".apk") -> Triple(
            R.drawable.ic_android,
            scheme.secondaryContainer,
            scheme.onSecondaryContainer
        )
        else -> Triple(
            R.drawable.ic_insert_drive_file,
            scheme.surfaceContainerHigh,
            scheme.onSurfaceVariant
        )
    }
}

private fun buildBreadcrumbs(rawPath: String): List<Pair<String, String>> {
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

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.1f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun formatFileDate(timestampMs: Long): String {
    if (timestampMs <= 0L) return "Recent"
    return try {
        SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(timestampMs))
    } catch (_: Exception) {
        "Recent"
    }
}
