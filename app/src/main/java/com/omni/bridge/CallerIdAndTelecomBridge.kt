package com.omni.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.util.Log
import android.util.LruCache
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.omni.bridge.service.BridgeInCallService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CallBridgeState(
    val isTruecallerHarvesterEnabled: Boolean = true,
    val activeCall: ControlPacket.CallEventPacket? = null,
    val recentCalls: List<ControlPacket.CallEventPacket> = emptyList(),
    val selectedAudioRoute: AudioRouteTarget = AudioRouteTarget.AUTO,
    val selectedSimSlotIndex: Int = -1,
    val isMuted: Boolean = false,
    val isSpeakerphoneOn: Boolean = false,
    val isBluetoothScoOn: Boolean = false,
    val isOnHold: Boolean = false,
    val callDurationSec: Int = 0,
    val callConnectedAtElapsedMs: Long = 0L,
    val contactSourceName: String? = activeCall?.contactName,
    val cnapSourceName: String? = activeCall?.cnapName,
    val truecallerSourceName: String? = activeCall?.truecallerName,
    val truecallerSpamLabel: String? = if (activeCall?.isSpam == true) "SPAM WARNING" else null,
    val isSpamWarning: Boolean = activeCall?.isSpam == true,
    val isHostDefaultDialer: Boolean = activeCall?.isHostDefaultDialer ?: true,
    val canSwap: Boolean = activeCall?.canSwap == true,
    val canMerge: Boolean = activeCall?.canMerge == true,
    val isConference: Boolean = activeCall?.isConference == true,
    val secondaryCallNumber: String? = activeCall?.secondaryCallNumber,
    val secondaryCallName: String? = activeCall?.secondaryCallName,
    val canHold: Boolean = activeCall?.canHold == true,
    val conferenceParticipants: List<ConferenceParticipant> = activeCall?.conferenceParticipants ?: emptyList(),
    val isRemoteMirroredCall: Boolean = activeCall?.isRemoteMirroredCall == true,
    val activeRelayMode: CallAudioRelayMode = activeCall?.activeRelayMode ?: CallAudioRelayMode.OFF,
    val relayTransportLabel: String = "",
    val canInjectCarrierDtmf: Boolean = activeCall?.canInjectCarrierDtmf ?: isHostDefaultDialer,
    val lastHarvestSource: String? = null,
    val lastControlStatus: String = "Telecom bridge ready"
) {
    val activeAudioRoute: AudioRouteTarget get() = selectedAudioRoute
    val isRelayActive: Boolean get() = activeRelayMode != CallAudioRelayMode.OFF || selectedAudioRoute == AudioRouteTarget.BRIDGE_AUDIO_RELAY
}

/**
 * Orchestrates Outgoing & Incoming Call Control, Dual-SIM account selection,
 * the 3-Source Caller Name Harvester (Contacts + Indian Telecom CNAP + Truecaller Lite + System Dialer scraping),
 * Android 8.0–15 non-root Call Answer/Hangup via cached Dialer Notification [android.app.PendingIntent]s,
 * live hardware state sync (Speaker/Bluetooth/Mute/Hold/Duration/DTMF), and 4-Mode Call Audio Routing.
 */
