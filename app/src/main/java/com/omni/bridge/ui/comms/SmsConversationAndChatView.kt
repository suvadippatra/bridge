package com.omni.bridge.ui.comms

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.PersonalDataSyncManager
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.SmsMessageEntry
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.ui.components.CompactSearchBar

fun resolveThreadMessages(
    personalData: PersonalDataUiState,
    threadId: Long?,
    address: String
): List<SmsMessageEntry> {
    if (threadId != null && threadId > 0L) {
        val byMap = personalData.threadMessagesByThreadId[threadId]
        if (!byMap.isNullOrEmpty()) return byMap.sortedBy { it.timestampMs }
    }
    if (personalData.activeThreadMessages.isNotEmpty()) {
        return personalData.activeThreadMessages.sortedBy { it.timestampMs }
    }
    val summary = personalData.smsThreads.firstOrNull {
        (threadId != null && it.threadId == threadId) || it.address == address
    }
    return summary?.recentMessages?.sortedBy { it.timestampMs } ?: emptyList()
}

/**
 * Strips raw carrier RCS/MMS MIME tags (such as `[MMS: application/vnd.gsma.botmessage.v1.0+json]`
 * or `application/vnd.wap.multipart.related`) and extracts human-readable text or a clean badge.
 */
fun formatCleanSmsOrRcsSnippet(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val withoutMmsMimeTag = trimmed
        .replace(Regex("""\[MMS:\s*application/[^\]]+\]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""application/vnd\.gsma\.[a-zA-Z0-9._+-]+""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""application/vnd\.wap\.[a-zA-Z0-9._+-]+""", RegexOption.IGNORE_CASE), "")
        .trim()
    if (withoutMmsMimeTag.isNotEmpty()) {
        return withoutMmsMimeTag
    }
    return "📎 Rich Media / RCS Attachment"
}

