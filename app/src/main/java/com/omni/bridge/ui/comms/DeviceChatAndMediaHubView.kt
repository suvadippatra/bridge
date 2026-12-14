package com.omni.bridge.ui.comms

import com.omni.bridge.R
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.omni.bridge.DiscoveredBtDevice
import com.omni.bridge.DiscoveredLanPeer
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.SavedPeerRecord
import com.omni.bridge.WifiDirectPeerInfo
import android.util.LruCache
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import com.omni.bridge.data.DeviceChatDeliveryStatus
import com.omni.bridge.data.DeviceChatFilter
import com.omni.bridge.data.DeviceChatHubUiState
import com.omni.bridge.data.DeviceChatItem
import com.omni.bridge.data.DeviceChatItemKind
import com.omni.bridge.data.PendingExternalShareRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private object ChatPreviewBitmapCache {
    private val cache = object : LruCache<String, ImageBitmap>(32) {}
    val decodeSemaphore = Semaphore(3)

    fun get(path: String): ImageBitmap? = synchronized(cache) { cache.get(path) }
    fun put(path: String, bmp: ImageBitmap) = synchronized(cache) { cache.put(path, bmp) }

    fun decodeDownsampled(filePath: String, maxDimensionPx: Int = 480): ImageBitmap? {
        get(filePath)?.let { return it }
        val file = File(filePath)
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) return null
            var sampleSize = 1
            while ((srcW / sampleSize) > maxDimensionPx * 2 || (srcH / sampleSize) > maxDimensionPx * 2) {
                sampleSize *= 2
            }
            if ((srcW / sampleSize) > maxDimensionPx || (srcH / sampleSize) > maxDimensionPx) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize.coerceAtLeast(1)
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)?.asImageBitmap()
            if (bmp != null) {
                put(filePath, bmp)
            }
            bmp
        }.getOrNull()
    }
}

/**
 * Full Per-Device Direct Chat & Common Media Hub view inside each connected device workspace.
 */
