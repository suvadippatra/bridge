package com.omni.bridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.omni.bridge.FileExplorerUiState
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.R
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.files.QueuedTransferStatus
import com.omni.bridge.ui.components.CompactSearchBar
import com.omni.bridge.ui.components.ResizableSplitPane
import com.omni.bridge.ui.files.CleanFilesToolbarAndBreadcrumbsCard
import com.omni.bridge.ui.files.FileGridEntryCard
import com.omni.bridge.ui.files.FileListEntryRow
import com.omni.bridge.ui.files.FilePreviewAndViewerHost
import com.omni.bridge.ui.files.FileTransferQueueCard
import com.omni.bridge.ui.files.RemoteMediaFullscreenPlayer
import com.omni.bridge.ui.files.SelectedFileDownloadAndProgressCard
import com.omni.bridge.ui.files.TransferStatusPill
import com.omni.bridge.ui.files.UnifiedFilterAndFolderStrip
import com.omni.bridge.ui.files.UsbWiredTransferCard
import kotlinx.coroutines.delay

@Composable
fun FileExplorerScreen(
    fileState: FileExplorerUiState,
    peers: List<PeerDeviceState>,
    isExpanded: Boolean = false,
    forceSingleColumnInRightPane: Boolean = false,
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
    onDismissFilesStorageNotice: () -> Unit = {},
    onRegisterLivePreviewActive: (Boolean) -> Unit = {}
) {
    var selectedOtherFileForDownload by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var activeLivePreviewEntry by remember { mutableStateOf<RemoteFileEntry?>(null) }
    var savedCacheBannerText by remember { mutableStateOf<String?>(null) }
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
    val activeSessionToken = remember(effectivePeerHost) {
        effectivePeerHost?.let { host ->
            com.omni.bridge.HybridTransportService.activeRouter
                ?.fileAndStreamServer
                ?.buildAuthHeaders(host)
                ?.get("X-Bridge-Token")
        }
    }

    LaunchedEffect(activeLivePreviewEntry != null) {
        onRegisterLivePreviewActive(activeLivePreviewEntry != null)
    }

    LaunchedEffect(savedCacheBannerText) {
        if (savedCacheBannerText != null) {
            delay(3200L)
            savedCacheBannerText = null
        }
    }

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

    // Offline Files surface: keep local Quick Drop & active/queued transfers visible
    if (!hasRemotePeer) {
        OfflineFilesView(
            fileState = fileState,
            showTransfersCard = showTransfersCard,
            onOpenQuickDrop = onOpenQuickDrop,
            onGoToDevicesTab = onGoToDevicesTab,
            onToggleRequireFileAcceptConfirmation = onToggleRequireFileAcceptConfirmation,
            onApproveIncomingTransfer = onApproveIncomingTransfer,
            onCancelOrRemoveTransfer = onCancelOrRemoveTransfer,
            onClearCompletedTransfers = onClearCompletedTransfers
        )
        return
    }

    var fileSortMode by rememberSaveable { mutableStateOf("NAME") }
    var isGridView by rememberSaveable(isExpanded) { mutableStateOf(isExpanded) }

    val filteredEntries = remember(fileState.entries, searchQuery, fileSortMode) {
        val clean = searchQuery.trim()
        val base = if (clean.isEmpty()) fileState.entries
        else fileState.entries.filter { it.name.contains(clean, ignoreCase = true) }
        when (fileSortMode) {
            "NEWEST" -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenByDescending { it.lastModified })
            "LARGEST" -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenByDescending { it.sizeBytes })
            else -> base.sortedWith(compareBy<RemoteFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    // Live cached viewer for Photos, PDFs, and Text/Code documents (zero viewer storage permission)
    val previewEntry = activeLivePreviewEntry
    if (previewEntry != null && !effectivePeerHost.isNullOrBlank()) {
        BackHandler(enabled = true) { activeLivePreviewEntry = null }
        FilePreviewAndViewerHost(
            previewEntry = previewEntry,
            allDirectoryEntries = filteredEntries,
            peerId = primaryPeer?.deviceId ?: effectivePeerHost,
            peerHost = effectivePeerHost,
            peerPort = effectivePeerPort,
            sessionToken = activeSessionToken,
            onSelectEntry = { activeLivePreviewEntry = it },
            onClose = { activeLivePreviewEntry = null },
            onSavedNotice = { notice -> savedCacheBannerText = notice },
            modifier = Modifier.fillMaxSize()
        )
        return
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
            // 1. Clean Toolbar & Breadcrumbs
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

            // 1A. Saved-from-cache confirmation banner
            if (!savedCacheBannerText.isNullOrBlank()) {
                item(key = "cached_save_notice") {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cached_file_saved_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = savedCacheBannerText.orEmpty(),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // 2. Search Bar
            item {
                CompactSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    placeholder = "Search files...",
                    testTag = "files_search_input"
                )
            }

            // 3. Filter, Quick Folders, Sort & Grid Toggle Strip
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

            // 4. Single collapsed contextual status banner (Storage OR Slow BT OR Elevation)
            val isPermissionDeniedError = fileState.lastError?.let {
                it.contains("allow file access", ignoreCase = true) ||
                    it.contains("permission", ignoreCase = true) ||
                    it.contains("403", ignoreCase = true)
            } == true
            val showStorageNotice = (!hasStorageAccess || isPermissionDeniedError) &&
                !dismissedFilesStorageNotice && !localDismissedStorageNotice
            val showSlowBtNotice = !showStorageNotice && fileState.isBtTransferSlowPromptVisible && !dismissedSlowBtNotice
            val showElevationBanner = !showStorageNotice && !showSlowBtNotice &&
                (fileState.isTransportElevating || fileState.isBluetoothFallbackActive) && !dismissedElevationBanner

            if (showStorageNotice) {
                item(key = "files_storage_notice") {
                    FilesContextualActionBanner(
                        text = "Ask host to allow file access",
                        actionLabel = "Ask Access",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        testTag = "files_storage_permission_card",
                        actionTestTag = "request_host_storage_access_button",
                        onAction = onRequestHostStorageAccess,
                        onDismiss = {
                            localDismissedStorageNotice = true
                            onDismissFilesStorageNotice()
                        }
                    )
                }
            } else if (showSlowBtNotice) {
                item(key = "files_slow_bt_notice") {
                    FilesContextualActionBanner(
                        text = "Slow over Bluetooth — boost via Wi-Fi Direct",
                        actionLabel = "Boost",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        testTag = "bt_slow_transfer_switch_wifi_banner",
                        actionTestTag = "switch_slow_bt_to_wifi_button",
                        onAction = onTriggerTransportElevation,
                        onDismiss = { dismissedSlowBtNotice = true }
                    )
                }
            } else if (showElevationBanner) {
                item(key = "files_elevation_banner") {
                    FilesContextualActionBanner(
                        text = if (fileState.isTransportElevating) "Switching to Wi-Fi Direct..." else "Bluetooth link active",
                        actionLabel = "Wi-Fi Direct",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        testTag = "bt_auto_elevation_banner",
                        actionTestTag = "trigger_transport_elevation_button",
                        isBusy = fileState.isTransportElevating,
                        onAction = onTriggerTransportElevation,
                        onDismiss = { dismissedElevationBanner = true }
                    )
                }
            }

            // 5. Inline Media Streamer, Download Selection & Transfer Queue (when single-column)
            if (includeInlineDetailCards) {
                if (!fileState.activeStreamUrl.isNullOrBlank()) {
                    item(key = "inline_remote_media_player") {
                        RemoteMediaFullscreenPlayer(
                            fileState = fileState,
                            exoPlayer = exoPlayer,
                            playbackProgressFraction = playbackProgressFraction,
                            isDraggingStreamSlider = isDraggingStreamSlider,
                            streamScrubProgress = streamScrubProgress,
                            onDraggingChange = { isDraggingStreamSlider = it },
                            onScrubProgressChange = { streamScrubProgress = it },
                            onCloseStreamEntry = onCloseStreamEntry,
                            onCastEntryToStudio = onCastEntryToStudio,
                            onDownloadEntry = onDownloadEntry
                        )
                    }
                }
                if (selectedOtherFileForDownload != null || (fileState.transferProgress ?: 0f) > 0f) {
                    item(key = "inline_selected_download") {
                        SelectedFileDownloadAndProgressCard(
                            fileState = fileState,
                            selectedOtherFileForDownload = selectedOtherFileForDownload,
                            onClearSelection = { selectedOtherFileForDownload = null },
                            onDownloadEntry = onDownloadEntry,
                            onCastEntryToStudio = onCastEntryToStudio
                        )
                    }
                }
                if (showTransfersCard) {
                    item(key = "inline_transfer_queue") {
                        FileTransferQueueCard(
                            transferRecords = fileState.transferRecords,
                            requireConfirmation = fileState.requireFileAcceptConfirmation,
                            lastError = fileState.lastError,
                            onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                            onApproveTransfer = onApproveIncomingTransfer,
                            onCancelTransfer = onCancelOrRemoveTransfer,
                            onClearCompleted = onClearCompletedTransfers
                        )
                    }
                }
                item(key = "usb_wired_transfer_card") {
                    UsbWiredTransferCard()
                }
            }

            // 6. Loading or Empty State
            if (fileState.isLoading) {
                item(key = "files_loading_bar") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("files_loading_indicator")
                    )
                }
            } else if (filteredEntries.isEmpty()) {
                item(key = "files_empty_state") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("files_empty_state_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp, horizontal = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder_open),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = if (searchQuery.isNotBlank()) "No matching files" else "Folder is empty",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FilledTonalButton(
                                onClick = onRefreshDirectory,
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier.testTag("files_empty_refresh_button")
                            ) {
                                Text("Refresh")
                            }
                        }
                    }
                }
            } else if (isGridView) {
                val columns = if (isExpanded && !forceSingleColumnInRightPane) 3 else 2
                val rows = filteredEntries.chunked(columns)
                items(
                    items = rows,
                    key = { row -> row.joinToString("|") { it.path } }
                ) { rowEntries ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowEntries.forEach { entry ->
                            Box(modifier = Modifier.weight(1f)) {
                                FileGridEntryCard(
                                    entry = entry,
                                    peerHost = effectivePeerHost,
                                    peerPort = effectivePeerPort,
                                    sessionToken = activeSessionToken,
                                    onOpenFolder = { onOpenDirectory(entry.path) },
                                    onPlayMedia = {
                                        selectedOtherFileForDownload = null
                                        onPlayStreamEntry(entry)
                                    },
                                    onLivePreview = {
                                        selectedOtherFileForDownload = null
                                        activeLivePreviewEntry = entry
                                    },
                                    onSelectOtherFile = { selectedOtherFileForDownload = entry },
                                    onDownloadDirect = { onDownloadEntry(entry) }
                                )
                            }
                        }
                        repeat(columns - rowEntries.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            } else {
                items(
                    items = filteredEntries,
                    key = { it.path }
                ) { entry ->
                    FileListEntryRow(
                        entry = entry,
                        peerHost = effectivePeerHost,
                        peerPort = effectivePeerPort,
                        sessionToken = activeSessionToken,
                        onOpenFolder = { onOpenDirectory(entry.path) },
                        onPlayMedia = {
                            selectedOtherFileForDownload = null
                            onPlayStreamEntry(entry)
                        },
                        onLivePreview = {
                            selectedOtherFileForDownload = null
                            activeLivePreviewEntry = entry
                        },
                        onSelectOtherFile = { selectedOtherFileForDownload = entry },
                        onDownloadDirect = { onDownloadEntry(entry) }
                    )
                }
            }
        }
    }

    // Strict 2-panel desktop rule: when embedded inside the right pane of AdaptiveTabletWorkspaceShell,
    // NEVER spawn a 3rd split column. Only split on standalone expanded screens when a detail/transfer exists.
    val allowInternalSplitPane = isExpanded && !forceSingleColumnInRightPane && (hasPreviewOrStream || showTransfersCard)

    if (allowInternalSplitPane) {
        ResizableSplitPane(
            initialSplitFraction = 0.60f,
            minSplitFraction = 0.42f,
            maxSplitFraction = 0.76f,
            splitKey = "file_explorer_split",
            modifier = Modifier
                .fillMaxSize()
                .testTag("files_expanded_split_pane"),
            leftPane = { ExplorerListContent(includeInlineDetailCards = false) },
            rightPane = {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .testTag("files_expanded_detail_pane"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!fileState.activeStreamUrl.isNullOrBlank()) {
                        RemoteMediaFullscreenPlayer(
                            fileState = fileState,
                            exoPlayer = exoPlayer,
                            playbackProgressFraction = playbackProgressFraction,
                            isDraggingStreamSlider = isDraggingStreamSlider,
                            streamScrubProgress = streamScrubProgress,
                            onDraggingChange = { isDraggingStreamSlider = it },
                            onScrubProgressChange = { streamScrubProgress = it },
                            onCloseStreamEntry = onCloseStreamEntry,
                            onCastEntryToStudio = onCastEntryToStudio,
                            onDownloadEntry = onDownloadEntry
                        )
                    }
                    if (selectedOtherFileForDownload != null || (fileState.transferProgress ?: 0f) > 0f) {
                        SelectedFileDownloadAndProgressCard(
                            fileState = fileState,
                            selectedOtherFileForDownload = selectedOtherFileForDownload,
                            onClearSelection = { selectedOtherFileForDownload = null },
                            onDownloadEntry = onDownloadEntry,
                            onCastEntryToStudio = onCastEntryToStudio
                        )
                    }
                    if (showTransfersCard) {
                        FileTransferQueueCard(
                            transferRecords = fileState.transferRecords,
                            requireConfirmation = fileState.requireFileAcceptConfirmation,
                            lastError = fileState.lastError,
                            onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                            onApproveTransfer = onApproveIncomingTransfer,
                            onCancelTransfer = onCancelOrRemoveTransfer,
                            onClearCompleted = onClearCompletedTransfers
                        )
                    } else if (!hasPreviewOrStream) {
                        TransferStatusPill(activeCount = activeTransferCount)
                    }
                    UsbWiredTransferCard()
                }
            }
        )
    } else {
        ExplorerListContent(includeInlineDetailCards = true)
    }
}

