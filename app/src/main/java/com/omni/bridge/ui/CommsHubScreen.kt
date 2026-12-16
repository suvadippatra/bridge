package com.omni.bridge.ui

import androidx.compose.runtime.Composable
import com.omni.bridge.CallBridgeState
import com.omni.bridge.ControlPacket
import com.omni.bridge.DataSyncScope
import com.omni.bridge.PersonalDataUiState
import com.omni.bridge.TopologyMode
import com.omni.bridge.ui.comms.CommsHubScreen as DelegateCommsHubScreen
import com.omni.bridge.ui.viewmodel.CommsSourceTarget

typealias CommsWorkspaceMode = com.omni.bridge.ui.comms.CommsWorkspaceMode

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
    preferredSimSlot: Int = selectedSimSlotIndex,
    onSelectSimSlotIndex: (Int) -> Unit = {},
    onSelectPreferredSimSlot: (Int) -> Unit = onSelectSimSlotIndex,
    onSelectCommsSource: (CommsSourceTarget) -> Unit = {},
    onSendDtmf: (Char) -> Unit = {},
    activeSpeakingSmsMessageId: Long? = null,
    onSpeakSmsMessage: (messageId: Long, senderDisplayName: String, body: String) -> Unit = { _, _, _ -> },
    onStopSpeakingSms: () -> Unit = {},
    forceSingleColumnInRightPane: Boolean = false
) {
    val activeSlot = if (selectedSimSlotIndex != -1) selectedSimSlotIndex else preferredSimSlot
    DelegateCommsHubScreen(
        callState = callState,
        personalData = personalData,
        peerName = peerName,
        isExpanded = isExpanded,
        workspaceMode = workspaceMode,
        dismissedCapabilityNotice = dismissedCapabilityNotice,
        onDismissCapabilityNotice = onDismissCapabilityNotice,
        onDialNumber = onDialNumber,
        onSendSms = onSendSms,
        onSelectSmsThread = onSelectSmsThread,
        onSyncContacts = onSyncContacts,
        onSyncCallHistory = onSyncCallHistory,
        onSyncSmsThreads = onSyncSmsThreads,
        onLoadOlderPage = onLoadOlderPage,
        onCopyOtp = onCopyOtp,
        onMutateContact = onMutateContact,
        onDeleteCallLog = onDeleteCallLog,
        onSwitchToSmsTab = onSwitchToSmsTab,
        activeCommsSource = activeCommsSource,
        hasConnectedPeer = hasConnectedPeer,
        isLocalDefaultDialerOrSms = isLocalDefaultDialerOrSms,
        topologyMode = topologyMode,
        simSlotLabels = simSlotLabels,
        selectedSimSlotIndex = activeSlot,
        onSelectSimSlotIndex = { slot ->
            onSelectSimSlotIndex(slot)
            onSelectPreferredSimSlot(slot)
        },
        onSelectCommsSource = onSelectCommsSource,
        onSendDtmf = onSendDtmf,
        activeSpeakingSmsMessageId = activeSpeakingSmsMessageId,
        onSpeakSmsMessage = onSpeakSmsMessage,
        onStopSpeakingSms = onStopSpeakingSms,
        forceSingleColumnInRightPane = forceSingleColumnInRightPane
    )
}
