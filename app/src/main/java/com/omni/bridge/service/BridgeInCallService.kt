package com.omni.bridge.service

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import com.omni.bridge.CallSyncState
import com.omni.bridge.ConferenceParticipant
import com.omni.bridge.ControlPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Telecom InCallService observing live cellular calls, multi-call states (Hold, Swap, Conference Merge),
 * CNAP caller display names, and dispatching CallEventPacket snapshots to connected Bridge peers.
 */
class BridgeInCallService : InCallService() {

    private val activeCallCallbacks = IdentityHashMap<Call, Call.Callback>()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "BridgeInCallService",
            summary = "Telecom InCallService bound by OS"
        )
    }

    override fun onDestroy() {
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "BridgeInCallService",
            summary = "Telecom InCallService unbound"
        )
        if (activeInstance === this) {
            activeInstance = null
        }
        val callbacksSnapshot = synchronized(callRegistryLock) {
            activeCallCallbacks.entries.map { it.key to it.value }.also {
                activeCallCallbacks.clear()
                callIds.clear()
            }
        }
        callbacksSnapshot.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
        }
        activeCalls.clear()
        currentPrimaryCall = null
        _canHold.value = false
        _conferenceParticipants.value = emptyList()
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        @Suppress("DEPRECATION")
        super.onCallAudioStateChanged(audioState)
        _latestCallAudioState.value = audioState
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.BACKGROUND,
            category = com.omni.bridge.diagnostics.BugReportCategory.AUDIO_CAST,
            feature = "BridgeInCallService",
            summary = "Call audio route updated",
            detail = "route=${audioState.route} supported=${audioState.supportedRouteMask} muted=${audioState.isMuted}"
        )
        val primary = selectPrimaryCall() ?: currentPrimaryCall
        if (primary != null) {
            emitCallSnapshot(primary, primary.details?.state ?: Call.STATE_ACTIVE)
        }
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (!activeCalls.contains(call)) {
            activeCalls.add(call)
        }
        getOrCreateCallId(call)
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                refreshPrimaryAndEmit(call, state)
            }

            override fun onDetailsChanged(call: Call, details: Call.Details) {
                refreshPrimaryAndEmit(call, details.state)
            }

            override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) {
                refreshPrimaryAndEmit(call, call.details?.state ?: Call.STATE_ACTIVE)
            }

            override fun onChildrenChanged(call: Call, children: MutableList<Call>) {
                refreshPrimaryAndEmit(call, call.details?.state ?: Call.STATE_ACTIVE)
            }
        }
        synchronized(callRegistryLock) {
            activeCallCallbacks[call] = callback
        }
        call.registerCallback(callback)
        val primary = selectPrimaryCall() ?: call
        currentPrimaryCall = primary
        val callStateCode = call.details?.state ?: -1
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "BridgeInCallService",
            summary = "Telecom call added",
            detail = "state=$callStateCode activeCount=${activeCalls.size}"
        )
        emitCallSnapshot(primary, primary.details?.state ?: Call.STATE_ACTIVE)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        val callback = synchronized(callRegistryLock) {
            activeCallCallbacks.remove(call)
        }
        callback?.let { runCatching { call.unregisterCallback(it) } }
        activeCalls.remove(call)
        com.omni.bridge.diagnostics.BugReportRecorder.record(
            level = com.omni.bridge.diagnostics.BugReportLevel.ACTIVITY,
            category = com.omni.bridge.diagnostics.BugReportCategory.CALLS_SMS,
            feature = "BridgeInCallService",
            summary = "Telecom call removed",
            detail = "remainingCount=${activeCalls.size}"
        )
        val removedCallId = getOrCreateCallId(call)
        synchronized(callRegistryLock) {
            callIds.remove(call)
        }
        val remainingPrimary = selectPrimaryCall()
        currentPrimaryCall = remainingPrimary
        if (remainingPrimary != null) {
            emitCallSnapshot(remainingPrimary, remainingPrimary.details?.state ?: Call.STATE_ACTIVE)
            return
        }
        _canHold.value = false
        _conferenceParticipants.value = emptyList()
        val packet = ControlPacket.CallEventPacket(
            state = CallSyncState.DISCONNECTED,
            phoneNumber = call.details?.handle?.schemeSpecificPart.orEmpty(),
            contactName = call.details?.contactDisplayName,
            cnapName = call.details?.callerDisplayName,
            callId = removedCallId,
            timestampMs = System.currentTimeMillis()
        )
        _latestCallEvent.value = packet
        onCallSnapshotCallback?.invoke(packet)
    }

    private fun refreshPrimaryAndEmit(changedCall: Call, state: Int) {
        val primary = selectPrimaryCall() ?: changedCall
        currentPrimaryCall = primary
        emitCallSnapshot(primary, if (primary === changedCall) state else (primary.details?.state ?: state))
    }

    private fun selectPrimaryCall(): Call? {
        val topLevelCalls = topLevelCalls()
        return topLevelCalls.firstOrNull { it.details?.state == Call.STATE_RINGING }
            ?: topLevelCalls.firstOrNull { it.details?.state == Call.STATE_DIALING || it.details?.state == Call.STATE_CONNECTING }
            ?: topLevelCalls.firstOrNull { it.details?.state == Call.STATE_ACTIVE }
            ?: topLevelCalls.firstOrNull { it.details?.state == Call.STATE_HOLDING }
            ?: topLevelCalls.lastOrNull()
    }

    private fun emitCallSnapshot(call: Call, telecomState: Int) {
        val topLevelCalls = topLevelCalls()
        val details = call.details
        val isConf = details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true ||
            call.children.isNotEmpty()
        val activeChildren = call.children.filter { it.details?.state != Call.STATE_DISCONNECTED }
        val participants = if (isConf) {
            activeChildren.map { child ->
                val childDetails = child.details
                val childNumber = childDetails?.handle?.schemeSpecificPart.orEmpty()
                val childName = childDetails?.contactDisplayName?.takeIf { it.isNotBlank() }
                    ?: childDetails?.callerDisplayName?.takeIf { it.isNotBlank() }
                    ?: childNumber.ifBlank { "Participant" }
                ConferenceParticipant(
                    callId = getOrCreateCallId(child),
                    phoneNumber = childNumber,
                    displayName = childName,
                    state = mapTelecomState(childDetails?.state ?: Call.STATE_ACTIVE),
                    canSeparate = childDetails?.can(Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE) == true,
                    canDisconnect = childDetails?.can(Call.Details.CAPABILITY_DISCONNECT_FROM_CONFERENCE) == true
                )
            }
        } else {
            emptyList()
        }
        _conferenceParticipants.value = participants

        val canHoldNow = (details?.can(Call.Details.CAPABILITY_HOLD) == true ||
            details?.can(Call.Details.CAPABILITY_SUPPORT_HOLD) == true) &&
            (telecomState == Call.STATE_ACTIVE || telecomState == Call.STATE_HOLDING)
        _canHold.value = canHoldNow

        val number = if (isConf) {
            "Conference (${maxOf(2, activeChildren.size)} calls)"
        } else {
            details?.handle?.schemeSpecificPart.orEmpty()
        }
        val cnap = details?.callerDisplayName
        val contact = if (isConf) "Conference Call" else details?.contactDisplayName
        val secondaryCall = topLevelCalls.firstOrNull { it !== call }
        val secondaryNum = secondaryCall?.details?.handle?.schemeSpecificPart
        val secondaryDisplay = secondaryCall?.details?.contactDisplayName
            ?: secondaryCall?.details?.callerDisplayName
            ?: secondaryNum
        val canSwapNow = topLevelCalls.count {
            it.details?.state == Call.STATE_ACTIVE || it.details?.state == Call.STATE_HOLDING
        } >= 2 || details?.can(Call.Details.CAPABILITY_SWAP_CONFERENCE) == true
        val canMergeNow = details?.can(Call.Details.CAPABILITY_MERGE_CONFERENCE) == true ||
            call.conferenceableCalls.any { it.parent == null && it.details?.state != Call.STATE_DISCONNECTED } ||
            topLevelCalls.any { top ->
                top.conferenceableCalls.any { it.parent == null && it.details?.state != Call.STATE_DISCONNECTED }
            }

        @Suppress("DEPRECATION")
        val audioState = _latestCallAudioState.value ?: callAudioState
        @Suppress("DEPRECATION")
        val isSpeaker = audioState?.route == CallAudioState.ROUTE_SPEAKER
        @Suppress("DEPRECATION")
        val isBluetooth = audioState?.route == CallAudioState.ROUTE_BLUETOOTH

        val packet = ControlPacket.CallEventPacket(
            state = mapTelecomState(telecomState),
            phoneNumber = number,
            contactName = contact,
            cnapName = cnap,
            callId = getOrCreateCallId(call),
            timestampMs = System.currentTimeMillis(),
            isSpeakerphoneOn = isSpeaker,
            isBluetoothScoOn = isBluetooth,
            isMuted = audioState?.isMuted == true,
            isOnHold = telecomState == Call.STATE_HOLDING,
            canSwap = canSwapNow,
            canMerge = canMergeNow,
            isConference = isConf,
            secondaryCallNumber = secondaryNum,
            secondaryCallName = secondaryDisplay,
            conferenceParticipants = participants,
            canHold = canHoldNow
        )
        _latestCallEvent.value = packet
        onCallSnapshotCallback?.invoke(packet)
    }

    private fun mapTelecomState(state: Int): CallSyncState = when (state) {
        Call.STATE_RINGING -> CallSyncState.RINGING
        Call.STATE_DIALING, Call.STATE_CONNECTING -> CallSyncState.DIALING
        Call.STATE_ACTIVE -> CallSyncState.ACTIVE
        Call.STATE_HOLDING -> CallSyncState.HOLDING
        Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> CallSyncState.DISCONNECTED
        else -> CallSyncState.IDLE
    }

    companion object {
        private val callRegistryLock = Any()
        private val callIds = IdentityHashMap<Call, String>()

        @Volatile
        var activeInstance: BridgeInCallService? = null
            private set

        @Volatile
        var currentPrimaryCall: Call? = null
            private set

        val activeCalls = CopyOnWriteArrayList<Call>()

        @Volatile
        var onCallSnapshotCallback: ((ControlPacket.CallEventPacket) -> Unit)? = null

        private val _latestCallEvent = MutableStateFlow<ControlPacket.CallEventPacket?>(null)
        val latestCallEvent: StateFlow<ControlPacket.CallEventPacket?> = _latestCallEvent.asStateFlow()

        @Suppress("DEPRECATION")
        private val _latestCallAudioState = MutableStateFlow<CallAudioState?>(null)
        @Suppress("DEPRECATION")
        val latestCallAudioState: StateFlow<CallAudioState?> = _latestCallAudioState.asStateFlow()

        private val _canHold = MutableStateFlow(false)
        val canHold: StateFlow<Boolean> = _canHold.asStateFlow()

        private val _conferenceParticipants = MutableStateFlow<List<ConferenceParticipant>>(emptyList())
        val conferenceParticipants: StateFlow<List<ConferenceParticipant>> = _conferenceParticipants.asStateFlow()

        private fun topLevelCalls(): List<Call> =
            activeCalls.filter { it.parent == null && it.details?.state != Call.STATE_DISCONNECTED }

        private fun getOrCreateCallId(call: Call): String = synchronized(callRegistryLock) {
            callIds[call] ?: UUID.randomUUID().toString().also { callIds[call] = it }
        }

        private fun findCallById(callId: String): Call? {
            synchronized(callRegistryLock) {
                callIds.entries.firstOrNull { it.value == callId }?.key?.let { return it }
            }
            return null
        }

        /**
         * Swaps between an active call and a held call.
         * In Android Telecom, unholding the held call automatically places the active call on hold.
         */
        fun swapActiveAndHeldCalls(): Boolean {
            val topLevel = topLevelCalls()
            val held = topLevel.firstOrNull { it.details?.state == Call.STATE_HOLDING }
            if (held != null) {
                return runCatching {
                    held.unhold()
                    currentPrimaryCall = held
                    true
                }.getOrDefault(false)
            }
            val primary = currentPrimaryCall
            if (primary?.details?.can(Call.Details.CAPABILITY_SWAP_CONFERENCE) == true) {
                return runCatching {
                    primary.swapConference()
                    true
                }.getOrDefault(false)
            }
            val active = topLevel.firstOrNull { it.details?.state == Call.STATE_ACTIVE }
            if (active != null && topLevel.size >= 2) {
                val other = topLevel.firstOrNull { it !== active }
                return runCatching {
                    active.hold()
                    other?.unhold()
                    if (other != null) currentPrimaryCall = other
                    true
                }.getOrDefault(false)
            }
            return false
        }

        /**
         * Merges two active/held calls into a cellular conference call, or merges a held call
         * into an existing conference when CAPABILITY_MERGE_CONFERENCE is advertised.
         */
        fun mergeIntoConferenceCall(): Boolean {
            val topLevel = topLevelCalls()
            val mergeCapableCall = topLevel.firstOrNull {
                it.details?.can(Call.Details.CAPABILITY_MERGE_CONFERENCE) == true
            }
            if (mergeCapableCall != null) {
                val ok = runCatching {
                    mergeCapableCall.mergeConference()
                    true
                }.getOrDefault(false)
                if (ok) return true
            }
            if (topLevel.size < 2) return false
            for (call in topLevel) {
                val target = call.conferenceableCalls.firstOrNull {
                    it !== call && it.parent == null && it.details?.state != Call.STATE_DISCONNECTED
                }
                if (target != null) {
                    val ok = runCatching {
                        call.conference(target)
                        true
                    }.getOrDefault(false)
                    if (ok) return true
                }
            }
            val active = topLevel.firstOrNull { it.details?.state == Call.STATE_ACTIVE }
                ?: currentPrimaryCall?.takeIf { it in topLevel }
                ?: topLevel.firstOrNull()
                ?: return false
            val other = topLevel.firstOrNull { it !== active && it.details?.state == Call.STATE_HOLDING }
                ?: topLevel.firstOrNull { it !== active }
                ?: return false
            return runCatching {
                active.conference(other)
                true
            }.recoverCatching {
                other.conference(active)
                true
            }.getOrDefault(false)
        }

        /**
         * Splits a participant out of an active conference call into a separate call.
         */
        fun separateFromConference(participantCallId: String): Boolean {
            val participant = findCallById(participantCallId) ?: return false
            if (participant.parent == null) return false
            return runCatching {
                participant.splitFromConference()
                true
            }.getOrDefault(false)
        }

        /**
         * Disconnects a single participant from an active conference call.
         */
        fun disconnectConferenceParticipant(participantCallId: String): Boolean {
            val participant = findCallById(participantCallId) ?: return false
            return runCatching {
                participant.disconnect()
                true
            }.getOrDefault(false)
        }
    }
}