class CallerIdAndTelecomBridge(
    private val context: Context,
    private val headphoneController: HeadphoneMultipointController,
    private val onSendPacket: (ControlPacket) -> Boolean,
    private val onCallEnded: () -> Unit = {},
    private val onHostIncomingCallHook: (ControlPacket.CallEventPacket) -> Unit = {},
    private val onRemoteIncomingCallHook: (ControlPacket.CallEventPacket) -> Unit = {},
    private val onCallTerminatedHook: (String) -> Unit = {}
) {
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.w(TAG, "Uncaught TelecomBridge coroutine exception: ${throwable.message}", throwable)
        AppErrorReporter.reportException(
            category = AppErrorCategory.TELECOM,
            userTitle = "Call Sync Error",
            throwable = throwable
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)

    private val telecomManager: TelecomManager? =
        context.getSystemService(TelecomManager::class.java)

    private val audioManager: AudioManager? =
        context.getSystemService(AudioManager::class.java)

    private val audioRouteManager = com.omni.bridge.telephony.TelecomAudioRouteManager(context)
    private val callAudioRelayEngine = com.omni.bridge.audio.CallAudioRelayEngine(
        context = context,
        audioRouteManager = audioRouteManager,
        onSendControlPacket = ::enqueueOutboundPacket
    )

    private val _state = MutableStateFlow(CallBridgeState())
    val state: StateFlow<CallBridgeState> = _state.asStateFlow()

    @Volatile
    private var lastKnownPeerIp: String? = null

    private var harvestCollectorJob: Job? = null
    private val contactNameCache = LruCache<String, String>(64)

    private fun enqueueOutboundPacket(packet: ControlPacket): Boolean {
        val delivered = safeRunLogged("DrainCallPacket") {
            onSendPacket(packet)
        } ?: false
        if (!delivered) {
            Log.w(TAG, "onSendPacket returned false for ${packet::class.simpleName}")
        }
        return delivered
    }

    private fun cachedContactName(phoneNumber: String): String? {
        val clean = phoneNumber.trim()
        if (clean.isEmpty()) return null
        return synchronized(contactNameCache) { contactNameCache.get(clean) }
    }

    private fun isHostDefaultDialerNow(): Boolean {
        return safeRunLogged("CheckDefaultDialer") {
            telecomManager?.defaultDialerPackage == context.packageName
        } ?: false
    }

    private inline fun <T> safeRunLogged(
        tag: String,
        reportToBus: Boolean = false,
        block: () -> T
    ): T? {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "$tag failed: ${t.message}", t)
            if (reportToBus) {
                AppErrorReporter.reportException(
                    category = AppErrorCategory.TELECOM,
                    userTitle = "$tag Recovered",
                    throwable = t
                )
            }
            null
        }
    }

    @Volatile
    private var truecallerHarvesterEnabled: Boolean = true
    private var dtmfToneGenerator: ToneGenerator? = null
    private val dtmfLock = Any()

    private var phoneStateReceiverRegistered = false
    private val phoneStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != android.telephony.TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val stateStr = intent.getStringExtra(android.telephony.TelephonyManager.EXTRA_STATE)
            @Suppress("DEPRECATION")
            val incomingNumber = intent.getStringExtra(android.telephony.TelephonyManager.EXTRA_INCOMING_NUMBER)
                ?.trim()
                .orEmpty()
            val pendingResult = goAsync()
            scope.launch(Dispatchers.IO) {
                try {
                    val cur = _state.value.activeCall
                    when (stateStr) {
                        android.telephony.TelephonyManager.EXTRA_STATE_RINGING -> {
                            val number = incomingNumber.ifBlank { cur?.phoneNumber ?: "Incoming Call" }
                            val callId = cur?.callId ?: "ring-${System.currentTimeMillis()}"
                            handleLocalTelecomCallUpdate(
                                callId = callId,
                                callState = CallSyncState.RINGING,
                                phoneNumber = number,
                                cnapName = cur?.cnapName
                            )
                        }
                        android.telephony.TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                            val number = incomingNumber.ifBlank { cur?.phoneNumber ?: "Active Call" }
                            val callId = cur?.callId ?: "active-${System.currentTimeMillis()}"
                            handleLocalTelecomCallUpdate(
                                callId = callId,
                                callState = CallSyncState.ACTIVE,
                                phoneNumber = number,
                                cnapName = cur?.cnapName
                            )
                        }
                        android.telephony.TelephonyManager.EXTRA_STATE_IDLE -> {
                            if (cur != null) {
                                handleLocalTelecomCallUpdate(
                                    callId = cur.callId,
                                    callState = CallSyncState.DISCONNECTED,
                                    phoneNumber = cur.phoneNumber
                                )
                            }
                        }
                    }
                } finally {
                    safeRunLogged("FinishPhoneStateBroadcast") {
                        pendingResult?.finish()
                    }
                }
            }
        }
    }

    fun start() {
        BridgeInCallService.onCallSnapshotCallback = { packet ->
            handleLocalTelecomCallUpdate(
                callId = packet.callId,
                callState = packet.state,
                phoneNumber = packet.phoneNumber,
                cnapName = packet.cnapName,
                canSwapOverride = packet.canSwap,
                canMergeOverride = packet.canMerge,
                isConferenceOverride = packet.isConference,
                secondaryCallNumberOverride = packet.secondaryCallNumber,
                secondaryCallNameOverride = packet.secondaryCallName,
                canHoldOverride = packet.canHold,
                conferenceParticipantsOverride = packet.conferenceParticipants
            )
        }

        CallNotificationListener.onEventCallback = { event ->
            onTruecallerHarvested(event)
        }

        CallNotificationListener.onCallEndedCallback = {
            _state.value.activeCall?.let { cur ->
                handleLocalTelecomCallUpdate(
                    callId = cur.callId,
                    callState = CallSyncState.DISCONNECTED,
                    phoneNumber = cur.phoneNumber
                )
            }
        }

        if (!phoneStateReceiverRegistered) {
            safeRunLogged("RegisterPhoneStateReceiver") {
                val filter = android.content.IntentFilter(android.telephony.TelephonyManager.ACTION_PHONE_STATE_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(phoneStateReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(phoneStateReceiver, filter)
                }
                phoneStateReceiverRegistered = true
            }
        }

        if (harvestCollectorJob?.isActive != true) {
            harvestCollectorJob = scope.launch {
                CallNotificationListener.harvestEvents.collect { event ->
                    onTruecallerHarvested(event)
                }
            }
        }
    }

    fun stop() {
        BridgeInCallService.onCallSnapshotCallback = null
        CallNotificationListener.onEventCallback = null
        CallNotificationListener.onCallEndedCallback = null
        if (phoneStateReceiverRegistered) {
            safeRunLogged("UnregisterPhoneStateReceiver") {
                context.unregisterReceiver(phoneStateReceiver)
            }
            phoneStateReceiverRegistered = false
        }
        harvestCollectorJob?.cancel()
        harvestCollectorJob = null
    }

    fun destroy() {
        stop()
        synchronized(dtmfLock) {
            safeRunLogged("ReleaseDtmfToneGenerator") {
                dtmfToneGenerator?.release()
            }
            dtmfToneGenerator = null
        }
        scope.cancel()
    }

    fun setTruecallerHarvesterEnabled(enabled: Boolean) {
        truecallerHarvesterEnabled = enabled
        _state.value = _state.value.copy(
            isTruecallerHarvesterEnabled = enabled,
            lastControlStatus = if (enabled) {
                "Truecaller Harvester enabled"
            } else {
                "Truecaller Harvester paused by Power Saver"
            }
        )
    }

    fun setSelectedSimSlotIndex(slotIndex: Int) {
        _state.value = _state.value.copy(selectedSimSlotIndex = slotIndex.coerceIn(-1, 1))
    }

    // =========================================================================
    // 1. Outgoing & Incoming Call Control (SIM Host + Secondary Companion)
    // =========================================================================

    fun sendCallActionToHost(
        cmd: CallActionType,
        dialNumber: String? = null,
        audioRoute: AudioRouteTarget = _state.value.selectedAudioRoute,
        dtmfDigit: String? = null,
        simSlotIndex: Int = _state.value.selectedSimSlotIndex,
        targetCallId: String? = null
    ): Boolean {
        val packet = ControlPacket.CallActionCommand(
            cmd = cmd,
            dialNumber = dialNumber,
            audioRoute = audioRoute,
            dtmfDigit = dtmfDigit,
            simSlotIndex = simSlotIndex,
            targetCallId = targetCallId
        )
        val hasLocalInCall = BridgeInCallService.currentPrimaryCall != null ||
            (BridgeInCallService.activeCalls.isNotEmpty())
        val isLocalHostCall = hasLocalInCall || (!_state.value.isRemoteMirroredCall && _state.value.activeCall != null && cmd != CallActionType.DIAL)
        if (isLocalHostCall) {
            return handleIncomingCallAction(packet)
        }
        val sent = enqueueOutboundPacket(packet)

        val currentCall = _state.value.activeCall
        val shouldClearLocalCall = (cmd == CallActionType.REJECT || cmd == CallActionType.HANGUP)
        val updatedRecent = if (shouldClearLocalCall && currentCall != null) {
            val disconnectedPacket = currentCall.copy(state = CallSyncState.DISCONNECTED)
            (listOf(disconnectedPacket) + _state.value.recentCalls).distinctBy { it.callId }.take(15)
        } else {
            _state.value.recentCalls
        }

        val allowOptimisticState = !_state.value.isHostDefaultDialer
        val nextMute = if (allowOptimisticState) {
            when (cmd) {
                CallActionType.MUTE -> true
                CallActionType.UNMUTE -> false
                else -> _state.value.isMuted
            }
        } else {
            _state.value.isMuted
        }
        val nextHold = if (allowOptimisticState) {
            when (cmd) {
                CallActionType.HOLD -> true
                CallActionType.UNHOLD, CallActionType.ANSWER -> false
                else -> _state.value.isOnHold
            }
        } else {
            _state.value.isOnHold
        }
        val nextSpeaker = if (allowOptimisticState && cmd == CallActionType.SWITCH_AUDIO_ROUTE) {
            audioRoute == AudioRouteTarget.SPEAKER
        } else {
            _state.value.isSpeakerphoneOn
        }
        val nextBtSco = if (allowOptimisticState && cmd == CallActionType.SWITCH_AUDIO_ROUTE) {
            audioRoute == AudioRouteTarget.BLUETOOTH_HEADSET
        } else {
            _state.value.isBluetoothScoOn
        }

        val updatedActiveCall = when {
            shouldClearLocalCall -> null
            !allowOptimisticState -> currentCall
            cmd == CallActionType.ANSWER && currentCall != null ->
                currentCall.copy(state = CallSyncState.ACTIVE, isOnHold = false)
            cmd == CallActionType.HOLD && currentCall != null ->
                currentCall.copy(state = CallSyncState.HOLDING, isOnHold = true)
            cmd == CallActionType.UNHOLD && currentCall != null ->
                currentCall.copy(state = CallSyncState.ACTIVE, isOnHold = false)
            cmd == CallActionType.SWAP_CALL && currentCall != null -> {
                val prevPrimaryNum = currentCall.phoneNumber
                val prevPrimaryName = currentCall.contactName
                val nextPrimaryNum = currentCall.secondaryCallNumber ?: prevPrimaryNum
                val nextPrimaryName = currentCall.secondaryCallName ?: prevPrimaryName
                currentCall.copy(
                    state = CallSyncState.ACTIVE,
                    isOnHold = false,
                    phoneNumber = nextPrimaryNum,
                    contactName = nextPrimaryName,
                    secondaryCallNumber = if (currentCall.secondaryCallNumber != null) prevPrimaryNum else null,
                    secondaryCallName = if (currentCall.secondaryCallNumber != null) prevPrimaryName else null
                )
            }
            cmd == CallActionType.MERGE_CONFERENCE && currentCall != null ->
                currentCall.copy(
                    state = CallSyncState.ACTIVE,
                    isOnHold = false,
                    isConference = true,
                    canMerge = false
                )
            else -> currentCall?.copy(
                isMuted = nextMute,
                isOnHold = nextHold,
                isSpeakerphoneOn = nextSpeaker,
                isBluetoothScoOn = nextBtSco
            )
        }

        _state.value = _state.value.copy(
            activeCall = updatedActiveCall,
            recentCalls = updatedRecent,
            selectedAudioRoute = audioRoute,
            isMuted = if (shouldClearLocalCall) false else nextMute,
            isSpeakerphoneOn = if (shouldClearLocalCall) false else nextSpeaker,
            isBluetoothScoOn = if (shouldClearLocalCall) false else nextBtSco,
            isOnHold = if (shouldClearLocalCall) false else nextHold,
            callDurationSec = if (shouldClearLocalCall) 0 else _state.value.callDurationSec,
            callConnectedAtElapsedMs = if (shouldClearLocalCall) 0L else _state.value.callConnectedAtElapsedMs,
            activeRelayMode = if (shouldClearLocalCall || (cmd == CallActionType.SWITCH_AUDIO_ROUTE && audioRoute != AudioRouteTarget.BRIDGE_AUDIO_RELAY)) {
                CallAudioRelayMode.OFF
            } else {
                _state.value.activeRelayMode
            },
            lastControlStatus = if (sent) {
                "Sent $cmd ${dialNumber ?: dtmfDigit.orEmpty()} to SIM Host".trim()
            } else {
                "In-App Remote Call $cmd ${dialNumber ?: dtmfDigit.orEmpty()} (awaiting SIM Host link)".trim()
            }
        )

        if (shouldClearLocalCall) {
            callAudioRelayEngine.stop(notifyPeer = true)
            cancelRemoteCallDndBypassNotification()
        } else {
            if (cmd == CallActionType.SWITCH_AUDIO_ROUTE) {
                if (audioRoute == AudioRouteTarget.BRIDGE_AUDIO_RELAY) {
                    enqueueOutboundPacket(
                        ControlPacket.CallAudioRelayControlPacket(
                            enable = true,
                            role = "COMPANION_REQUEST",
                            activeMode = CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY,
                            udpPort = com.omni.bridge.audio.CallAudioRelayEngine.DEFAULT_UDP_PORT
                        )
                    )
                } else if (_state.value.activeRelayMode != CallAudioRelayMode.OFF) {
                    callAudioRelayEngine.stop(notifyPeer = true)
                }
            }
            if (updatedActiveCall?.state == CallSyncState.ACTIVE || updatedActiveCall?.state == CallSyncState.HOLDING) {
                if (updatedActiveCall.isRemoteMirroredCall) {
                    postRemoteCallDndBypassNotification(
                        updatedActiveCall.copy(
                            isMuted = nextMute,
                            isOnHold = if (updatedActiveCall.state == CallSyncState.HOLDING) true else nextHold,
                            isSpeakerphoneOn = nextSpeaker
                        )
                    )
                }
            }
        }
        return sent
    }

    fun sendDtmfDigit(digit: Char): Boolean {
        val validDigits = "0123456789*#"
        if (digit !in validDigits) return false
        val primaryCall = BridgeInCallService.currentPrimaryCall
        if (primaryCall != null) {
            safeRunLogged("SendDtmfDigit") {
                primaryCall.playDtmfTone(digit)
                primaryCall.stopDtmfTone()
            }
            _state.value = _state.value.copy(lastControlStatus = "Sent DTMF '$digit'")
            return true
        }
        return sendCallActionToHost(
            cmd = CallActionType.SEND_DTMF,
            dtmfDigit = digit.toString()
        )
    }

    fun dialFromCompanion(
        rawNumber: String,
        audioRoute: AudioRouteTarget = _state.value.selectedAudioRoute,
        contactNameHint: String? = null,
        simSlotIndex: Int = -1
    ) {
        val cleaned = rawNumber.trim()
        if (cleaned.isEmpty()) return

        val callId = "dial-${System.currentTimeMillis()}"
        headphoneController.onCompanionOutgoingDial(callId = callId)

        val existingCall = _state.value.activeCall?.takeIf {
            it.state == CallSyncState.ACTIVE || it.state == CallSyncState.HOLDING || it.state == CallSyncState.DIALING
        }
        val secondaryNum = existingCall?.phoneNumber?.takeIf { it.isNotBlank() && it != cleaned }
        val secondaryName = existingCall?.let {
            it.contactName ?: it.cnapName ?: it.truecallerName
        }

        val resolvedContact = contactNameHint?.takeIf { it.isNotBlank() } ?: cachedContactName(cleaned)
        val inAppDialPacket = ControlPacket.CallEventPacket(
            state = CallSyncState.DIALING,
            phoneNumber = cleaned,
            contactName = resolvedContact,
            cnapName = null,
            truecallerName = null,
            isSpam = false,
            callId = callId,
            timestampMs = System.currentTimeMillis(),
            simSlotIndex = simSlotIndex,
            canSwap = secondaryNum != null,
            canMerge = secondaryNum != null,
            secondaryCallNumber = secondaryNum,
            secondaryCallName = secondaryName
        )

        val sentToRemote = sendCallActionToHost(
            cmd = CallActionType.DIAL,
            dialNumber = cleaned,
            audioRoute = audioRoute,
            simSlotIndex = simSlotIndex
        )

        _state.value = _state.value.copy(
            activeCall = inAppDialPacket,
            contactSourceName = resolvedContact,
            cnapSourceName = null,
            truecallerSourceName = null,
            isSpamWarning = false,
            truecallerSpamLabel = null,
            callDurationSec = 0,
            callConnectedAtElapsedMs = 0L,
            isOnHold = false,
            canSwap = secondaryNum != null,
            canMerge = secondaryNum != null,
            secondaryCallNumber = secondaryNum,
            secondaryCallName = secondaryName,
            lastControlStatus = if (sentToRemote) {
                val simNote = if (simSlotIndex >= 0) " (SIM ${simSlotIndex + 1})" else ""
                if (secondaryNum != null) {
                    "Adding 2nd call $cleaned$simNote for conference on SIM Host"
                } else {
                    "Remote dialing $cleaned$simNote on SIM Host"
                }
            } else {
                "Remote dialing $cleaned (connect SIM Host over Bluetooth/Wi-Fi to place cellular call)"
            }
        )

        if (resolvedContact == null) {
            scope.launch(Dispatchers.IO) {
                val lookedUp = lookupContactNameOnIo(cleaned) ?: return@launch
                val cur = _state.value.activeCall
                if (cur != null && cur.callId == callId && cur.contactName.isNullOrBlank()) {
                    _state.value = _state.value.copy(
                        activeCall = cur.copy(contactName = lookedUp),
                        contactSourceName = lookedUp
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun handleIncomingCallAction(command: ControlPacket.CallActionCommand): Boolean {
        val hostDefaultDialer = isHostDefaultDialerNow()
        return when (command.cmd) {
            CallActionType.DIAL -> {
                val number = command.dialNumber?.trim().orEmpty()
                if (number.isEmpty()) return false
                if (command.audioRoute != AudioRouteTarget.AUTO) {
                    applyCallAudioRoute(command.audioRoute)
                }
                val existingCall = _state.value.activeCall?.takeIf {
                    it.state == CallSyncState.ACTIVE || it.state == CallSyncState.HOLDING
                }
                if (existingCall != null) {
                    val primaryInCall = BridgeInCallService.currentPrimaryCall
                    if (primaryInCall != null && primaryInCall.state == Call.STATE_ACTIVE) {
                        safeRunLogged("HoldExistingCallBeforeDial") { primaryInCall.hold() }
                    } else {
                        CallNotificationListener.triggerCachedDialerHold()
                    }
                }
                val prevNum = existingCall?.phoneNumber?.takeIf { it.isNotBlank() && it != number }
                val prevName = existingCall?.let { it.contactName ?: it.cnapName ?: it.truecallerName }
                val callId = "sim-dial-${System.currentTimeMillis()}"
                if (!hostDefaultDialer) {
                    handleLocalTelecomCallUpdate(
                        callId = callId,
                        callState = CallSyncState.DIALING,
                        phoneNumber = number,
                        simSlotIndex = command.simSlotIndex,
                        canSwapOverride = prevNum != null,
                        canMergeOverride = prevNum != null,
                        secondaryCallNumberOverride = prevNum,
                        secondaryCallNameOverride = prevName
                    )
                }
                val placed = executeDialIntent(number, command.simSlotIndex)
                if (!placed) {
                    val failureReason = _state.value.lastControlStatus
                    handleLocalTelecomCallUpdate(
                        callId = callId,
                        callState = CallSyncState.DISCONNECTED,
                        phoneNumber = number,
                        simSlotIndex = command.simSlotIndex
                    )
                    _state.value = _state.value.copy(lastControlStatus = failureReason)
                }
                placed
            }

            CallActionType.ANSWER -> {
                CallNotificationListener.muteLocalRingerStream(context)
                val activeInCall = BridgeInCallService.currentPrimaryCall
                val answered = safeRunLogged("AnswerCall") {
                    var ok = false
                    if (activeInCall != null) {
                        safeRunLogged("InCallServiceAnswer") {
                            activeInCall.answer(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX and 0)
                            ok = true
                        }
                    }
                    if (!ok && hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
                        safeRunLogged("TelecomAcceptRingingCall") {
                            telecomManager?.acceptRingingCall()
                            ok = true
                        }
                    }
                    if (!ok && CallNotificationListener.triggerCachedDialerAnswer()) {
                        ok = true
                    }
                    if (!ok && AutoBypassAccessibilityService.clickCallActionButton(isAnswer = true)) {
                        ok = true
                    }
                    if (!ok && dispatchMediaHeadsetHookKey()) {
                        ok = true
                    }
                    ok
                } ?: false

                if (command.audioRoute != AudioRouteTarget.AUTO) {
                    applyCallAudioRoute(command.audioRoute)
                }
                if (!hostDefaultDialer) {
                    _state.value.activeCall?.let { current ->
                        handleLocalTelecomCallUpdate(
                            callId = current.callId,
                            callState = CallSyncState.ACTIVE,
                            phoneNumber = current.phoneNumber,
                            cnapName = current.cnapName
                        )
                    }
                    _state.value = _state.value.copy(
                        isOnHold = false,
                        lastControlStatus = if (answered) "Answered ringing call" else "Answer call dispatched"
                    )
                } else {
                    _state.value = _state.value.copy(
                        lastControlStatus = if (answered) "Answered ringing call" else "Answer call dispatched"
                    )
                }
                answered
            }

            CallActionType.REJECT, CallActionType.HANGUP -> {
                CallNotificationListener.muteLocalRingerStream(context)
                val activeInCall = BridgeInCallService.currentPrimaryCall
                val ended = safeRunLogged("EndOrRejectCall") {
                    var ok = false
                    if (activeInCall != null) {
                        safeRunLogged("InCallServiceDisconnect") {
                            if (activeInCall.state == Call.STATE_RINGING) {
                                activeInCall.reject(false, null)
                            } else {
                                activeInCall.disconnect()
                            }
                            ok = true
                        }
                    }
                    if (!ok && (hasPermission(Manifest.permission.ANSWER_PHONE_CALLS) || Build.VERSION.SDK_INT < Build.VERSION_CODES.P)) {
                        ok = endCallCompat(telecomManager)
                    }
                    if (!ok && CallNotificationListener.triggerCachedDialerHangup()) {
                        ok = true
                    }
                    if (!ok && AutoBypassAccessibilityService.clickCallActionButton(isAnswer = false)) {
                        ok = true
                    }
                    ok
                } ?: false

                if (!hostDefaultDialer) {
                    _state.value.activeCall?.let { current ->
                        handleLocalTelecomCallUpdate(
                            callId = current.callId,
                            callState = CallSyncState.DISCONNECTED,
                            phoneNumber = current.phoneNumber,
                            cnapName = current.cnapName
                        )
                    }
                    _state.value = _state.value.copy(
                        activeCall = null,
                        isOnHold = false,
                        callDurationSec = 0,
                        callConnectedAtElapsedMs = 0L,
                        lastControlStatus = if (ended) "Call terminated (${command.cmd})" else "End call dispatched"
                    )
                } else {
                    _state.value = _state.value.copy(
                        lastControlStatus = if (ended) "Call terminated (${command.cmd})" else "End call dispatched"
                    )
                }
                callAudioRelayEngine.stop(notifyPeer = true)
                ended
            }

            CallActionType.HOLD -> {
                val primaryCall = BridgeInCallService.currentPrimaryCall
                if (primaryCall != null) {
                    safeRunLogged("HoldCall") { primaryCall.hold() }
                } else {
                    CallNotificationListener.triggerCachedDialerHold()
                }
                if (!hostDefaultDialer) {
                    _state.value = _state.value.copy(
                        isOnHold = true,
                        lastControlStatus = "Call placed on hold"
                    )
                    _state.value.activeCall?.let { current ->
                        handleLocalTelecomCallUpdate(
                            callId = current.callId,
                            callState = CallSyncState.HOLDING,
                            phoneNumber = current.phoneNumber,
                            cnapName = current.cnapName
                        )
                    }
                } else {
                    _state.value = _state.value.copy(lastControlStatus = "Hold requested")
                }
                true
            }

            CallActionType.UNHOLD -> {
                val primaryCall = BridgeInCallService.currentPrimaryCall
                if (primaryCall != null) {
                    safeRunLogged("UnholdCall") { primaryCall.unhold() }
                } else {
                    CallNotificationListener.triggerCachedDialerHold()
                }
                if (!hostDefaultDialer) {
                    _state.value = _state.value.copy(
                        isOnHold = false,
                        lastControlStatus = "Call resumed"
                    )
                    _state.value.activeCall?.let { current ->
                        handleLocalTelecomCallUpdate(
                            callId = current.callId,
                            callState = CallSyncState.ACTIVE,
                            phoneNumber = current.phoneNumber,
                            cnapName = current.cnapName
                        )
                    }
                } else {
                    _state.value = _state.value.copy(lastControlStatus = "Resume requested")
                }
                true
            }

            CallActionType.MUTE -> {
                if (_state.value.activeCall?.state == CallSyncState.RINGING) {
                    CallNotificationListener.muteLocalRingerStream(context)
                }
                setMicrophoneMuted(muted = true, broadcastAfter = true)
                true
            }

            CallActionType.UNMUTE -> {
                setMicrophoneMuted(muted = false, broadcastAfter = true)
                true
            }

            CallActionType.SWITCH_AUDIO_ROUTE -> {
                applyCallAudioRoute(command.audioRoute, broadcastAfter = true)
                true
            }

            CallActionType.SEND_DTMF -> {
                val digit = command.dtmfDigit?.firstOrNull() ?: return false
                val primaryCall = BridgeInCallService.currentPrimaryCall
                if (primaryCall != null) {
                    safeRunLogged("PlayInCallDtmf") {
                        primaryCall.playDtmfTone(digit)
                        primaryCall.stopDtmfTone()
                    }
                } else {
                    playLocalDtmfFeedback(digit)
                }
                _state.value = _state.value.copy(lastControlStatus = "DTMF '$digit' sent")
                true
            }

            CallActionType.SWAP_CALL -> {
                val swapped = BridgeInCallService.swapActiveAndHeldCalls() ||
                    CallNotificationListener.triggerCachedDialerHold()
                if (!hostDefaultDialer) {
                    val cur = _state.value.activeCall
                    if (cur != null) {
                        val prevNum = cur.phoneNumber
                        val prevName = cur.contactName
                        val nextNum = cur.secondaryCallNumber ?: prevNum
                        val nextName = cur.secondaryCallName ?: prevName
                        handleLocalTelecomCallUpdate(
                            callId = cur.callId,
                            callState = CallSyncState.ACTIVE,
                            phoneNumber = nextNum,
                            cnapName = nextName,
                            canSwapOverride = true,
                            canMergeOverride = cur.canMerge,
                            isConferenceOverride = cur.isConference,
                            secondaryCallNumberOverride = if (cur.secondaryCallNumber != null) prevNum else null,
                            secondaryCallNameOverride = if (cur.secondaryCallNumber != null) prevName else null
                        )
                    }
                    _state.value = _state.value.copy(
                        isOnHold = false,
                        lastControlStatus = if (swapped) "Swapped active and held calls" else "Call swap requested"
                    )
                } else {
                    _state.value = _state.value.copy(
                        lastControlStatus = if (swapped) "Swapped active and held calls" else "Call swap requested"
                    )
                }
                swapped
            }

            CallActionType.MERGE_CONFERENCE -> {
                val merged = BridgeInCallService.mergeIntoConferenceCall() ||
                    CallNotificationListener.triggerCachedDialerMerge()
                if (!hostDefaultDialer) {
                    val cur = _state.value.activeCall
                    if (cur != null) {
                        handleLocalTelecomCallUpdate(
                            callId = cur.callId,
                            callState = CallSyncState.ACTIVE,
                            phoneNumber = cur.phoneNumber,
                            cnapName = cur.cnapName,
                            canSwapOverride = false,
                            canMergeOverride = false,
                            isConferenceOverride = true,
                            secondaryCallNumberOverride = cur.secondaryCallNumber,
                            secondaryCallNameOverride = cur.secondaryCallName
                        )
                    }
                    _state.value = _state.value.copy(
                        isConference = true,
                        canMerge = false,
                        isOnHold = false,
                        lastControlStatus = if (merged) "Calls merged into conference" else "Conference merge requested"
                    )
                } else {
                    _state.value = _state.value.copy(
                        lastControlStatus = if (merged) "Calls merged into conference" else "Conference merge requested"
                    )
                }
                merged
            }

            CallActionType.SPLIT_CONFERENCE_PARTICIPANT -> {
                val targetId = command.targetCallId
                val split = !targetId.isNullOrBlank() &&
                    BridgeInCallService.separateFromConference(targetId)
                _state.value = _state.value.copy(
                    lastControlStatus = if (split) {
                        "Split participant from conference"
                    } else {
                        "Conference participant not found to split"
                    }
                )
                split
            }

            CallActionType.DISCONNECT_CONFERENCE_PARTICIPANT -> {
                val targetId = command.targetCallId
                val disconnected = !targetId.isNullOrBlank() &&
                    BridgeInCallService.disconnectConferenceParticipant(targetId)
                _state.value = _state.value.copy(
                    lastControlStatus = if (disconnected) {
                        "Disconnected conference participant"
                    } else {
                        "Conference participant not found to disconnect"
                    }
                )
                disconnected
            }
        }
    }

    private fun dispatchMediaHeadsetHookKey(): Boolean {
        val am = audioManager ?: return false
        return safeRunLogged("DispatchMediaHeadsetHook") {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK)
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            true
        } ?: false
    }

    private fun playLocalDtmfFeedback(digit: Char) {
        val toneType = when (digit) {
            '0' -> ToneGenerator.TONE_DTMF_0
            '1' -> ToneGenerator.TONE_DTMF_1
            '2' -> ToneGenerator.TONE_DTMF_2
            '3' -> ToneGenerator.TONE_DTMF_3
            '4' -> ToneGenerator.TONE_DTMF_4
            '5' -> ToneGenerator.TONE_DTMF_5
            '6' -> ToneGenerator.TONE_DTMF_6
            '7' -> ToneGenerator.TONE_DTMF_7
            '8' -> ToneGenerator.TONE_DTMF_8
            '9' -> ToneGenerator.TONE_DTMF_9
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        scope.launch(Dispatchers.IO) {
            safeRunLogged("PlayLocalDtmfFeedback") {
                synchronized(dtmfLock) {
                    if (dtmfToneGenerator == null) {
                        dtmfToneGenerator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50)
                    }
                    dtmfToneGenerator?.startTone(toneType, 150)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun executeDialIntent(phoneNumber: String, simSlotIndex: Int = -1): Boolean {
        val cleaned = phoneNumber.trim()
        if (cleaned.isEmpty()) return false
        if (!hasPermission(Manifest.permission.CALL_PHONE)) {
            _state.value = _state.value.copy(
                lastControlStatus = "SIM Host requires CALL_PHONE permission to place call to $cleaned"
            )
            return false
        }
        return try {
            val uri = Uri.fromParts("tel", cleaned, null)
            val tm = telecomManager
            val hasExistingOffHookCall = safeRunLogged("CheckExistingOffHookCall") {
                val telMgr = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
                @Suppress("DEPRECATION")
                telMgr?.callState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
            } ?: false
            if (tm != null && (!hasExistingOffHookCall || BridgeInCallService.activeInstance != null)) {
                val extras = Bundle()
                if (simSlotIndex >= 0 && hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                    safeRunLogged("ResolveSimPhoneAccount") {
                        val accounts = tm.callCapablePhoneAccounts
                        val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                        val subInfo = subMgr?.getActiveSubscriptionInfoForSimSlotIndex(simSlotIndex)
                        val targetAccount = if (subInfo != null) {
                            val telMgr = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
                            accounts.firstOrNull { handle ->
                                val matchedBySubId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && telMgr != null) {
                                    safeRunLogged("CheckHandleSubId") {
                                        telMgr.getSubscriptionId(handle) == subInfo.subscriptionId
                                    } == true
                                } else {
                                    false
                                }
                                matchedBySubId ||
                                    handle.id == subInfo.subscriptionId.toString() ||
                                    (!subInfo.iccId.isNullOrBlank() && handle.id.contains(subInfo.iccId, ignoreCase = true))
                            } ?: accounts.getOrNull(simSlotIndex)
                        } else {
                            accounts.getOrNull(simSlotIndex)
                        }
                        if (targetAccount != null) {
                            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, targetAccount)
                        }
                    }
                }
                tm.placeCall(uri, extras)
            } else {
                val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(cleaned)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (simSlotIndex >= 0) {
                        putExtra("com.android.phone.force.slot", true)
                        putExtra("com.android.phone.extra.slot", simSlotIndex)
                        putExtra("slot", simSlotIndex)
                        putExtra("simSlot", simSlotIndex)
                    }
                }
                context.startActivity(intent)
            }
            val simNote = if (simSlotIndex >= 0) " on SIM ${simSlotIndex + 1}" else ""
            _state.value = _state.value.copy(
                lastControlStatus = "SIM Host placing cellular call to $cleaned$simNote"
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            Log.w(TAG, "executeDialIntent failed: ${e.message}", e)
            _state.value = _state.value.copy(
                lastControlStatus = "SIM Host dial error: ${e.message}"
            )
            false
        }
    }

    // =========================================================================
    // 2. 3-Source Caller Name Harvester (Contacts + Indian CNAP + Truecaller Lite)
    // =========================================================================

    fun lookupContactName(phoneNumber: String): String? {
        val cleaned = phoneNumber.trim()
        if (cleaned.isEmpty() || !hasPermission(Manifest.permission.READ_CONTACTS)) return null
        val cached = contactNameCache.get(cleaned)
        if (cached != null) {
            return cached.takeIf { it.isNotEmpty() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) {
                lookupContactNameSync(cleaned)
            }
            return null
        }
        return lookupContactNameSync(cleaned)
    }

    private suspend fun lookupContactNameOnIo(phoneNumber: String): String? = withContext(Dispatchers.IO) {
        val cleaned = phoneNumber.trim()
        if (cleaned.isEmpty() || !hasPermission(Manifest.permission.READ_CONTACTS)) return@withContext null
        val cached = contactNameCache.get(cleaned)
        if (cached != null) {
            return@withContext cached.takeIf { it.isNotEmpty() }
        }
        lookupContactNameSync(cleaned)
    }

    private fun lookupContactNameSync(cleaned: String): String? {
        val lookupUri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(cleaned)
        )
        val resolved = safeRunLogged("LookupContactName") {
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }
        contactNameCache.put(cleaned, resolved.orEmpty())
        return resolved
    }

    @Suppress("DEPRECATION")
    private fun readHardwareAudioFlags(): Triple<Boolean, Boolean, Boolean> {
        val am = audioManager ?: return Triple(
            _state.value.isSpeakerphoneOn,
            _state.value.isBluetoothScoOn,
            _state.value.isMuted
        )
        val inCallAudio = BridgeInCallService.activeInstance?.callAudioState
        val speaker = if (inCallAudio != null) {
            inCallAudio.route == CallAudioState.ROUTE_SPEAKER
        } else {
            safeRunLogged("ReadSpeakerAudioFlag") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || am.isSpeakerphoneOn
                } else {
                    am.isSpeakerphoneOn
                }
            } ?: _state.value.isSpeakerphoneOn
        }
        val btSco = if (inCallAudio != null) {
            inCallAudio.route == CallAudioState.ROUTE_BLUETOOTH
        } else {
            safeRunLogged("ReadBluetoothAudioFlag") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val type = am.communicationDevice?.type
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        am.isBluetoothScoOn
                } else {
                    am.isBluetoothScoOn
                }
            } ?: _state.value.isBluetoothScoOn
        }
        val muted = safeRunLogged("ReadMuteAudioFlag") {
            inCallAudio?.isMuted ?: am.isMicrophoneMute
        } ?: _state.value.isMuted
        return Triple(speaker, btSco, muted)
    }

    private fun broadcastUpdatedHardwareFlags() {
        scope.launch(Dispatchers.IO) {
            broadcastUpdatedHardwareFlagsSync()
        }
    }

    private suspend fun broadcastUpdatedHardwareFlagsSync() {
        val current = _state.value.activeCall ?: return
        val (speaker, btSco, muted) = readHardwareAudioFlags()
        val connectedAt = _state.value.callConnectedAtElapsedMs
        val durationSec = if (connectedAt > 0L) {
            ((SystemClock.elapsedRealtime() - connectedAt) / 1000L).toInt().coerceAtLeast(0)
        } else {
            _state.value.callDurationSec
        }
        val updated = current.copy(
            isSpeakerphoneOn = speaker,
            isBluetoothScoOn = btSco,
            isMuted = muted,
            isOnHold = _state.value.isOnHold,
            callDurationSec = durationSec,
            callConnectedAtElapsedMs = connectedAt
        )
        enqueueOutboundPacket(updated)
        _state.value = _state.value.copy(
            activeCall = updated,
            isSpeakerphoneOn = speaker,
            isBluetoothScoOn = btSco,
            isMuted = muted,
            callDurationSec = durationSec
        )
    }

    fun handleLocalTelecomCallUpdate(
        callId: String,
        callState: CallSyncState,
        phoneNumber: String,
        cnapName: String? = null,
        truecallerOverride: String? = null,
        isSpamOverride: Boolean? = null,
        simSlotIndex: Int = -1,
        canSwapOverride: Boolean? = null,
        canMergeOverride: Boolean? = null,
        isConferenceOverride: Boolean? = null,
        secondaryCallNumberOverride: String? = null,
        secondaryCallNameOverride: String? = null,
        canHoldOverride: Boolean? = null,
        conferenceParticipantsOverride: List<ConferenceParticipant>? = null
    ) {
        val current = _state.value.activeCall
        val resolvedCallId = callId.ifBlank { current?.callId ?: "call-${System.currentTimeMillis()}" }
        val resolvedNumber = phoneNumber.ifBlank { current?.phoneNumber.orEmpty() }
        val contactName = cachedContactName(resolvedNumber) ?: current?.contactName
        val resolvedCnap = cnapName?.takeIf { it.isNotBlank() } ?: current?.cnapName
        val resolvedTruecaller = sanitizeTruecallerCandidateName(truecallerOverride)
            ?: current?.truecallerName
        val resolvedSpam = isSpamOverride ?: current?.isSpam ?: false

        val (speaker, btSco, muted) = readHardwareAudioFlags()
        val isOnHold = callState == CallSyncState.HOLDING
        val isEnded = callState == CallSyncState.IDLE || callState == CallSyncState.DISCONNECTED
        val hostDefaultDialer = isHostDefaultDialerNow()

        val connectedAtElapsedMs = when {
            isEnded -> 0L
            callState == CallSyncState.ACTIVE -> {
                val existing = _state.value.callConnectedAtElapsedMs
                if (existing > 0L && current?.callId == resolvedCallId) {
                    existing
                } else {
                    SystemClock.elapsedRealtime()
                }
            }
            else -> {
                if (current?.callId == resolvedCallId) _state.value.callConnectedAtElapsedMs else 0L
            }
        }
        val durationSec = if (isEnded || connectedAtElapsedMs <= 0L) {
            0
        } else {
            ((SystemClock.elapsedRealtime() - connectedAtElapsedMs) / 1000L).toInt().coerceAtLeast(0)
        }

        val activeCount = BridgeInCallService.activeCalls.size
        val canSwapNow = canSwapOverride ?: (activeCount >= 2 || current?.canSwap == true)
        val canMergeNow = canMergeOverride ?: (activeCount >= 2 || current?.canMerge == true)
        val isConfNow = isConferenceOverride ?: (current?.isConference == true)
        val secNumber = secondaryCallNumberOverride ?: current?.secondaryCallNumber
        val secName = secondaryCallNameOverride ?: (secNumber?.let { cachedContactName(it) } ?: current?.secondaryCallName)
        val canHoldNow = if (isEnded) false else (canHoldOverride ?: (callState == CallSyncState.ACTIVE || callState == CallSyncState.HOLDING))
        val confParticipantsNow = if (isEnded) emptyList() else (conferenceParticipantsOverride ?: current?.conferenceParticipants ?: emptyList())

        val packet = ControlPacket.CallEventPacket(
            state = callState,
            phoneNumber = resolvedNumber.ifBlank { "Unknown" },
            contactName = contactName,
            cnapName = resolvedCnap,
            truecallerName = resolvedTruecaller,
            isSpam = resolvedSpam,
            callId = resolvedCallId,
            timestampMs = System.currentTimeMillis(),
            isSpeakerphoneOn = speaker,
            isBluetoothScoOn = btSco,
            isMuted = muted,
            isOnHold = isOnHold,
            callDurationSec = durationSec,
            isHostDefaultDialer = hostDefaultDialer,
            simSlotIndex = if (simSlotIndex >= 0) simSlotIndex else (current?.simSlotIndex ?: -1),
            canSwap = if (isEnded) false else canSwapNow,
            canMerge = if (isEnded) false else canMergeNow,
            isConference = if (isEnded) false else isConfNow,
            secondaryCallNumber = if (isEnded) null else secNumber,
            secondaryCallName = if (isEnded) null else secName,
            isRemoteMirroredCall = false,
            conferenceParticipants = confParticipantsNow,
            canHold = canHoldNow,
            callConnectedAtElapsedMs = connectedAtElapsedMs,
            activeRelayMode = if (isEnded) CallAudioRelayMode.OFF else callAudioRelayEngine.status.value.mode,
            canInjectCarrierDtmf = hostDefaultDialer
        )

        if (isEnded) {
            callAudioRelayEngine.stop(notifyPeer = true)
        }
        enqueueOutboundPacket(packet)
        headphoneController.onCallStateUpdated(packet.callId, callState)
        if (callState == CallSyncState.RINGING) {
            onHostIncomingCallHook(packet)
        } else if (isEnded) {
            onCallTerminatedHook(packet.callId)
        }

        val updatedRecent = if (isEnded) {
            onCallEnded()
            (listOf(packet) + _state.value.recentCalls).distinctBy { it.callId }.take(15)
        } else {
            _state.value.recentCalls
        }

        val harvestSource = when {
            !resolvedTruecaller.isNullOrBlank() -> "Source 3: Truecaller ($resolvedTruecaller)"
            !resolvedCnap.isNullOrBlank() -> "Source 2: Telecom CNAP ($resolvedCnap)"
            !contactName.isNullOrBlank() -> "Source 1: Contacts ($contactName)"
            else -> "Raw Number (${packet.phoneNumber})"
        }

        _state.value = _state.value.copy(
            activeCall = if (isEnded) null else packet,
            recentCalls = updatedRecent,
            isSpeakerphoneOn = speaker,
            isBluetoothScoOn = btSco,
            isMuted = muted,
            isOnHold = isOnHold,
            callDurationSec = durationSec,
            callConnectedAtElapsedMs = connectedAtElapsedMs,
            contactSourceName = contactName,
            cnapSourceName = resolvedCnap,
            truecallerSourceName = resolvedTruecaller,
            isSpamWarning = resolvedSpam,
            truecallerSpamLabel = if (resolvedSpam) "SPAM WARNING" else null,
            isHostDefaultDialer = hostDefaultDialer,
            canSwap = packet.canSwap,
            canMerge = packet.canMerge,
            isConference = packet.isConference,
            secondaryCallNumber = packet.secondaryCallNumber,
            secondaryCallName = packet.secondaryCallName,
            canHold = packet.canHold,
            conferenceParticipants = packet.conferenceParticipants,
            isRemoteMirroredCall = false,
            lastHarvestSource = harvestSource,
            lastControlStatus = "Call ${callState.name}: ${resolveBestDisplayName(packet)}"
        )

        if (!isEnded && contactName == null && resolvedNumber.isNotBlank()) {
            scope.launch(Dispatchers.IO) {
                val lookedUp = lookupContactNameOnIo(resolvedNumber) ?: return@launch
                val cur = _state.value.activeCall
                if (cur != null && cur.callId == resolvedCallId && cur.contactName.isNullOrBlank()) {
                    val enriched = cur.copy(contactName = lookedUp)
                    enqueueOutboundPacket(enriched)
                    _state.value = _state.value.copy(
                        activeCall = enriched,
                        contactSourceName = lookedUp,
                        lastControlStatus = "Call ${callState.name}: ${resolveBestDisplayName(enriched)}"
                    )
                }
            }
        }
    }

    fun onTruecallerHarvested(event: TruecallerHarvestEvent) {
        if (!truecallerHarvesterEnabled) return
        val rawCandidate = sanitizeTruecallerCandidateName(event.callerName)
        val isPhoneOnly = event.callerName.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }
        val active = _state.value.activeCall
        val number = event.phoneNumber?.takeIf { it.isNotBlank() }
            ?: (if (isPhoneOnly) event.callerName.trim() else null)
            ?: active?.phoneNumber
            ?: "Unknown"

        val sanitizedCallerName = if (isPhoneOnly) null else rawCandidate
        val callId = active?.callId ?: "tc-${event.timestampMs}"
        val callState = event.detectedCallState.takeIf { it != CallSyncState.IDLE }
            ?: active?.state
            ?: CallSyncState.RINGING

        val resolvedContact = cachedContactName(number) ?: active?.contactName
        val (speaker, btSco, muted) = readHardwareAudioFlags()
        val hostDefaultDialer = isHostDefaultDialerNow()
        val connectedAtElapsedMs = _state.value.callConnectedAtElapsedMs
        val durationSec = if (connectedAtElapsedMs > 0L) {
            ((SystemClock.elapsedRealtime() - connectedAtElapsedMs) / 1000L).toInt().coerceAtLeast(0)
        } else {
            _state.value.callDurationSec
        }
        val updatedPacket = ControlPacket.CallEventPacket(
            state = callState,
            phoneNumber = number,
            contactName = resolvedContact,
            cnapName = active?.cnapName,
            truecallerName = sanitizedCallerName ?: active?.truecallerName,
            isSpam = event.isSpam || (active?.isSpam == true),
            callId = callId,
            timestampMs = event.timestampMs,
            isSpeakerphoneOn = speaker,
            isBluetoothScoOn = btSco,
            isMuted = muted,
            isOnHold = _state.value.isOnHold,
            callDurationSec = durationSec,
            isHostDefaultDialer = hostDefaultDialer,
            callConnectedAtElapsedMs = connectedAtElapsedMs
        )

        enqueueOutboundPacket(updatedPacket)
        if (callState == CallSyncState.RINGING) {
            onHostIncomingCallHook(updatedPacket)
        }

        _state.value = _state.value.copy(
            activeCall = updatedPacket,
            contactSourceName = resolvedContact,
            truecallerSourceName = updatedPacket.truecallerName,
            isSpamWarning = updatedPacket.isSpam,
            truecallerSpamLabel = if (updatedPacket.isSpam) "SPAM WARNING" else null,
            isHostDefaultDialer = updatedPacket.isHostDefaultDialer,
            callDurationSec = durationSec,
            lastHarvestSource = "Source 3 (${event.source}): ${updatedPacket.truecallerName ?: number}",
            lastControlStatus = if (updatedPacket.isSpam) {
                "Truecaller SPAM WARNING for ${updatedPacket.truecallerName ?: number}"
            } else {
                "Harvested Caller ID: ${updatedPacket.truecallerName ?: number}"
            }
        )
    }

    fun onRemoteCallEventReceived(packet: ControlPacket.CallEventPacket) {
        val isEnded = packet.state == CallSyncState.IDLE || packet.state == CallSyncState.DISCONNECTED
        val connectedAtElapsedMs = when {
            isEnded -> 0L
            packet.state == CallSyncState.ACTIVE -> {
                val existing = _state.value.callConnectedAtElapsedMs
                if (existing > 0L && _state.value.activeCall?.callId == packet.callId) {
                    existing
                } else {
                    SystemClock.elapsedRealtime() - (packet.callDurationSec.coerceAtLeast(0) * 1000L)
                }
            }
            else -> {
                if (_state.value.activeCall?.callId == packet.callId) _state.value.callConnectedAtElapsedMs else 0L
            }
        }
        val remotePacket = packet.copy(
            isRemoteMirroredCall = true,
            callConnectedAtElapsedMs = connectedAtElapsedMs
        )
        headphoneController.onCallStateUpdated(remotePacket.callId, remotePacket.state)

        if (isEnded) {
            callAudioRelayEngine.stop(notifyPeer = false)
            cancelRemoteCallDndBypassNotification()
            onCallTerminatedHook(remotePacket.callId)
        } else if (remotePacket.state == CallSyncState.RINGING) {
            postRemoteCallDndBypassNotification(remotePacket)
            onRemoteIncomingCallHook(remotePacket)
        } else if (remotePacket.state == CallSyncState.ACTIVE) {
            postRemoteCallDndBypassNotification(remotePacket)
            onCallTerminatedHook(remotePacket.callId)
        } else if (remotePacket.state == CallSyncState.HOLDING) {
            postRemoteCallDndBypassNotification(remotePacket)
        }

        val updatedRecent = if (isEnded) {
            (listOf(remotePacket) + _state.value.recentCalls).distinctBy { it.callId }.take(15)
        } else {
            _state.value.recentCalls
        }

        _state.value = _state.value.copy(
            activeCall = if (isEnded) null else remotePacket,
            recentCalls = updatedRecent,
            isSpeakerphoneOn = if (isEnded) false else remotePacket.isSpeakerphoneOn,
            isBluetoothScoOn = if (isEnded) false else remotePacket.isBluetoothScoOn,
            isMuted = if (isEnded) false else remotePacket.isMuted,
            isOnHold = if (isEnded) false else remotePacket.isOnHold || remotePacket.state == CallSyncState.HOLDING,
            callDurationSec = if (isEnded) 0 else maxOf(_state.value.callDurationSec, remotePacket.callDurationSec),
            callConnectedAtElapsedMs = connectedAtElapsedMs,
            contactSourceName = if (isEnded) null else remotePacket.contactName,
            cnapSourceName = if (isEnded) null else remotePacket.cnapName,
            truecallerSourceName = if (isEnded) null else remotePacket.truecallerName,
            isSpamWarning = if (isEnded) false else remotePacket.isSpam,
            truecallerSpamLabel = if (!isEnded && remotePacket.isSpam) "SPAM WARNING" else null,
            isHostDefaultDialer = remotePacket.isHostDefaultDialer,
            canSwap = if (isEnded) false else remotePacket.canSwap,
            canMerge = if (isEnded) false else remotePacket.canMerge,
            isConference = if (isEnded) false else remotePacket.isConference,
            secondaryCallNumber = if (isEnded) null else remotePacket.secondaryCallNumber,
            secondaryCallName = if (isEnded) null else remotePacket.secondaryCallName,
            canHold = if (isEnded) false else remotePacket.canHold,
            conferenceParticipants = if (isEnded) emptyList() else remotePacket.conferenceParticipants,
            isRemoteMirroredCall = !isEnded,
            activeRelayMode = if (isEnded) CallAudioRelayMode.OFF else remotePacket.activeRelayMode,
            canInjectCarrierDtmf = remotePacket.canInjectCarrierDtmf,
            lastHarvestSource = when {
                !remotePacket.truecallerName.isNullOrBlank() -> "Truecaller: ${remotePacket.truecallerName}"
                !remotePacket.cnapName.isNullOrBlank() -> "CNAP: ${remotePacket.cnapName}"
                !remotePacket.contactName.isNullOrBlank() -> "Contacts: ${remotePacket.contactName}"
                else -> remotePacket.phoneNumber
            },
            lastControlStatus = "Remote Call ${remotePacket.state.name}: ${resolveBestDisplayName(remotePacket)}"
        )
    }

    @SuppressLint("MissingPermission")
    private fun postRemoteCallDndBypassNotification(packet: ControlPacket.CallEventPacket) {
        scope.launch(Dispatchers.IO) {
            safeRunLogged("PostRemoteCallDndBypassNotification") {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return@safeRunLogged
            val channelId = "omni_bridge_remote_calls_popup"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(
                    channelId,
                    "Incoming Remote Calls (Heads-Up Popup)",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Compact heads-up incoming call popup alerts on secondary devices"
                    setBypassDnd(true)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    enableVibration(true)
                }
                nm.createNotificationChannel(channel)
            }
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val pendingIntent = android.app.PendingIntent.getActivity(
                context,
                8811,
                openAppIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val callerDisplay = resolveBestDisplayName(packet)
            val simSuffix = if (packet.simSlotIndex >= 0) " · SIM ${packet.simSlotIndex + 1}" else ""
            val hostDeviceName = HybridTransportService.activeRouter?.peers?.value
                ?.firstOrNull { it.connectionLifecycleState == ConnectionLifecycleState.CONNECTED }
                ?.let { (it.customAliasName ?: it.deviceName).takeIf(String::isNotBlank) }
            val hostSuffix = if (!hostDeviceName.isNullOrBlank()) " • $hostDeviceName" else ""
            val isRinging = packet.state == CallSyncState.RINGING
            val isOnHold = packet.state == CallSyncState.HOLDING || packet.isOnHold

            val muteIntent = Intent(context, HybridTransportService::class.java).apply {
                action = HybridTransportService.ACTION_REMOTE_CALL_MUTE
                putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
            }
            val mutePi = android.app.PendingIntent.getService(
                context,
                8815,
                muteIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val builder = androidx.core.app.NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_notification_bridge)
                .setColor(
                    if (isRinging) com.omni.bridge.ui.theme.NotificationThemeResolver.resolveSuccessAccentArgb(context)
                    else com.omni.bridge.ui.theme.NotificationThemeResolver.resolveAccentArgb(context)
                )
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(pendingIntent)

            if (isRinging) {
                val answerIntent = Intent(context, HybridTransportService::class.java).apply {
                    action = HybridTransportService.ACTION_REMOTE_CALL_ANSWER
                    putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
                }
                val answerPi = android.app.PendingIntent.getService(
                    context,
                    8812,
                    answerIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val declineIntent = Intent(context, HybridTransportService::class.java).apply {
                    action = HybridTransportService.ACTION_REMOTE_CALL_DECLINE
                    putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
                }
                val declinePi = android.app.PendingIntent.getService(
                    context,
                    8813,
                    declineIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                builder
                    .setContentTitle(callerDisplay)
                    .setContentText("${packet.phoneNumber}$simSuffix")
                    .setSubText("Incoming Call$hostSuffix")
                    .addAction(R.drawable.ic_notification_bridge, "Answer", answerPi)
                    .addAction(R.drawable.ic_notification_bridge, "Decline", declinePi)
                    .addAction(R.drawable.ic_notification_bridge, "Mute", mutePi)
            } else {
                val speakerIntent = Intent(context, HybridTransportService::class.java).apply {
                    action = HybridTransportService.ACTION_REMOTE_CALL_TOGGLE_SPEAKER
                    putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
                }
                val speakerPi = android.app.PendingIntent.getService(
                    context,
                    8818,
                    speakerIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val holdIntent = Intent(context, HybridTransportService::class.java).apply {
                    action = HybridTransportService.ACTION_REMOTE_CALL_TOGGLE_HOLD
                    putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
                }
                val holdPi = android.app.PendingIntent.getService(
                    context,
                    8816,
                    holdIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val endIntent = Intent(context, HybridTransportService::class.java).apply {
                    action = HybridTransportService.ACTION_REMOTE_CALL_END
                    putExtra(HybridTransportService.EXTRA_CALL_ID, packet.callId)
                }
                val endPi = android.app.PendingIntent.getService(
                    context,
                    8817,
                    endIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                val statusLabel = if (isOnHold) "On Hold" else "Active Call"
                val speakerLabel = if (packet.isSpeakerphoneOn) "Earpiece" else "Speaker"
                builder
                    .setContentTitle(callerDisplay)
                    .setContentText("$statusLabel · ${packet.phoneNumber}$simSuffix")
                    .setSubText("Remote Call$hostSuffix")
                    .setSilent(true)
                    .addAction(
                        R.drawable.ic_notification_bridge,
                        if (isOnHold) "Resume" else if (packet.isMuted) "Unmute" else "Mute",
                        if (isOnHold) holdPi else mutePi
                    )
                    .addAction(R.drawable.ic_notification_bridge, speakerLabel, speakerPi)
                    .addAction(R.drawable.ic_notification_bridge, "End Call", endPi)
            }

            nm.notify(8811, builder.build())
            }
        }
    }

    private fun cancelRemoteCallDndBypassNotification() {
        scope.launch(Dispatchers.IO) {
            safeRunLogged("CancelRemoteCallDndBypassNotification") {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(8811)
            }
        }
    }

    // =========================================================================
    // 3. 4-Mode Call Audio Routing
    // =========================================================================

    fun handleCallAudioRelayControl(
        packet: ControlPacket.CallAudioRelayControlPacket,
        peerIp: String?
    ) {
        if (!peerIp.isNullOrBlank()) {
            lastKnownPeerIp = peerIp
        }
        val effectiveIp = packet.peerHostIp?.takeIf { it.isNotBlank() } ?: peerIp ?: lastKnownPeerIp
        if (!packet.enable) {
            callAudioRelayEngine.stop(notifyPeer = false)
            _state.value = _state.value.copy(
                activeRelayMode = CallAudioRelayMode.OFF,
                relayTransportLabel = "",
                lastControlStatus = "Call audio relay stopped"
            )
            return
        }
        if (packet.role == "COMPANION_REQUEST") {
            val activeMode = callAudioRelayEngine.startAsHost(
                peerIp = effectiveIp,
                udpPort = packet.udpPort
            )
            val status = callAudioRelayEngine.status.value
            _state.value = _state.value.copy(
                selectedAudioRoute = if (activeMode != CallAudioRelayMode.OFF) AudioRouteTarget.BRIDGE_AUDIO_RELAY else _state.value.selectedAudioRoute,
                activeRelayMode = activeMode,
                relayTransportLabel = status.transportLabel,
                lastControlStatus = status.lastError ?: "Call relay active (${status.transportLabel})"
            )
        } else if (packet.role == "HOST_ACTIVE") {
            val started = callAudioRelayEngine.startAsCompanion(
                hostIp = effectiveIp,
                mode = packet.activeMode,
                udpPort = packet.udpPort
            )
            val status = callAudioRelayEngine.status.value
            _state.value = _state.value.copy(
                selectedAudioRoute = if (started) AudioRouteTarget.BRIDGE_AUDIO_RELAY else _state.value.selectedAudioRoute,
                activeRelayMode = if (started) status.mode else CallAudioRelayMode.OFF,
                relayTransportLabel = status.transportLabel,
                lastControlStatus = status.lastError ?: "Receiving call audio (${status.transportLabel})"
            )
        }
    }

    fun handleCallAudioRelayFrame(packet: ControlPacket.CallAudioRelayFramePacket) {
        callAudioRelayEngine.onInboundControlAudioFrame(packet)
    }

    fun applyCallAudioRoute(target: AudioRouteTarget, broadcastAfter: Boolean = false) {
        val nextSpeaker = target == AudioRouteTarget.SPEAKER
        val nextBt = target == AudioRouteTarget.BLUETOOTH_HEADSET
        val hostDefaultDialer = isHostDefaultDialerNow()
        if (!hostDefaultDialer) {
            _state.value = _state.value.copy(
                selectedAudioRoute = target,
                isSpeakerphoneOn = nextSpeaker,
                isBluetoothScoOn = nextBt
            )
        } else {
            _state.value = _state.value.copy(selectedAudioRoute = target)
        }

        scope.launch(Dispatchers.IO) {
            if (target == AudioRouteTarget.BRIDGE_AUDIO_RELAY) {
                val activeMode = callAudioRelayEngine.startAsHost(peerIp = lastKnownPeerIp)
                val relayStatus = callAudioRelayEngine.status.value
                _state.value = _state.value.copy(
                    activeRelayMode = activeMode,
                    relayTransportLabel = relayStatus.transportLabel,
                    lastControlStatus = relayStatus.lastError ?: "Call relay: ${relayStatus.transportLabel}"
                )
            } else {
                callAudioRelayEngine.stop(notifyPeer = true)
                audioRouteManager.applyRoute(target, BridgeInCallService.activeInstance)
                _state.value = _state.value.copy(
                    activeRelayMode = CallAudioRelayMode.OFF,
                    relayTransportLabel = ""
                )
            }
            if (broadcastAfter) {
                broadcastUpdatedHardwareFlagsSync()
            }
        }
    }

    fun setMicrophoneMuted(muted: Boolean, broadcastAfter: Boolean = false) {
        val hostDefaultDialer = isHostDefaultDialerNow()
        if (!hostDefaultDialer) {
            _state.value = _state.value.copy(
                isMuted = muted,
                activeCall = _state.value.activeCall?.copy(isMuted = muted),
                lastControlStatus = if (muted) "Call microphone muted" else "Call microphone unmuted"
            )
        } else {
            _state.value = _state.value.copy(
                lastControlStatus = if (muted) "Mute requested" else "Unmute requested"
            )
        }
        scope.launch(Dispatchers.IO) {
            safeRunLogged("SetMicrophoneMuted") {
                val activeInCall = BridgeInCallService.activeInstance
                if (activeInCall != null) {
                    activeInCall.setMuted(muted)
                } else {
                    CallNotificationListener.triggerCachedDialerMute()
                }
                audioManager?.let { am ->
                    if (am.mode != AudioManager.MODE_IN_CALL && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = AudioManager.MODE_IN_COMMUNICATION
                    }
                    am.isMicrophoneMute = muted
                }
            }
            if (broadcastAfter) {
                broadcastUpdatedHardwareFlagsSync()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun endCallCompat(telecom: TelecomManager?): Boolean {
        if (telecom == null) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            safeRunLogged("TelecomEndCall") { telecom.endCall() } ?: false
        } else {
            // Android 8.0/8.1 (API 26-27): Reflection fallback via ITelecomService / ITelephony
            safeRunLogged("EndCallViaITelecomService") {
                val getTelecomService = telecom.javaClass.getDeclaredMethod("getTelecomService")
                getTelecomService.isAccessible = true
                val iTelecomService = getTelecomService.invoke(telecom)
                if (iTelecomService != null) {
                    val endCallMethod = safeRunLogged("FindEndCallWithPkg") {
                        iTelecomService.javaClass.getDeclaredMethod("endCall", String::class.java)
                    } ?: iTelecomService.javaClass.getDeclaredMethod("endCall")
                    endCallMethod.isAccessible = true
                    val res = if (endCallMethod.parameterTypes.size == 1) {
                        endCallMethod.invoke(iTelecomService, context.packageName)
                    } else {
                        endCallMethod.invoke(iTelecomService)
                    }
                    (res as? Boolean) ?: true
                } else {
                    null
                }
            } ?: safeRunLogged("EndCallViaITelephony") {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
                if (tm != null) {
                    val getITelephony = tm.javaClass.getDeclaredMethod("getITelephony")
                    getITelephony.isAccessible = true
                    val iTelephony = getITelephony.invoke(tm)
                    if (iTelephony != null) {
                        val endCall = iTelephony.javaClass.getDeclaredMethod("endCall")
                        endCall.isAccessible = true
                        (endCall.invoke(iTelephony) as? Boolean) ?: true
                    } else false
                } else false
            } ?: false
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return runCatching {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "TelecomAndTruecaller"
        private const val TONE_DTMF_3_SAFE = ToneGenerator.TONE_DTMF_3
        private const val TONE_DTME_3_SAFE = ToneGenerator.TONE_DTMF_3

        fun sanitizeTruecallerCandidateName(rawName: String?): String? {
            val trimmed = rawName?.trim() ?: return null
            val isPhoneOnly = trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }
            if (isPhoneOnly && trimmed.filter { it.isDigit() }.length >= 5) {
                return trimmed
            }
            if (CallNotificationListener.isGenericNoiseLabel(trimmed)) return null
            return trimmed
        }

        fun resolveBestDisplayName(packet: ControlPacket.CallEventPacket): String {
            return packet.contactName?.takeIf { it.isNotBlank() }
                ?: packet.truecallerName?.takeIf { it.isNotBlank() }
                ?: packet.cnapName?.takeIf { it.isNotBlank() }
                ?: packet.phoneNumber.ifBlank { "Unknown Caller" }
        }
    }
}
