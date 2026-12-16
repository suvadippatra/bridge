package com.omni.bridge.ui.viewmodel

import android.app.Application
import com.omni.bridge.ControlPacket
import com.omni.bridge.PeerDeviceState
import com.omni.bridge.RemoteFileAndStreamServer
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.files.MediaBucketFilter
import com.omni.bridge.telephony.OmniContactsAndCallsEngine
import com.omni.bridge.telephony.OmniSmsMmsEngine
import com.omni.bridge.transport.TransportRouter
import com.omni.bridge.ui.BridgeUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * Coordinates local-SIM contacts/calls/SMS operations and per-peer file/input actions
 * delegated by [com.omni.bridge.ui.BridgeViewModel].
 */
class BridgeLocalSimAndCommsHelper(
    private val app: Application,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<BridgeUiState>,
    private val connectedPeers: StateFlow<List<PeerDeviceState>>,
    private val workspaceController: PerPeerWorkspaceController,
    private val localContactsCallsEngine: OmniContactsAndCallsEngine,
    private val localSmsMmsEngine: OmniSmsMmsEngine,
    private val activeRouterProvider: () -> TransportRouter?,
    private val activeFileServerProvider: () -> RemoteFileAndStreamServer
) {

    fun openDirectoryForPeer(peerId: String, path: String) {
        val peer = connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServerProvider().getListeningPort()
        workspaceController.openDirectory(peerId, host, port, path)
    }

    fun selectBucketFilterForPeer(peerId: String, filter: MediaBucketFilter) {
        val peer = connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServerProvider().getListeningPort()
        workspaceController.selectBucketFilter(peerId, host, port, filter)
    }

    fun downloadEntryForPeer(peerId: String, entry: RemoteFileEntry, dest: File? = null) {
        val peer = connectedPeers.value.firstOrNull { it.deviceId == peerId }
        val host = peer?.ipAddress ?: uiState.value.fileExplorer.selectedPeerHost
        val port = if (peer != null && peer.httpStreamPort > 0) peer.httpStreamPort else activeFileServerProvider().getListeningPort()
        val defaultDest = dest ?: File(RemoteFileAndStreamServer.defaultDownloadsDirectory(app), entry.name)
        if (!host.isNullOrBlank()) {
            workspaceController.downloadEntry(host, port, entry, defaultDest)
        } else {
            activeFileServerProvider().requestBtFileDownload(entry) { pkt ->
                activeRouterProvider()?.sendPacket(pkt, targetDeviceId = peerId, preferLowPowerBt = true) ?: false
            }
        }
    }

    fun refreshLocalSimPersonalData() {
        scope.launch(Dispatchers.IO) {
            val contacts = runCatching {
                localContactsCallsEngine.loadRichContacts(maxContacts = 1500, includeThumbnails = false)
            }.getOrDefault(emptyList())
            val calls = runCatching {
                localContactsCallsEngine.loadPagedCallLogs(limit = 120, offset = 0)
            }.getOrDefault(emptyList())
            val (threads, msgsByThread) = runCatching {
                localSmsMmsEngine.loadThreadsAndMessages(
                    maxMessages = 250,
                    maxMessagesPerThread = 25,
                    resolveContactName = { addr -> localContactsCallsEngine.resolveContactNameForNumber(addr) }
                )
            }.getOrDefault(emptyList<SmsThreadSummary>() to emptyMap())
            val now = System.currentTimeMillis()
            uiState.update { cur ->
                val activeTid = cur.localPersonalData.activeThreadId
                val activeMsgs = activeTid?.let { msgsByThread[it] } ?: cur.localPersonalData.activeThreadMessages
                cur.copy(
                    localPersonalData = cur.localPersonalData.copy(
                        activePeerId = "node-local",
                        contacts = contacts,
                        callHistory = calls,
                        smsThreads = threads,
                        threadMessagesByThreadId = msgsByThread,
                        activeThreadMessages = activeMsgs,
                        lastContactsSyncMs = now,
                        lastCallHistorySyncMs = now,
                        lastSmsSyncMs = now,
                        lastStatusNote = if (cur.localNode.hasSimCard) "This device SIM" else "No SIM card on this device"
                    )
                )
            }
        }
    }

    fun loadLocalSmsThreadMessages(threadId: Long) {
        scope.launch(Dispatchers.IO) {
            val msgs = runCatching { localSmsMmsEngine.loadThreadMessages(threadId, limit = 120) }.getOrDefault(emptyList())
            uiState.update { cur ->
                cur.copy(
                    localPersonalData = cur.localPersonalData.copy(
                        activeThreadId = threadId,
                        activeThreadMessages = msgs,
                        threadMessagesByThreadId = cur.localPersonalData.threadMessagesByThreadId + (threadId to msgs)
                    )
                )
            }
        }
    }

    fun dialLocalSimNumber(phoneNumber: String, simSlotIndex: Int = -1) {
        val clean = phoneNumber.trim()
        if (clean.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val slots = runCatching { localContactsCallsEngine.loadActiveSimSlots() }.getOrDefault(emptyList())
            val subId = slots.firstOrNull { it.slotIndex == simSlotIndex }?.subscriptionId ?: -1
            localContactsCallsEngine.placePhoneCall(clean, subId = subId)
        }
    }

    fun sendLocalSimSms(recipientAddress: String, messageBody: String, threadId: Long? = null, simSlotIndex: Int = -1) {
        val cleanAddr = recipientAddress.trim()
        val cleanBody = messageBody.trim()
        if (cleanAddr.isEmpty() || cleanBody.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val slots = runCatching { localContactsCallsEngine.loadActiveSimSlots() }.getOrDefault(emptyList())
            val subId = slots.firstOrNull { it.slotIndex == simSlotIndex }?.subscriptionId ?: -1
            localSmsMmsEngine.sendMultipartSmsImmediate(cleanAddr, cleanBody, subId = subId)
            delay(500L)
            if (threadId != null) {
                loadLocalSmsThreadMessages(threadId)
            }
            refreshLocalSimPersonalData()
        }
    }

    fun deleteLocalCallLog(callLogId: Long) {
        scope.launch(Dispatchers.IO) {
            localContactsCallsEngine.deleteCallLogEntries(listOf(callLogId))
            refreshLocalSimPersonalData()
        }
    }

    fun mutateLocalContact(cmd: ControlPacket.RemoteContactMutationCommand) {
        scope.launch(Dispatchers.IO) {
            localContactsCallsEngine.executeContactMutation(cmd)
            refreshLocalSimPersonalData()
        }
    }
}