@Composable
fun SmsThreadsListView(
    smsThreads: List<SmsThreadSummary>,
    hasMore: Boolean,
    activeChatAddress: String?,
    onSelectThread: (SmsThreadSummary) -> Unit,
    onSyncSmsThreads: () -> Unit,
    onLoadOlder: () -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val filteredThreads = remember(smsThreads, searchQuery) {
        val clean = searchQuery.trim()
        if (clean.isEmpty()) smsThreads
        else smsThreads.filter { thread ->
            (thread.contactName?.contains(clean, ignoreCase = true) == true) ||
                thread.address.contains(clean, ignoreCase = true) ||
                thread.snippet.contains(clean, ignoreCase = true)
        }
    }

    val listState = rememberLazyListState()
    var lastTriggeredSize by remember { mutableIntStateOf(-1) }
    LaunchedEffect(hasMore, filteredThreads.size) {
        snapshotFlow {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            hasMore && total > 0 && lastVisible >= total - 5
        }.collect { nearBottom ->
            if (nearBottom && lastTriggeredSize != filteredThreads.size) {
                lastTriggeredSize = filteredThreads.size
                onLoadOlder()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        CompactSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            placeholder = "Search messages...",
            testTag = "messages_search_input",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )

        if (filteredThreads.isEmpty()) {
            EmptyCommsPlaceholder(
                title = if (smsThreads.isEmpty()) "No SMS Conversations Yet" else "No Matching Messages",
                subtitle = if (smsThreads.isEmpty()) {
                    "Sync SMS threads from your SIM Host to read and reply."
                } else {
                    "Try a different contact name, phone number, or keyword."
                },
                actionLabel = "Sync SMS Inbox",
                actionTag = "sync_sms_button",
                onAction = onSyncSmsThreads
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().testTag("sms_threads_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredThreads, key = { it.threadId }) { thread ->
                    val displayName = thread.contactName?.takeIf { it.isNotBlank() } ?: thread.address
                    val initial = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                    val isSelected = activeChatAddress == thread.address
                    val cleanSnippet = remember(thread.snippet) { formatCleanSmsOrRcsSnippet(thread.snippet) }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectThread(thread) }
                            .testTag("sms_item_${thread.threadId}"),
                        shape = RoundedCornerShape(18.dp),
                        color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = initial,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.weight(1f, fill = false)
                                    ) {
                                        Text(
                                            text = displayName,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (thread.hasMms) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.tertiaryContainer
                                            ) {
                                                Text(
                                                    text = "RCS/MMS",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = formatShortTimestamp(thread.lastTimestampMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = cleanSnippet,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (thread.unreadCount > 0) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "${thread.unreadCount}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (hasMore) {
                    item {
                        OutlinedButton(
                            onClick = onLoadOlder,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                                .testTag("load_older_sms_button")
                        ) {
                            Text("Load Older Conversations", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DrillDownSmsChatThreadView(
    address: String,
    senderName: String?,
    messages: List<SmsMessageEntry>,
    draftBody: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onCallSender: () -> Unit,
    onBack: () -> Unit,
    showBackButton: Boolean,
    onCopyOtp: (String) -> Unit = {},
    activeSpeakingMessageId: Long? = null,
    onSpeakMessage: (messageId: Long, senderDisplayName: String, body: String) -> Unit = { _, _, _ -> },
    onStopSpeaking: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val resolvedSenderLabel = if (!senderName.isNullOrBlank()) senderName else address
    var selectedSmsId by remember(address) { mutableStateOf<Long?>(null) }

    val selectedSms = remember(messages, selectedSmsId) {
        messages.firstOrNull { it.messageId == selectedSmsId }
    }

    // Verified OTP check on incoming messages
    val latestVerifiedOtp = remember(messages) {
        messages.lastOrNull { !it.isOutgoing }?.let { msg ->
            PersonalDataSyncManager.extractOtpCode(msg.body)
        }
    }
    val latestIncomingMessage = remember(messages) {
        messages.lastOrNull { !it.isOutgoing && it.body.isNotBlank() }
            ?: messages.lastOrNull { it.body.isNotBlank() }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(messages.lastIndex) }
        }
    }

    val showJumpToBottom by remember(messages.size) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            messages.size > 4 && lastVisible < messages.lastIndex - 1
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .testTag("sms_chat_thread_view")
    ) {
        // Chat Thread Top Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (showBackButton) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("sms_chat_back_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else {
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = resolvedSenderLabel.trim().take(1).uppercase().ifBlank { "#" },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = resolvedSenderLabel,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!senderName.isNullOrBlank() && senderName != address) {
                            Text(
                                text = address,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    AnimatedVisibility(
                        visible = latestIncomingMessage != null,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        latestIncomingMessage?.let { incoming ->
                            val isThreadSpeaking = activeSpeakingMessageId != null
                            IconButton(
                                onClick = {
                                    if (isThreadSpeaking) {
                                        onStopSpeaking()
                                    } else {
                                        val speakerLabel = if (incoming.isOutgoing) "You" else resolvedSenderLabel
                                        onSpeakMessage(
                                            incoming.messageId,
                                            speakerLabel,
                                            formatCleanSmsOrRcsSnippet(incoming.body)
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("sms_chat_speak_latest_button")
                            ) {
                                Icon(
                                    painter = if (isThreadSpeaking) painterResource(R.drawable.ic_stop) else painterResource(R.drawable.ic_volume_up),
                                    contentDescription = if (isThreadSpeaking) "Stop voice read-aloud" else "Read latest SMS aloud",
                                    tint = if (isThreadSpeaking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = onCallSender,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("sms_chat_call_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Call,
                            contentDescription = "Call $address",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Slide-in contextual action bar when an SMS bubble is selected
        MessengerContextualActionBar(
            visible = selectedSms != null,
            selectedPreviewText = selectedSms?.let { formatCleanSmsOrRcsSnippet(it.body) }.orEmpty(),
            onDismissSelection = { selectedSmsId = null },
            onCopyText = selectedSms?.let { msg ->
                {
                    val clean = formatCleanSmsOrRcsSnippet(msg.body)
                    copyToClipboard(context, "SMS", clean)
                    selectedSmsId = null
                }
            },
            onSpeakOrStop = selectedSms?.let { msg ->
                {
                    val isSpeakingThis = activeSpeakingMessageId == msg.messageId
                    if (isSpeakingThis) {
                        onStopSpeaking()
                    } else {
                        val speakerLabel = if (msg.isOutgoing) "You" else resolvedSenderLabel
                        onSpeakMessage(msg.messageId, speakerLabel, formatCleanSmsOrRcsSnippet(msg.body))
                    }
                }
            },
            isSpeaking = selectedSms != null && activeSpeakingMessageId == selectedSms.messageId,
            copyTestTag = selectedSms?.let { "sms_action_copy_${it.messageId}" },
            speakTestTag = selectedSms?.let { "sms_action_speak_${it.messageId}" },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )

        // Verified Real OTP Banner (dismissible with smooth expand/shrink animation)
        var dismissedThreadOtp by remember(latestVerifiedOtp) { mutableStateOf(false) }
        AnimatedVisibility(
            visible = !latestVerifiedOtp.isNullOrBlank() && !dismissedThreadOtp,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clickable {
                                val otp = latestVerifiedOtp.orEmpty()
                                if (otp.isNotBlank()) {
                                    copyToClipboard(context, "OTP", otp)
                                    onCopyOtp(otp)
                                }
                            }
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_key),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Verified OTP: ${latestVerifiedOtp.orEmpty()}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "· Tap to Copy",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    IconButton(
                        onClick = { dismissedThreadOtp = true },
                        modifier = Modifier
                            .size(28.dp)
                            .testTag("dismiss_thread_otp_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss OTP banner",
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

        // Dynamic Material Tonal Wallpaper Canvas + Scrollable Message Bubble History
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            MessengerWallpaperCanvas(modifier = Modifier.fillMaxSize())

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(messages, key = { _, msg -> msg.messageId }) { index, msg ->
                    val prevMsg = messages.getOrNull(index - 1)
                    val showDateDivider = prevMsg == null || !isSameCalendarDay(prevMsg.timestampMs, msg.timestampMs)
                    val isFirstInSenderGroup = showDateDivider || prevMsg.isOutgoing != msg.isOutgoing
                    val isOutgoing = msg.isOutgoing
                    val cleanBody = remember(msg.body) { formatCleanSmsOrRcsSnippet(msg.body) }
                    val isSelected = selectedSmsId == msg.messageId
                    val isMsgSpeaking = activeSpeakingMessageId == msg.messageId

                    val tickState = remember(msg.deliveryState, msg.isRead) {
                        when (msg.deliveryState.uppercase()) {
                            "SENDING", "QUEUED" -> MessengerTickState.QUEUED_OR_SENDING
                            "DELIVERED" -> if (msg.isRead) MessengerTickState.READ_OR_SYNCED else MessengerTickState.DELIVERED
                            "FAILED" -> MessengerTickState.FAILED
                            else -> MessengerTickState.SENT
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem()
                    ) {
                        if (showDateDivider) {
                            MessengerDateDividerPill(
                                label = formatMessengerDateHeader(msg.timestampMs)
                            )
                        } else if (isFirstInSenderGroup) {
                            Spacer(Modifier.height(4.dp))
                        }

                        AnimatedMessengerBubbleContainer(
                            isOutgoing = isOutgoing,
                            hasTail = isFirstInSenderGroup,
                            isSelected = isSelected,
                            onClick = {
                                selectedSmsId = if (selectedSmsId == msg.messageId) null else msg.messageId
                            },
                            onLongClick = {
                                selectedSmsId = if (selectedSmsId == msg.messageId) null else msg.messageId
                            },
                            testTag = "sms_bubble_${msg.messageId}",
                            maxBubbleWidth = 324.dp
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val mmsSubject = msg.mmsSubject
                                if (msg.isMms && !mmsSubject.isNullOrBlank()) {
                                    Text(
                                        text = mmsSubject,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (cleanBody.isNotBlank()) {
                                    Text(
                                        text = cleanBody,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                if (msg.mmsAttachments.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        msg.mmsAttachments.forEach { part ->
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerLow
                                            ) {
                                                Text(
                                                    text = "📎 ${part.fileName ?: part.contentType}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                val metadataLine = buildSmsMetadataCaption(msg)
                                Row(
                                    modifier = Modifier.align(Alignment.End),
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (cleanBody.isNotBlank()) {
                                        Surface(
                                            shape = CircleShape,
                                            color = if (isMsgSpeaking) {
                                                MaterialTheme.colorScheme.errorContainer
                                            } else {
                                                MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                                            },
                                            modifier = Modifier
                                                .size(24.dp)
                                                .clickable {
                                                    val speakerLabel = if (isOutgoing) "You" else resolvedSenderLabel
                                                    onSpeakMessage(msg.messageId, speakerLabel, cleanBody)
                                                }
                                                .testTag("sms_msg_speak_button_${msg.messageId}")
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    painter = if (isMsgSpeaking) painterResource(R.drawable.ic_stop) else painterResource(R.drawable.ic_volume_up),
                                                    contentDescription = if (isMsgSpeaking) "Stop speaking message" else "Read message aloud",
                                                    tint = if (isMsgSpeaking) {
                                                        MaterialTheme.colorScheme.onErrorContainer
                                                    } else {
                                                        if (isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                    if (msg.isMms) {
                                        Text(
                                            text = "RCS",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            color = if (isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = metadataLine,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (msg.deliveryState == "FAILED") {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            if (isOutgoing) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f) else MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                    MessengerDeliveryStatusTicks(
                                        state = tickState,
                                        isOutgoing = isOutgoing
                                    )
                                }
                            }
                        }
                    }
                }
            }

            MessengerJumpToBottomFab(
                visible = showJumpToBottom,
                onClick = {
                    coroutineScope.launch {
                        if (messages.isNotEmpty()) {
                            runCatching { listState.animateScrollToItem(messages.lastIndex) }
                        }
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp)
            )
        }

        // Bottom Persistent Messenger Pill Composer Bar
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            ) {
                MessengerComposerBar(
                    value = draftBody,
                    onValueChange = onDraftChange,
                    placeholderText = "Text message via SIM Host...",
                    inputTestTag = "sms_body_input",
                    sendButtonTestTag = "send_sms_button",
                    supportsVoiceMicWhenEmpty = false,
                    onSend = onSend
                )
            }
        }
    }
}

private fun buildSmsMetadataCaption(msg: SmsMessageEntry): String {
    val simSuffix = when {
        msg.simSlotLabel.isNotBlank() -> " · ${msg.simSlotLabel}"
        msg.simSlotIndex >= 0 -> " · SIM ${msg.simSlotIndex + 1}"
        else -> ""
    }
    return if (msg.isOutgoing) {
        val sentTs = if (msg.sentTimestampMs > 0L) msg.sentTimestampMs else msg.timestampMs
        val sentStr = formatShortTimestamp(sentTs)
        when (msg.deliveryState.uppercase()) {
            "DELIVERED" -> {
                val delivTs = if (msg.deliveredTimestampMs > 0L) msg.deliveredTimestampMs else sentTs
                val delivTimeOnly = formatTimeOnly(delivTs)
                "Sent $sentStr · Delivered $delivTimeOnly ✓✓$simSuffix"
            }
            "SENDING" -> "Sending $sentStr ⏳$simSuffix"
            "FAILED" -> "Failed $sentStr ⚠$simSuffix"
            else -> "Sent $sentStr ✓$simSuffix"
        }
    } else {
        val rxTs = if (msg.deliveredTimestampMs > 0L) msg.deliveredTimestampMs else msg.timestampMs
        "Received ${formatShortTimestamp(rxTs)}$simSuffix"
    }
}

private fun formatTimeOnly(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    return try {
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(timestampMs))
    } catch (_: Exception) {
        formatShortTimestamp(timestampMs)
    }
}
