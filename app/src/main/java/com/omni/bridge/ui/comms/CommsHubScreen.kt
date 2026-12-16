package com.omni.bridge.ui.comms

import com.omni.bridge.R
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.CallBridgeState
import com.omni.bridge.CallSyncState
import com.omni.bridge.ControlPacket
import com.omni.bridge.DataSyncScope
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.TopologyMode
import com.omni.bridge.ui.components.ResizableSplitPane
import com.omni.bridge.ui.viewmodel.CommsSourceTarget

enum class CommsWorkspaceMode {
    ALL,
    CALLS_ONLY,
    SMS_ONLY
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommsHubScreen(
    callState: CallBridgeState,
    personalData: PersonalDataUiState,
    peerName: String = "SIM Host",
    isExpanded: Boolean = false,
    workspaceMode: CommsWorkspaceMode = CommsWorkspaceMode.ALL,
    dismissedCapabilityNotice: Boolean = true,
    onDismissCapabilityNotice: () -> Unit = {},
    onDialNumber: (number: String, simSlotIndex: Int) -> Unit,
    onSendSms: (address: String, body: String, threadId: Long?, simSlotIndex: Int) -> Unit,
    onSelectSmsThread: (Long, String?) -> Unit = { _, _ -> },
    onSyncContacts: () -> Unit,
    onSyncCallHistory: () -> Unit,
    onSyncSmsThreads: () -> Unit,
    onLoadOlderPage: (DataSyncScope) -> Unit = {},
    onCopyOtp: (String) -> Unit = {},
    onMutateContact: (ControlPacket.RemoteContactMutationCommand) -> Unit = {},
    onDeleteCallLog: (Long) -> Unit = {},
    onSwitchToSmsTab: (() -> Unit)? = null,
    activeCommsSource: CommsSourceTarget = CommsSourceTarget.RemotePeer("", peerName),
    hasConnectedPeer: Boolean = true,
    isLocalDefaultDialerOrSms: Boolean = false,
    topologyMode: TopologyMode = TopologyMode.SIMULTANEOUS,
    simSlotLabels: List<String> = emptyList(),
    selectedSimSlotIndex: Int = -1,
    onSelectSimSlotIndex: (Int) -> Unit = {},
    onSelectCommsSource: (CommsSourceTarget) -> Unit = {},
    onSendDtmf: (Char) -> Unit = {},
    activeSpeakingSmsMessageId: Long? = null,
    onSpeakSmsMessage: (messageId: Long, senderDisplayName: String, body: String) -> Unit = { _, _, _ -> },
    onStopSpeakingSms: () -> Unit = {},
    forceSingleColumnInRightPane: Boolean = false
) {
    val context = LocalContext.current
    val isTabletLayout = isExpanded && !forceSingleColumnInRightPane

    var selectedSection by remember(workspaceMode) {
        mutableIntStateOf(if (workspaceMode == CommsWorkspaceMode.SMS_ONLY) 2 else 0)
    }
    var dialInput by remember { mutableStateOf("") }
    var showDialpadSheet by remember { mutableStateOf(false) }

    var activeChatThreadId by remember { mutableStateOf<Long?>(null) }
    var activeChatAddress by remember { mutableStateOf<String?>(null) }
    var activeChatName by remember { mutableStateOf<String?>(null) }
    var showNewMessageDialog by remember { mutableStateOf(false) }
    var newMessageRecipient by remember { mutableStateOf("") }
    var smsDraftBody by remember { mutableStateOf("") }
    var otpBannerDismissed by remember(personalData.latestOtp?.code) { mutableStateOf(false) }
    var localDismissedNotice by rememberSaveable { mutableStateOf(false) }
    var contactSearchQuery by remember { mutableStateOf("") }
    var expandedCallLogId by remember { mutableStateOf<Long?>(null) }

    // Dual-SIM "Ask Which SIM" popup state
    var pendingSimPromptDialNumber by remember { mutableStateOf<String?>(null) }
    var pendingSimPromptSms by remember { mutableStateOf<Triple<String, String, Long?>?>(null) }
    val effectiveSimLabels = remember(simSlotLabels) {
        if (simSlotLabels.size >= 2) simSlotLabels else listOf("SIM 1", "SIM 2")
    }
    val isInCallActive = callState.activeCall != null &&
        callState.activeCall.state != CallSyncState.IDLE &&
        callState.activeCall.state != CallSyncState.DISCONNECTED
    val isReadOnlyOffline = !hasConnectedPeer && activeCommsSource !is CommsSourceTarget.ThisDeviceLocalSim

    // Automatically request call logs, contacts, and SMS threads on first mount if empty and online
    LaunchedEffect(peerName, isReadOnlyOffline) {
        if (!isReadOnlyOffline) {
            if (personalData.callHistory.isEmpty()) onSyncCallHistory()
            if (personalData.smsThreads.isEmpty()) onSyncSmsThreads()
            if (personalData.contacts.isEmpty()) onSyncContacts()
        }
    }

    fun triggerDialWithSimCheck(number: String) {
        val clean = number.trim()
        if (clean.isEmpty()) return
        if (selectedSimSlotIndex == -1 && simSlotLabels.size >= 2) {
            pendingSimPromptDialNumber = clean
        } else {
            onDialNumber(clean, selectedSimSlotIndex)
        }
    }

    fun triggerSendSmsWithSimCheck(addr: String, body: String, tid: Long?) {
        if (body.isBlank()) return
        if (selectedSimSlotIndex == -1 && simSlotLabels.size >= 2) {
            pendingSimPromptSms = Triple(addr, body, tid)
        } else {
            onSendSms(addr, body, tid, selectedSimSlotIndex)
        }
    }

    if (!isTabletLayout && activeChatAddress != null && selectedSection == 2) {
        BackHandler {
            activeChatThreadId = null
            activeChatAddress = null
            activeChatName = null
        }
    } else if (!isTabletLayout && showDialpadSheet) {
        BackHandler { showDialpadSheet = false }
    }

    val latestOtp = personalData.latestOtp

    Box(modifier = Modifier.fillMaxSize().testTag("keypad_dialer_card")) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Floating Copy OTP Chip
            AnimatedVisibility(
                visible = latestOtp != null && latestOtp.code.isNotBlank() && !otpBannerDismissed,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                latestOtp?.let { otp ->
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .testTag("live_otp_alert_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        onCopyOtp(otp.code)
                                        copyToClipboard(context, "OTP", otp.code)
                                    }
                                    .testTag("copy_otp_button")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_key),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Copy OTP: ${otp.code}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Text(
                                    text = "· ${otp.sender}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = { otpBannerDismissed = true },
                                modifier = Modifier
                                    .size(28.dp)
                                    .testTag("dismiss_otp_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss OTP",
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Dismissible Notice Pill (never permanent or non-removable!)
            AnimatedVisibility(
                visible = !dismissedCapabilityNotice && !localDismissedNotice,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("comms_capability_notice_card")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Calls, SMS, Caller ID & OTP stay bridged automatically.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                localDismissedNotice = true
                                onDismissCapabilityNotice()
                            },
                            modifier = Modifier
                                .size(28.dp)
                                .testTag("dismiss_comms_capability_notice")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss Notice",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // Clean 3-Segment Navigation Row ([Recents] [Contacts] [Messages] — Mesh sub-tab removed; zero truncation!)
            if (isTabletLayout || activeChatAddress == null || selectedSection != 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.weight(1f)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (workspaceMode != CommsWorkspaceMode.SMS_ONLY) {
                                CommsSegmentButton(
                                    label = "Recents",
                                    icon = painterResource(R.drawable.ic_history),
                                    selected = selectedSection == 0,
                                    onClick = { selectedSection = 0 },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("comms_subtab_0")
                                )
                                CommsSegmentButton(
                                    label = "Contacts",
                                    icon = rememberVectorPainter(Icons.Default.Person),
                                    selected = selectedSection == 1,
                                    onClick = { selectedSection = 1 },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("comms_subtab_1")
                                )
                            }
                            if (workspaceMode != CommsWorkspaceMode.CALLS_ONLY) {
                                CommsSegmentButton(
                                    label = if (workspaceMode == CommsWorkspaceMode.SMS_ONLY) "SMS & OTP" else "Messages",
                                    icon = painterResource(R.drawable.ic_message),
                                    selected = selectedSection == 2,
                                    onClick = { selectedSection = 2 },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("comms_subtab_2")
                                )
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = hasConnectedPeer && activeCommsSource !is CommsSourceTarget.ThisDeviceLocalSim,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally()
                    ) {
                        IconButton(
                            onClick = {
                                when (selectedSection) {
                                    0 -> onSyncCallHistory()
                                    1 -> onSyncContacts()
                                    2 -> onSyncSmsThreads()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("comms_sync_refresh_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_sync),
                                contentDescription = "Sync Now",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Compact Dual-SIM Selector Pill Row on Calls / Recents View (only when 2+ SIMs exist)
            AnimatedVisibility(
                visible = selectedSection == 0 && simSlotLabels.size >= 2,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp)
                        .testTag("calls_sim_selector_row"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val simOptions = listOf(
                        -1 to "Auto SIM",
                        0 to effectiveSimLabels.getOrElse(0) { "SIM 1" },
                        1 to effectiveSimLabels.getOrElse(1) { "SIM 2" }
                    )
                    simOptions.forEach { (slotIndex, label) ->
                        val selected = selectedSimSlotIndex == slotIndex
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectSimSlotIndex(slotIndex) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sim_card),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag(
                                if (slotIndex == -1) "calls_sim_pill_auto" else "calls_sim_pill_$slotIndex"
                            )
                        )
                    }
                }
            }

            // Main Content
            if (isTabletLayout) {
                ResizableSplitPane(
                    initialSplitFraction = 0.44f,
                    minSplitFraction = 0.28f,
                    maxSplitFraction = 0.68f,
                    splitKey = "tablet_comms_split_pane_$selectedSection",
                    modifier = Modifier.fillMaxSize().testTag("tablet_comms_split_pane"),
                    leftPane = {
                        when (selectedSection) {
                            0 -> RecentsListView(
                                callLogs = personalData.callHistory,
                                hasMore = personalData.hasMoreCallHistory,
                                expandedCallLogId = expandedCallLogId,
                                isReadOnlyOffline = isReadOnlyOffline,
                                onToggleExpand = { id -> expandedCallLogId = if (expandedCallLogId == id) null else id },
                                onCallNumber = { if (!isReadOnlyOffline) triggerDialWithSimCheck(it) },
                                onMessageNumber = { num, name ->
                                    if (!isReadOnlyOffline) {
                                        if (workspaceMode == CommsWorkspaceMode.CALLS_ONLY && onSwitchToSmsTab != null) {
                                            onSwitchToSmsTab()
                                        } else {
                                            selectedSection = 2
                                            val t = personalData.smsThreads.firstOrNull { it.address == num }
                                            activeChatThreadId = t?.threadId ?: 0L
                                            activeChatAddress = num
                                            activeChatName = name ?: t?.contactName
                                            onSelectSmsThread(activeChatThreadId ?: 0L, num)
                                        }
                                    }
                                },
                                onCopyNumber = { copyToClipboard(context, "Phone Number", it) },
                                onDeleteCallLog = { if (!isReadOnlyOffline) onDeleteCallLog(it) },
                                onSyncCallHistory = onSyncCallHistory,
                                onLoadOlder = { onLoadOlderPage(DataSyncScope.CALL_HISTORY) }
                            )
                            1 -> ContactsListView(
                                contacts = personalData.contacts,
                                hasMore = personalData.hasMoreContacts,
                                peerName = peerName,
                                searchQuery = contactSearchQuery,
                                isReadOnlyOffline = isReadOnlyOffline,
                                onSearchQueryChange = { contactSearchQuery = it },
                                onCallNumber = { if (!isReadOnlyOffline) triggerDialWithSimCheck(it) },
                                onMessageNumber = { num, name ->
                                    if (!isReadOnlyOffline) {
                                        selectedSection = 2
                                        val t = personalData.smsThreads.firstOrNull { it.address == num }
                                        activeChatThreadId = t?.threadId ?: 0L
                                        activeChatAddress = num
                                        activeChatName = name
                                        onSelectSmsThread(activeChatThreadId ?: 0L, num)
                                    }
                                },
                                onMutateContact = { if (!isReadOnlyOffline) onMutateContact(it) },
                                onSyncContacts = onSyncContacts,
                                onLoadOlder = { onLoadOlderPage(DataSyncScope.CONTACTS) }
                            )
                            2 -> SmsThreadsListView(
                                smsThreads = personalData.smsThreads,
                                hasMore = personalData.hasMoreSmsThreads,
                                activeChatAddress = activeChatAddress,
                                onSelectThread = { t ->
                                    activeChatThreadId = t.threadId
                                    activeChatAddress = t.address
                                    activeChatName = t.contactName
                                    onSelectSmsThread(t.threadId, t.address)
                                },
                                onSyncSmsThreads = onSyncSmsThreads,
                                onLoadOlder = { onLoadOlderPage(DataSyncScope.SMS_THREADS) }
                            )
                        }
                    },
                    rightPane = {
                        if (selectedSection == 2 && activeChatAddress != null) {
                            val messages = resolveThreadMessages(personalData, activeChatThreadId, activeChatAddress!!)
                            DrillDownSmsChatThreadView(
                                address = activeChatAddress!!,
                                senderName = activeChatName,
                                messages = messages,
                                draftBody = smsDraftBody,
                                onDraftChange = { smsDraftBody = it },
                                onSend = {
                                    if (smsDraftBody.isNotBlank()) {
                                        triggerSendSmsWithSimCheck(activeChatAddress!!, smsDraftBody, activeChatThreadId)
                                        smsDraftBody = ""
                                    }
                                },
                                onCallSender = { triggerDialWithSimCheck(activeChatAddress!!) },
                                onBack = {
                                    activeChatThreadId = null
                                    activeChatAddress = null
                                    activeChatName = null
                                },
                                showBackButton = false,
                                onCopyOtp = onCopyOtp,
                                activeSpeakingMessageId = activeSpeakingSmsMessageId,
                                onSpeakMessage = onSpeakSmsMessage,
                                onStopSpeaking = onStopSpeakingSms
                            )
                        } else if (isReadOnlyOffline) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("tablet_offline_dialpad_placeholder")
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Call,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.size(30.dp)
                                        )
                                        Text(
                                            text = "Device Disconnected",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        } else {
                            NativeT9DialpadView(
                                dialInput = dialInput,
                                contacts = personalData.contacts,
                                peerName = peerName,
                                onDialInputChange = { dialInput = it },
                                onCallPressed = { if (dialInput.isNotBlank()) triggerDialWithSimCheck(dialInput) },
                                isInCallDtmfMode = isInCallActive,
                                onSendDtmf = onSendDtmf,
                                simSlotLabels = simSlotLabels,
                                selectedSimSlotIndex = selectedSimSlotIndex,
                                onSelectSimSlotIndex = onSelectSimSlotIndex,
                                showSimSelector = selectedSection != 0
                            )
                        }
                    }
                )
            } else {
                when (selectedSection) {
                    0 -> RecentsListView(
                        callLogs = personalData.callHistory,
                        hasMore = personalData.hasMoreCallHistory,
                        expandedCallLogId = expandedCallLogId,
                        isReadOnlyOffline = isReadOnlyOffline,
                        onToggleExpand = { id -> expandedCallLogId = if (expandedCallLogId == id) null else id },
                        onCallNumber = { if (!isReadOnlyOffline) triggerDialWithSimCheck(it) },
                        onMessageNumber = { num, name ->
                            if (!isReadOnlyOffline) {
                                selectedSection = 2
                                val t = personalData.smsThreads.firstOrNull { it.address == num }
                                activeChatThreadId = t?.threadId ?: 0L
                                activeChatAddress = num
                                activeChatName = name ?: t?.contactName
                                onSelectSmsThread(activeChatThreadId ?: 0L, num)
                            }
                        },
                        onCopyNumber = { copyToClipboard(context, "Phone Number", it) },
                        onDeleteCallLog = { if (!isReadOnlyOffline) onDeleteCallLog(it) },
                        onSyncCallHistory = onSyncCallHistory,
                        onLoadOlder = { onLoadOlderPage(DataSyncScope.CALL_HISTORY) }
                    )
                    1 -> ContactsListView(
                        contacts = personalData.contacts,
                        hasMore = personalData.hasMoreContacts,
                        peerName = peerName,
                        searchQuery = contactSearchQuery,
                        isReadOnlyOffline = isReadOnlyOffline,
                        onSearchQueryChange = { contactSearchQuery = it },
                        onCallNumber = { if (!isReadOnlyOffline) triggerDialWithSimCheck(it) },
                        onMessageNumber = { num, name ->
                            if (!isReadOnlyOffline) {
                                selectedSection = 2
                                val t = personalData.smsThreads.firstOrNull { it.address == num }
                                activeChatThreadId = t?.threadId ?: 0L
                                activeChatAddress = num
                                activeChatName = name
                                onSelectSmsThread(activeChatThreadId ?: 0L, num)
                            }
                        },
                        onMutateContact = { if (!isReadOnlyOffline) onMutateContact(it) },
                        onSyncContacts = onSyncContacts,
                        onLoadOlder = { onLoadOlderPage(DataSyncScope.CONTACTS) }
                    )
                    2 -> {
                        if (activeChatAddress != null) {
                            val messages = resolveThreadMessages(personalData, activeChatThreadId, activeChatAddress!!)
                            DrillDownSmsChatThreadView(
                                address = activeChatAddress!!,
                                senderName = activeChatName,
                                messages = messages,
                                draftBody = smsDraftBody,
                                onDraftChange = { smsDraftBody = it },
                                onSend = {
                                    if (smsDraftBody.isNotBlank()) {
                                        triggerSendSmsWithSimCheck(activeChatAddress!!, smsDraftBody, activeChatThreadId)
                                        smsDraftBody = ""
                                    }
                                },
                                onCallSender = { triggerDialWithSimCheck(activeChatAddress!!) },
                                onBack = {
                                    activeChatThreadId = null
                                    activeChatAddress = null
                                    activeChatName = null
                                },
                                showBackButton = true,
                                onCopyOtp = onCopyOtp,
                                activeSpeakingMessageId = activeSpeakingSmsMessageId,
                                onSpeakMessage = onSpeakSmsMessage,
                                onStopSpeaking = onStopSpeakingSms
                            )
                        } else {
                            SmsThreadsListView(
                                smsThreads = personalData.smsThreads,
                                hasMore = personalData.hasMoreSmsThreads,
                                activeChatAddress = null,
                                onSelectThread = { t ->
                                    activeChatThreadId = t.threadId
                                    activeChatAddress = t.address
                                    activeChatName = t.contactName
                                    onSelectSmsThread(t.threadId, t.address)
                                },
                                onSyncSmsThreads = onSyncSmsThreads,
                                onLoadOlder = { onLoadOlderPage(DataSyncScope.SMS_THREADS) }
                            )
                        }
                    }
                }
            }
        }

        // Floating Action Buttons on Phone (hidden when viewing disconnected peer read-only call info)
        if (!isTabletLayout && !isReadOnlyOffline) {
            if (selectedSection == 0 || selectedSection == 1) {
                FloatingActionButton(
                    onClick = { showDialpadSheet = true },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(20.dp)
                        .testTag("open_dialpad_fab")
                ) {
                    Icon(painterResource(R.drawable.ic_dialpad), contentDescription = "Open Keypad")
                }
            } else if (selectedSection == 2 && activeChatAddress == null) {
                ExtendedFloatingActionButton(
                    onClick = { showNewMessageDialog = true },
                    icon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    text = { Text("New Message") },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(20.dp)
                        .testTag("new_sms_message_fab")
                )
            }
        }

        // Dialpad Bottom Sheet
        if (!isTabletLayout && showDialpadSheet) {
            NativeDialpadModalBottomSheet(
                dialInput = dialInput,
                contacts = personalData.contacts,
                peerName = peerName,
                onDialInputChange = { dialInput = it },
                onCallPressed = {
                    if (dialInput.isNotBlank()) {
                        triggerDialWithSimCheck(dialInput)
                        showDialpadSheet = false
                    }
                },
                onDismissRequest = { showDialpadSheet = false },
                isInCallDtmfMode = isInCallActive,
                onSendDtmf = onSendDtmf,
                simSlotLabels = simSlotLabels,
                selectedSimSlotIndex = selectedSimSlotIndex,
                onSelectSimSlotIndex = onSelectSimSlotIndex
            )
        }

        // Upgraded New SMS Conversation Sheet with Live Contact Search & Inline Contact Picker List
        if (showNewMessageDialog) {
            val matchingContacts = remember(personalData.contacts, newMessageRecipient) {
                val query = newMessageRecipient.trim()
                if (query.isEmpty()) {
                    personalData.contacts.take(30)
                } else {
                    personalData.contacts.filter { c ->
                        c.displayName.contains(query, ignoreCase = true) ||
                            c.phoneNumber.contains(query, ignoreCase = true)
                    }.take(30)
                }
            }

            ModalBottomSheet(
                onDismissRequest = { showNewMessageDialog = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "New Message",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (personalData.contacts.isEmpty()) {
                            FilledTonalButton(
                                onClick = onSyncContacts,
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("new_sms_sync_contacts_button")
                            ) {
                                Icon(painterResource(R.drawable.ic_sync), contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Sync Contacts", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    OutlinedTextField(
                        value = newMessageRecipient,
                        onValueChange = { newMessageRecipient = it },
                        label = { Text("Type name or phone number") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (newMessageRecipient.isNotEmpty()) {
                                IconButton(onClick = { newMessageRecipient = "" }) {
                                    Icon(Icons.Default.Clear, contentDescription = "Clear")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("new_sms_recipient_input")
                    )

                    if (matchingContacts.isNotEmpty()) {
                        Text(
                            text = "Contacts (${matchingContacts.size})",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(matchingContacts, key = { "${it.contactId}_${it.phoneNumber}" }) { contact ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable {
                                            val targetNumber = contact.phoneNumber.trim()
                                            val existingThread = personalData.smsThreads.firstOrNull {
                                                it.address == targetNumber
                                            }
                                            activeChatThreadId = existingThread?.threadId ?: 0L
                                            activeChatAddress = targetNumber
                                            activeChatName = contact.displayName
                                            onSelectSmsThread(activeChatThreadId ?: 0L, targetNumber)
                                            newMessageRecipient = ""
                                            showNewMessageDialog = false
                                        }
                                        .testTag("new_sms_pick_contact_${contact.contactId}")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(36.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = contact.displayName.take(1).uppercase(),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = contact.displayName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = contact.phoneNumber,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = FontFamily.Monospace,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Icon(
                                            painter = painterResource(R.drawable.ic_message),
                                            contentDescription = "Message Contact",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            if (newMessageRecipient.isNotBlank()) {
                                val target = newMessageRecipient.trim()
                                val matchedContact = personalData.contacts.firstOrNull { c ->
                                    c.displayName.equals(target, ignoreCase = true) ||
                                        c.phoneNumber.contains(target) ||
                                        target.contains(c.phoneNumber)
                                }
                                val resolvedNumber = matchedContact?.phoneNumber?.ifBlank { target } ?: target
                                activeChatThreadId = 0L
                                activeChatAddress = resolvedNumber
                                activeChatName = matchedContact?.displayName
                                onSelectSmsThread(0L, resolvedNumber)
                                newMessageRecipient = ""
                                showNewMessageDialog = false
                            }
                        },
                        enabled = newMessageRecipient.isNotBlank(),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text("Start Chat", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }

        // Dual-SIM "Ask Which SIM" Popup Dialog
        if (pendingSimPromptDialNumber != null || pendingSimPromptSms != null) {
            AlertDialog(
                onDismissRequest = {
                    pendingSimPromptDialNumber = null
                    pendingSimPromptSms = null
                },
                title = { Text("Select SIM Card on $peerName", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = if (pendingSimPromptDialNumber != null) {
                                "Choose which SIM card to place the call to ${pendingSimPromptDialNumber}:"
                            } else {
                                "Choose which SIM card to send the SMS to ${pendingSimPromptSms?.first}:"
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(
                            onClick = {
                                onSelectSimSlotIndex(0)
                                pendingSimPromptDialNumber?.let { onDialNumber(it, 0) }
                                pendingSimPromptSms?.let { (addr, body, tid) -> onSendSms(addr, body, tid, 0) }
                                pendingSimPromptDialNumber = null
                                pendingSimPromptSms = null
                            },
                            modifier = Modifier.fillMaxWidth().testTag("prompt_select_sim_1")
                        ) {
                            Icon(painterResource(R.drawable.ic_sim_card), contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(effectiveSimLabels.getOrElse(0) { "SIM 1" }, maxLines = 1, softWrap = false)
                        }
                        FilledTonalButton(
                            onClick = {
                                onSelectSimSlotIndex(1)
                                pendingSimPromptDialNumber?.let { onDialNumber(it, 1) }
                                pendingSimPromptSms?.let { (addr, body, tid) -> onSendSms(addr, body, tid, 1) }
                                pendingSimPromptDialNumber = null
                                pendingSimPromptSms = null
                            },
                            modifier = Modifier.fillMaxWidth().testTag("prompt_select_sim_2")
                        ) {
                            Icon(painterResource(R.drawable.ic_sim_card), contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(effectiveSimLabels.getOrElse(1) { "SIM 2" }, maxLines = 1, softWrap = false)
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(
                        onClick = {
                            pendingSimPromptDialNumber = null
                            pendingSimPromptSms = null
                        }
                    ) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun CommsSegmentButton(
    label: String,
    icon: androidx.compose.ui.graphics.painter.Painter,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.heightIn(min = 40.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