@Composable
private fun OfflineFilesView(
    fileState: FileExplorerUiState,
    showTransfersCard: Boolean,
    onOpenQuickDrop: () -> Unit,
    onGoToDevicesTab: () -> Unit,
    onToggleRequireFileAcceptConfirmation: (Boolean) -> Unit,
    onApproveIncomingTransfer: (String) -> Unit,
    onCancelOrRemoveTransfer: (String) -> Unit,
    onClearCompletedTransfers: () -> Unit
) {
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
        item(key = "offline_usb_wired_transfer_card") {
            Box(modifier = Modifier.widthIn(max = 520.dp)) {
                UsbWiredTransferCard()
            }
        }
        item {
            AnimatedVisibility(
                visible = showTransfersCard,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Box(modifier = Modifier.widthIn(max = 520.dp)) {
                    FileTransferQueueCard(
                        transferRecords = fileState.transferRecords,
                        requireConfirmation = fileState.requireFileAcceptConfirmation,
                        lastError = fileState.lastError,
                        onToggleRequireConfirmation = onToggleRequireFileAcceptConfirmation,
                        onApproveTransfer = onApproveIncomingTransfer,
                        onCancelTransfer = onCancelOrRemoveTransfer,
                        onClearCompleted = onClearCompletedTransfers
                    )
                }
            }
        }
    }
}

@Composable
private fun FilesContextualActionBanner(
    text: String,
    actionLabel: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
    testTag: String,
    actionTestTag: String,
    isBusy: Boolean = false,
    onAction: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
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
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                FilledTonalButton(
                    onClick = onAction,
                    enabled = !isBusy,
                    modifier = Modifier.testTag(actionTestTag),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(actionLabel, maxLines = 1, softWrap = false)
                }
                IconButton(
                    onClick = onDismiss
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss banner",
                        tint = contentColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