@Composable
fun DeviceChatAndMediaHubView(
    peerId: String,
    peerDisplayName: String,
    chatHubState: DeviceChatHubUiState,
    onSelectFilter: (DeviceChatFilter) -> Unit,
    onReadClipboard: () -> String,
    onCopyText: (String) -> Unit,
    onSendText: (String) -> Unit,
    onAttachUris: (List<android.net.Uri>) -> Unit,
    onStartVoiceRecording: () -> Unit,
    onStopVoiceRecording: (Boolean) -> Unit,
    onTogglePlayVoiceOrAudio: (DeviceChatItem) -> Unit,
    onSaveToDownloads: (DeviceChatItem) -> Unit,
    onRequestForwardItem: (DeviceChatItem) -> Unit,
    onDeleteItem: (String) -> Unit,
    onDismissStatusBanner: () -> Unit,
    chatAutoSwitchWifiForFiles: Boolean = true,
    onToggleChatAutoSwitchWifi: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var draftText by remember(peerId) { mutableStateOf("") }
    var selectedMessageId by remember(peerId) { mutableStateOf<String?>(null) }

    val items = remember(chatHubState.threadsByPeerId, peerId, chatHubState.activeFilter) {
        chatHubState.itemsForPeer(peerId, chatHubState.activeFilter)
    }
    val selectedItem = remember(items, selectedMessageId) {
        items.firstOrNull { it.messageId == selectedMessageId }
    }
    val listState = rememberLazyListState()

    LaunchedEffect(items.size) {
        if (items.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(items.lastIndex) }
        }
    }

    val showJumpToBottom by remember(items.size) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            items.size > 4 && lastVisible < items.lastIndex - 1
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onAttachUris(uris)
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) onStartVoiceRecording()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Top strip: Contextual message action bar when a bubble is selected, or filter chips row
        MessengerContextualActionBar(
            visible = selectedItem != null,
            selectedPreviewText = selectedItem?.let {
                it.textBody.ifBlank { it.fileName.ifBlank { it.kind.label } }
            }.orEmpty(),
            onDismissSelection = { selectedMessageId = null },
            onCopyText = selectedItem?.takeIf { it.textBody.isNotBlank() }?.let { item ->
                {
                    onCopyText(item.textBody)
                    selectedMessageId = null
                }
            },
            onSaveToDownloads = selectedItem?.takeIf { it.kind != DeviceChatItemKind.TEXT && it.localFilePath.isNotBlank() }?.let { item ->
                {
                    onSaveToDownloads(item)
                    selectedMessageId = null
                }
            },
            isSavedToDownloads = selectedItem?.savedToDownloads == true,
            onOpenFile = selectedItem?.takeIf { it.kind != DeviceChatItemKind.TEXT && it.localFilePath.isNotBlank() }?.let { item ->
                {
                    openLocalChatMediaFile(context, item)
                    selectedMessageId = null
                }
            },
            onForward = selectedItem?.let { item ->
                {
                    onRequestForwardItem(item)
                    selectedMessageId = null
                }
            },
            onDelete = selectedItem?.let { item ->
                {
                    onDeleteItem(item.messageId)
                    selectedMessageId = null
                }
            },
            copyTestTag = selectedItem?.let { "chat_action_copy_${it.messageId}" },
            saveTestTag = selectedItem?.let { "chat_action_save_${it.messageId}" },
            openTestTag = selectedItem?.let { "chat_action_open_${it.messageId}" },
            forwardTestTag = selectedItem?.let { "chat_action_forward_${it.messageId}" },
            deleteTestTag = selectedItem?.let { "chat_action_delete_${it.messageId}" }
        )

        AnimatedVisibility(visible = selectedItem == null) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 4.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (onToggleChatAutoSwitchWifi != null) {
                    item(key = "chat_auto_wifi_chip") {
                        FilterChip(
                            selected = chatAutoSwitchWifiForFiles,
                            onClick = { onToggleChatAutoSwitchWifi(!chatAutoSwitchWifiForFiles) },
                            shape = RoundedCornerShape(999.dp),
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(
                                        if (chatAutoSwitchWifiForFiles) R.drawable.ic_wifi else R.drawable.ic_bluetooth
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = if (chatAutoSwitchWifiForFiles) "Auto Wi-Fi" else "BT Only",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            },
                            modifier = Modifier.testTag("chat_auto_wifi_toggle_chip")
                        )
                    }
                }
                items(DeviceChatFilter.entries) { filter ->
                    FilterChip(
                        selected = chatHubState.activeFilter == filter,
                        onClick = { onSelectFilter(filter) },
                        shape = RoundedCornerShape(999.dp),
                        label = { Text(filter.label) },
                        modifier = Modifier.testTag("chat_hub_filter_${filter.name.lowercase()}")
                    )
                }
            }
        }

        AnimatedVisibility(visible = !chatHubState.statusBannerText.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = chatHubState.statusBannerText.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onDismissStatusBanner,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        // Main Chat Wallpaper Canvas + Message Timeline
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
        ) {
            MessengerWallpaperCanvas(modifier = Modifier.fillMaxSize())

            if (items.isEmpty()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                ) {
                    Card(
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.94f)
                        ),
                        modifier = Modifier.widthIn(max = 420.dp)
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_folder_special),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(36.dp)
                            )
                            Text(
                                text = "Direct Chat & Common Media Hub",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = {
                                        val clip = onReadClipboard()
                                        if (clip.isNotBlank()) onSendText(clip)
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("chat_empty_paste_send_button")
                                ) {
                                    Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Paste & Send")
                                }
                                OutlinedButton(
                                    onClick = { filePickerLauncher.launch("*/*") },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("chat_empty_attach_button")
                                ) {
                                    Icon(painterResource(R.drawable.ic_attach_file), contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Share Media")
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("device_chat_timeline_list")
                ) {
                    itemsIndexed(items, key = { _, item -> item.messageId }) { index, item ->
                        val prevItem = items.getOrNull(index - 1)
                        val showDateDivider = prevItem == null || !isSameCalendarDay(prevItem.timestampMs, item.timestampMs)
                        val isFirstInSenderGroup = showDateDivider || prevItem.isOutgoing != item.isOutgoing

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateItem()
                        ) {
                            if (showDateDivider) {
                                MessengerDateDividerPill(
                                    label = formatMessengerDateHeader(item.timestampMs)
                                )
                            } else if (isFirstInSenderGroup) {
                                Spacer(Modifier.height(4.dp))
                            }

                            DeviceChatBubbleCard(
                                item = item,
                                hasTail = isFirstInSenderGroup,
                                isSelected = selectedMessageId == item.messageId,
                                isPlayingAudio = chatHubState.playingMessageId == item.messageId,
                                onToggleSelect = {
                                    selectedMessageId = if (selectedMessageId == item.messageId) null else item.messageId
                                },
                                onTogglePlayAudio = { onTogglePlayVoiceOrAudio(item) },
                                onOpenFile = { openLocalChatMediaFile(context, item) }
                            )
                        }
                    }
                }
            }

            MessengerJumpToBottomFab(
                visible = showJumpToBottom,
                onClick = {
                    coroutineScope.launch {
                        if (items.isNotEmpty()) {
                            runCatching { listState.animateScrollToItem(items.lastIndex) }
                        }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp)
            )
        }

        // Animated Pulsing Voice Recording Banner
        MessengerVoiceRecordingBanner(
            visible = chatHubState.isRecordingVoice,
            recordingElapsedMs = chatHubState.recordingElapsedMs,
            onCancel = { onStopVoiceRecording(false) },
            onStopAndSend = { onStopVoiceRecording(true) }
        )

        // Compact Rounded-Pill Messenger Composer Bar with Morphing Mic <-> Send Primary FAB
        MessengerComposerBar(
            value = draftText,
            onValueChange = { draftText = it },
            placeholderText = "Message $peerDisplayName...",
            inputTestTag = "chat_composer_input",
            sendButtonTestTag = "chat_composer_send_button",
            micButtonTestTag = "chat_composer_mic_button",
            supportsVoiceMicWhenEmpty = false,
            onSend = {
                val clean = draftText.trim()
                if (clean.isNotBlank()) {
                    onSendText(clean)
                    draftText = ""
                }
            },
            leadingInlineActions = {
                IconButton(
                    onClick = {
                        val clip = onReadClipboard()
                        if (clip.isNotBlank()) {
                            draftText = if (draftText.isBlank()) clip else "$draftText\n$clip"
                        }
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("chat_composer_paste_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_paste),
                        contentDescription = "Paste Clipboard",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            trailingInlineActions = {
                IconButton(
                    onClick = { filePickerLauncher.launch("*/*") },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("chat_composer_attach_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_attach_file),
                        contentDescription = "Attach Media or File",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (draftText.isBlank()) {
                    IconButton(
                        onClick = {
                            val hasMic = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                            if (hasMic) {
                                onStartVoiceRecording()
                            } else {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_composer_mic_button")
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = "Record Voice Message",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        )
    }
}

@Composable
private fun DeviceChatBubbleCard(
    item: DeviceChatItem,
    hasTail: Boolean,
    isSelected: Boolean,
    isPlayingAudio: Boolean,
    onToggleSelect: () -> Unit,
    onTogglePlayAudio: () -> Unit,
    onOpenFile: () -> Unit
) {
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val contentColor = if (item.isOutgoing) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val secondaryColor = if (item.isOutgoing) {
        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val tickState = remember(item.status, item.savedToDownloads) {
        when (item.status) {
            DeviceChatDeliveryStatus.QUEUED_OFFLINE,
            DeviceChatDeliveryStatus.SENDING,
            DeviceChatDeliveryStatus.DOWNLOADING -> MessengerTickState.QUEUED_OR_SENDING
            DeviceChatDeliveryStatus.READY -> if (item.savedToDownloads) {
                MessengerTickState.READ_OR_SYNCED
            } else {
                MessengerTickState.DELIVERED
            }
            DeviceChatDeliveryStatus.FAILED -> MessengerTickState.FAILED
        }
    }

    AnimatedMessengerBubbleContainer(
        isOutgoing = item.isOutgoing,
        hasTail = hasTail,
        isSelected = isSelected,
        onClick = onToggleSelect,
        onLongClick = onToggleSelect,
        testTag = "chat_bubble_${item.messageId}"
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (item.forwardedFromDeviceName.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_forward),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = "Forwarded from ${item.forwardedFromDeviceName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            when (item.kind) {
                DeviceChatItemKind.TEXT -> {
                    Text(
                        text = item.textBody,
                        style = MaterialTheme.typography.bodyLarge,
                        color = contentColor
                    )
                }
                DeviceChatItemKind.IMAGE -> {
                    val previewBitmap by produceState<ImageBitmap?>(
                        initialValue = item.localFilePath.takeIf { it.isNotBlank() }?.let { ChatPreviewBitmapCache.get(it) },
                        key1 = item.localFilePath,
                        key2 = item.status
                    ) {
                        val path = item.localFilePath
                        if (path.isBlank()) {
                            value = null
                            return@produceState
                        }
                        ChatPreviewBitmapCache.get(path)?.let {
                            value = it
                            return@produceState
                        }
                        value = withContext(Dispatchers.IO) {
                            ChatPreviewBitmapCache.decodeSemaphore.withPermit {
                                ChatPreviewBitmapCache.decodeDownsampled(path)
                            }
                        }
                    }
                    val bmp = previewBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = item.fileName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 210.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onOpenFile() }
                        )
                    } else {
                        MediaFileHeaderRow(icon = painterResource(R.drawable.ic_image), item = item, onClick = onOpenFile)
                    }
                    if (item.textBody.isNotBlank()) {
                        Text(item.textBody, style = MaterialTheme.typography.bodyMedium, color = contentColor)
                    }
                }
                DeviceChatItemKind.VOICE -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(8.dp)
                        ) {
                            FilledTonalIconButton(
                                onClick = onTogglePlayAudio,
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    painter = if (isPlayingAudio) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow),
                                    contentDescription = if (isPlayingAudio) "Pause Voice" else "Play Voice"
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.fileName.ifBlank { "Voice Note" },
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val durSec = (item.voiceDurationMs / 1000L).coerceAtLeast(1L)
                                Text(
                                    text = "${durSec}s · ${RemoteFileAndStreamServer.formatSizeMb(item.fileSizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                DeviceChatItemKind.VIDEO -> {
                    MediaFileHeaderRow(icon = painterResource(R.drawable.ic_videocam), item = item, onClick = onOpenFile)
                }
                DeviceChatItemKind.DOCUMENT -> {
                    MediaFileHeaderRow(icon = painterResource(R.drawable.ic_description), item = item, onClick = onOpenFile)
                }
            }

            AnimatedVisibility(
                visible = item.status == DeviceChatDeliveryStatus.SENDING || item.status == DeviceChatDeliveryStatus.DOWNLOADING
            ) {
                LinearProgressIndicator(
                    progress = { item.progressFraction.coerceIn(0.05f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Compact inline bottom-right timestamp + animated status ticks
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.align(Alignment.End)
            ) {
                if (item.status == DeviceChatDeliveryStatus.QUEUED_OFFLINE || item.status == DeviceChatDeliveryStatus.FAILED) {
                    Text(
                        text = item.status.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.status == DeviceChatDeliveryStatus.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            secondaryColor
                        }
                    )
                }
                Text(
                    text = timeFmt.format(Date(item.timestampMs)),
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryColor
                )
                MessengerDeliveryStatusTicks(
                    state = tickState,
                    isOutgoing = item.isOutgoing
                )
            }
        }
    }
}

@Composable
private fun MediaFileHeaderRow(
    icon: androidx.compose.ui.graphics.painter.Painter,
    item: DeviceChatItem,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(12.dp)
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.fileName.ifBlank { item.kind.label },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = RemoteFileAndStreamServer.formatSizeMb(item.fileSizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Modal Bottom Sheet for:
 * 1. Forwarding a chat message or media file to any connected or offline saved/available device
 *    (continuing background discovery automatically when forwarding to a non-connected device).
 * 2. Routing external Share Sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) files or text to one or
 *    more selected devices (sending immediately if connected, or queueing in the device's chat thread if offline).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceChatForwardAndExternalShareSheet(
    forwardCandidate: DeviceChatItem?,
    pendingExternalShare: PendingExternalShareRequest?,
    connectedPeers: List<PeerDeviceState>,
    savedPeers: List<SavedPeerRecord>,
    discoveredBtDevices: List<DiscoveredBtDevice>,
    discoveredLanPeers: List<DiscoveredLanPeer>,
    discoveredWifiDirectPeers: List<WifiDirectPeerInfo>,
    onConfirmForwardToPeer: (targetPeerId: String, targetDisplayName: String) -> Unit,
    onConfirmExternalShareToPeers: (List<Pair<String, String>>) -> Unit,
    onDismiss: () -> Unit
) {
    if (forwardCandidate == null && pendingExternalShare == null) return

    data class ShareTargetOption(
        val peerId: String,
        val displayName: String,
        val statusLabel: String,
        val isConnected: Boolean
    )

    val targets = remember(connectedPeers, savedPeers, discoveredBtDevices, discoveredLanPeers, discoveredWifiDirectPeers) {
        val map = LinkedHashMap<String, ShareTargetOption>()
        connectedPeers.forEach { p ->
            val id = p.deviceId.trim()
            if (id.isNotBlank()) {
                map[id] = ShareTargetOption(
                    peerId = id,
                    displayName = p.customAliasName?.takeIf { it.isNotBlank() } ?: p.deviceName,
                    statusLabel = "Connected · Instant Transfer",
                    isConnected = true
                )
            }
        }
        savedPeers.forEach { s ->
            val id = s.deviceId.trim()
            if (id.isNotBlank() && !map.containsKey(id)) {
                map[id] = ShareTargetOption(
                    peerId = id,
                    displayName = s.customName?.takeIf { it.isNotBlank() } ?: id,
                    statusLabel = "Saved (Offline) · Queue & Auto-Send on Connect",
                    isConnected = false
                )
            }
        }
        discoveredLanPeers.forEach { lan ->
            val id = lan.deviceId.ifBlank { lan.host }
            if (id.isNotBlank() && !map.containsKey(id)) {
                map[id] = ShareTargetOption(
                    peerId = id,
                    displayName = lan.deviceName.ifBlank { lan.host },
                    statusLabel = "Available Nearby (Wi-Fi) · Auto-Connect & Send",
                    isConnected = false
                )
            }
        }
        discoveredWifiDirectPeers.forEach { p2p ->
            val id = p2p.peerDeviceId.ifBlank { p2p.deviceAddress }
            if (id.isNotBlank() && !map.containsKey(id)) {
                map[id] = ShareTargetOption(
                    peerId = id,
                    displayName = p2p.deviceName.ifBlank { id },
                    statusLabel = "Available Nearby (Wi-Fi Direct) · Auto-Connect & Send",
                    isConnected = false
                )
            }
        }
        discoveredBtDevices.filter { it.deviceClass != com.omni.bridge.BtDeviceClassIcon.AUDIO }.forEach { bt ->
            val id = bt.peerDeviceId.ifBlank { bt.macAddress }
            if (id.isNotBlank() && !map.containsKey(id)) {
                val rssiPart = if (bt.hasLiveRssi && bt.rssi < 0) " (${bt.rssi} dBm)" else ""
                map[id] = ShareTargetOption(
                    peerId = id,
                    displayName = bt.name.ifBlank { bt.macAddress },
                    statusLabel = "Available Nearby (Bluetooth$rssiPart) · Auto-Connect & Send",
                    isConnected = false
                )
            }
        }
        map.values.toList()
    }

    val selectedTargetIds = remember(targets) {
        mutableStateListOf<String>().apply {
            targets.firstOrNull { it.isConnected }?.peerId?.let { add(it) }
                ?: targets.firstOrNull()?.peerId?.let { add(it) }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Default.Share, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = if (forwardCandidate != null) {
                        "Forward to Device Chat"
                    } else {
                        val fileCount = pendingExternalShare?.uris?.size ?: 0
                        if (fileCount > 0) "Share $fileCount File(s) to Device(s)" else "Share Text to Device(s)"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (targets.isEmpty()) {
                Text(
                    text = "Searching nearby devices in the background... Pair or turn on a device to send.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.heightIn(max = 320.dp)
                ) {
                    items(targets, key = { it.peerId }) { option ->
                        val isSelected = selectedTargetIds.contains(option.peerId)
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (forwardCandidate != null) {
                                        onConfirmForwardToPeer(option.peerId, option.displayName)
                                    } else {
                                        if (isSelected) selectedTargetIds.remove(option.peerId)
                                        else selectedTargetIds.add(option.peerId)
                                    }
                                }
                                .testTag("share_target_${option.peerId}")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = option.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = option.statusLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (pendingExternalShare != null) {
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { checked ->
                                            if (checked && !selectedTargetIds.contains(option.peerId)) {
                                                selectedTargetIds.add(option.peerId)
                                            } else if (!checked) {
                                                selectedTargetIds.remove(option.peerId)
                                            }
                                        }
                                    )
                                } else {
                                    Icon(
                                        painterResource(R.drawable.ic_forward),
                                        contentDescription = "Forward"
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (pendingExternalShare != null && targets.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = {
                            val chosen = targets.filter { selectedTargetIds.contains(it.peerId) }
                                .map { it.peerId to it.displayName }
                            if (chosen.isNotEmpty()) {
                                onConfirmExternalShareToPeers(chosen)
                            }
                        },
                        enabled = selectedTargetIds.isNotEmpty(),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.weight(1f).testTag("confirm_external_share_button")
                    ) {
                        Text("Send / Queue (${selectedTargetIds.size})")
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun openLocalChatMediaFile(context: Context, item: DeviceChatItem) {
    if (item.localFilePath.isBlank()) return
    val file = File(item.localFilePath)
    if (!file.exists()) return
    runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val mime = item.mimeType.ifBlank { RemoteFileAndStreamServer.guessMimeType(file.name) }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
