package com.omni.bridge.ui

import com.omni.bridge.R
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioRouteTarget
import com.omni.bridge.CallBridgeState
import com.omni.bridge.CallSyncState
import com.omni.bridge.ConferenceParticipant
import com.omni.bridge.service.BridgeInCallService
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun FullScreenCallOverlay(
    callState: CallBridgeState,
    onAnswer: () -> Unit,
    onRejectOrHangup: () -> Unit,
    onSelectAudioRoute: (AudioRouteTarget) -> Unit,
    onToggleMute: () -> Unit,
    onMinimize: () -> Unit,
    onToggleHold: () -> Unit = {},
    onSendDtmf: (Char) -> Unit = {},
    canHold: Boolean = callState.isHostDefaultDialer,
    conferenceParticipants: List<ConferenceParticipant> = emptyList(),
    onSwapCalls: () -> Unit = {},
    onMergeConference: () -> Unit = {},
    onSplitParticipant: (String) -> Unit = { BridgeInCallService.separateFromConference(it) },
    onRemoveParticipant: (String) -> Unit = { BridgeInCallService.disconnectConferenceParticipant(it) }
) {
    val activeCall = callState.activeCall ?: return
    val baseDurationSec = maxOf(callState.callDurationSec, activeCall.callDurationSec)
    val connectedAtElapsedMs = remember(activeCall.callId, activeCall.state, baseDurationSec, activeCall.timestampMs) {
        when {
            baseDurationSec > 0 -> SystemClock.elapsedRealtime() - baseDurationSec * 1000L
            activeCall.timestampMs > 0L ->
                SystemClock.elapsedRealtime() - (System.currentTimeMillis() - activeCall.timestampMs).coerceAtLeast(0L)
            else -> SystemClock.elapsedRealtime()
        }
    }
    var showDtmfPad by remember { mutableStateOf(false) }
    var dtmfSequence by remember { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val isHostDefaultDialer = callState.isHostDefaultDialer
    val liveParticipants by BridgeInCallService.conferenceParticipants.collectAsState()
    val isConference = callState.isConference || activeCall.isConference
    val participants = conferenceParticipants.ifEmpty {
        callState.conferenceParticipants.ifEmpty {
            activeCall.conferenceParticipants.ifEmpty {
                if (isConference && !callState.isRemoteMirroredCall) liveParticipants else emptyList()
            }
        }
    }
    val liveCanHold by BridgeInCallService.canHold.collectAsState()
    val isOnHold = callState.isOnHold || activeCall.isOnHold || activeCall.state == CallSyncState.HOLDING
    val effectiveCanHold = isHostDefaultDialer &&
        canHold &&
        if (callState.isRemoteMirroredCall) {
            callState.canHold || activeCall.canHold || isOnHold
        } else {
            BridgeInCallService.activeInstance == null || liveCanHold || callState.canHold || isOnHold
        }
    val effectiveCanSwap = isHostDefaultDialer && callState.canSwap
    val effectiveCanMerge = isHostDefaultDialer && callState.canMerge

    val isSpeakerActive = callState.isSpeakerphoneOn ||
        activeCall.isSpeakerphoneOn ||
        callState.activeAudioRoute == AudioRouteTarget.SPEAKER
    val isBluetoothActive = callState.isBluetoothScoOn ||
        activeCall.isBluetoothScoOn ||
        callState.activeAudioRoute == AudioRouteTarget.BLUETOOTH_HEADSET
    val isMuted = callState.isMuted || activeCall.isMuted
    val isSpam = callState.isSpamWarning || activeCall.isSpam

    val primaryDisplayName = callState.contactSourceName?.takeIf { it.isNotBlank() }
        ?: activeCall.contactName?.takeIf { it.isNotBlank() }
        ?: callState.cnapSourceName?.takeIf { it.isNotBlank() }
        ?: activeCall.cnapName?.takeIf { it.isNotBlank() }
        ?: callState.truecallerSourceName?.takeIf { it.isNotBlank() }
        ?: activeCall.truecallerName?.takeIf { it.isNotBlank() }
        ?: activeCall.phoneNumber

    val cnapBadge = callState.cnapSourceName?.takeIf { it.isNotBlank() }
        ?: activeCall.cnapName?.takeIf { it.isNotBlank() }
    val truecallerBadge = callState.truecallerSourceName?.takeIf { it.isNotBlank() }
        ?: activeCall.truecallerName?.takeIf { it.isNotBlank() }

    val semantic = LocalBridgeSemanticColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(semantic.overlayScrim.copy(alpha = 0.54f))
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .testTag("full_screen_call_overlay"),
        contentAlignment = Alignment.TopCenter
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = semantic.overlaySurface,
            tonalElevation = 12.dp,
            shadowElevation = 16.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 440.dp)
                .padding(top = 12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Top Bar: DND Override Pill + Live Hardware State Pills + Minimize
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Surface(
                            color = semantic.overlayDndBadge,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.testTag("call_overlay_dnd_bypass_badge")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_notifications_active),
                                    contentDescription = "DND Override Active",
                                    tint = semantic.overlayOnSurface,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "DND Bypass",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = semantic.overlayOnSurface,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        if (isSpeakerActive) {
                            HardwareStatusPill(label = "Speaker", activeColor = semantic.overlayHighlight)
                        }
                        if (isBluetoothActive) {
                            HardwareStatusPill(label = "BT Audio", activeColor = semantic.statusBluetooth)
                        }
                        if (isMuted) {
                            HardwareStatusPill(label = "Mic Muted", activeColor = semantic.statusWarning)
                        }
                    }

                    IconButton(
                        onClick = onMinimize,
                        modifier = Modifier.testTag("overlay_minimize_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = "Minimize Call Popup",
                            tint = semantic.overlayOnSurface
                        )
                    }
                }

                // Caller Identity Section (Contact + Indian CNAP + Truecaller Lite + Spam Badge)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                if (isSpam) {
                    Surface(
                        color = semantic.overlaySpamBadge,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.testTag("call_overlay_spam_badge")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Spam Warning",
                                tint = semantic.overlayOnSurface,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = callState.truecallerSpamLabel?.takeIf { it.isNotBlank() } ?: "SPAM WARNING",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = semantic.overlayOnSurface
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .background(semantic.overlaySurfaceHigh, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Person,
                        contentDescription = "Caller Avatar",
                        tint = semantic.overlayAccent,
                        modifier = Modifier.size(40.dp)
                    )
                }

                Text(
                    text = primaryDisplayName,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = semantic.overlayOnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = activeCall.phoneNumber,
                    style = MaterialTheme.typography.titleMedium,
                    color = semantic.overlayOnSurfaceMuted
                )

                // Source Metadata Chips (CNAP + Truecaller Lite)
                if (cnapBadge != null || truecallerBadge != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (cnapBadge != null) {
                            Surface(
                                color = semantic.overlaySurfaceHigh,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = cnapBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.overlayAccent,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                        if (truecallerBadge != null) {
                            Surface(
                                color = semantic.overlaySurfaceHigh,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = truecallerBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.overlayTruecallerTint,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                when {
                    isOnHold -> CallDurationLabel(
                        connectedAtElapsedMs = connectedAtElapsedMs,
                        isActive = false,
                        prefix = "On Hold · ",
                        modifier = Modifier.testTag("overlay_call_timer_text")
                    )
                    activeCall.state == CallSyncState.RINGING -> Text(
                        text = "Incoming Call on SIM Host...",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = semantic.overlayAccent,
                        modifier = Modifier.testTag("overlay_call_timer_text")
                    )
                    activeCall.state == CallSyncState.DIALING -> Text(
                        text = "Dialing on SIM Host...",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = semantic.overlayAccent,
                        modifier = Modifier.testTag("overlay_call_timer_text")
                    )
                    activeCall.state == CallSyncState.ACTIVE -> CallDurationLabel(
                        connectedAtElapsedMs = connectedAtElapsedMs,
                        isActive = true,
                        prefix = "Active · ",
                        modifier = Modifier.testTag("overlay_call_timer_text")
                    )
                    else -> Text(
                        text = activeCall.state.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = semantic.overlayAccent,
                        modifier = Modifier.testTag("overlay_call_timer_text")
                    )
                }
            }

            if (participants.isNotEmpty()) {
                ConferenceParticipantsSection(
                    participants = participants,
                    onSplitParticipant = onSplitParticipant,
                    onRemoveParticipant = onRemoveParticipant,
                    containerColor = semantic.overlaySurfaceHigh,
                    contentColor = semantic.overlayOnSurface,
                    secondaryColor = semantic.overlayOnSurfaceMuted
                )
            }

            // 2x3 Responsive Call Control Grid (Fixes 360dp horizontal chip clipping)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("call_control_grid_2x3"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Row 1: [Speaker] [Bluetooth] [Mute]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CallControlGridButton(
                        label = "Speaker",
                        icon = painterResource(R.drawable.ic_volume_up),
                        selected = isSpeakerActive,
                        onClick = {
                            val target = if (isSpeakerActive) {
                                AudioRouteTarget.EARPIECE
                            } else {
                                AudioRouteTarget.SPEAKER
                            }
                            onSelectAudioRoute(target)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_route_speaker")
                    )

                    CallControlGridButton(
                        label = "Bluetooth",
                        icon = painterResource(R.drawable.ic_bluetooth_audio),
                        selected = isBluetoothActive,
                        onClick = {
                            onSelectAudioRoute(AudioRouteTarget.BLUETOOTH_HEADSET)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_route_bluetooth_headset")
                    )

                    CallControlGridButton(
                        label = if (isMuted) "Muted" else "Mute",
                        icon = if (isMuted) painterResource(R.drawable.ic_mic_off) else painterResource(R.drawable.ic_mic),
                        selected = isMuted,
                        onClick = onToggleMute,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_mute_button")
                    )
                }

                // Row 2: [Hold] [Keypad] [Ear / Host]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val showLockedSnackbar: () -> Unit = {
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar("Enable Bridge as Default Dialer on Host to use Hold & In-Call Keypad")
                        }
                    }

                    CallControlGridButton(
                        label = if (isOnHold) "Resume" else "Hold",
                        icon = painterResource(R.drawable.ic_pause),
                        selected = isOnHold,
                        onClick = if (effectiveCanHold) onToggleHold else { { showLockedSnackbar() } },
                        lockedBadge = !effectiveCanHold,
                        contentAlpha = if (effectiveCanHold) 1f else 0.4f,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_hold_button")
                    )

                    CallControlGridButton(
                        label = "Keypad",
                        icon = painterResource(R.drawable.ic_dialpad),
                        selected = showDtmfPad,
                        onClick = if (isHostDefaultDialer) { { showDtmfPad = !showDtmfPad } } else { { showLockedSnackbar() } },
                        lockedBadge = !isHostDefaultDialer,
                        contentAlpha = if (isHostDefaultDialer) 1f else 0.4f,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_keypad_button")
                    )

                    val relayActive = callState.isRelayActive
                    val relayButtonLabel = when (callState.activeRelayMode) {
                        com.omni.bridge.CallAudioRelayMode.BT_HFP_NATIVE -> "Relay (HFP)"
                        com.omni.bridge.CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY -> "Relay Live"
                        com.omni.bridge.CallAudioRelayMode.PRIVILEGED_CAPTURE_RELAY -> "Relay HD"
                        com.omni.bridge.CallAudioRelayMode.OFF -> "This Device"
                    }
                    CallControlGridButton(
                        label = relayButtonLabel,
                        icon = painterResource(R.drawable.ic_phone_in_talk),
                        selected = relayActive,
                        onClick = {
                            onSelectAudioRoute(
                                if (relayActive) AudioRouteTarget.EARPIECE
                                else AudioRouteTarget.BRIDGE_AUDIO_RELAY
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("overlay_route_this_device_relay")
                    )
                }

                // Multi-call / Conference Row: [Swap] [Merge] gated on host capabilities
                if (effectiveCanSwap || effectiveCanMerge || isConference) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CallControlGridButton(
                            label = "Swap",
                            icon = painterResource(R.drawable.ic_swap_calls),
                            selected = false,
                            onClick = if (effectiveCanSwap) onSwapCalls else { {} },
                            lockedBadge = !effectiveCanSwap,
                            contentAlpha = if (effectiveCanSwap) 1f else 0.4f,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overlay_swap_button")
                        )

                        CallControlGridButton(
                            label = if (isConference) "In Conference" else "Merge",
                            icon = painterResource(R.drawable.ic_call_merge),
                            selected = isConference,
                            onClick = if (effectiveCanMerge) onMergeConference else { {} },
                            lockedBadge = !effectiveCanMerge && !isConference,
                            contentAlpha = if (effectiveCanMerge || isConference) 1f else 0.4f,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overlay_merge_button")
                        )
                    }
                }

                // Expandable Inline DTMF Keypad
                AnimatedVisibility(visible = showDtmfPad) {
                    Surface(
                        color = semantic.overlaySurfaceHigh,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("overlay_dtmf_grid")
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (dtmfSequence.isNotEmpty()) {
                                Text(
                                    text = dtmfSequence,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = semantic.overlayOnSurface,
                                    modifier = Modifier.padding(bottom = 4.dp)
                                )
                            }
                            val dtmfRows = listOf(
                                listOf('1', '2', '3'),
                                listOf('4', '5', '6'),
                                listOf('7', '8', '9'),
                                listOf('*', '0', '#')
                            )
                            dtmfRows.forEach { row ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly
                                ) {
                                    row.forEach { digit ->
                                        TextButton(
                                            onClick = {
                                                dtmfSequence += digit
                                                onSendDtmf(digit)
                                            },
                                            modifier = Modifier
                                                .size(width = 72.dp, height = 42.dp)
                                                .testTag("dtmf_key_$digit")
                                        ) {
                                            Text(
                                                text = digit.toString(),
                                                style = MaterialTheme.typography.titleLarge,
                                                fontWeight = FontWeight.Bold,
                                                color = semantic.overlayOnSurface
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Bottom Tactile Green Answer & Red Hang Up Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (activeCall.state == CallSyncState.RINGING) {
                    Button(
                        onClick = onAnswer,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = semantic.callAnswerContainer,
                            contentColor = semantic.onCallAction
                        ),
                        shape = RoundedCornerShape(28.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(58.dp)
                            .testTag("overlay_answer_button")
                    ) {
                        Icon(Icons.Default.Call, contentDescription = "Answer")
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Answer",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Button(
                    onClick = onRejectOrHangup,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = semantic.callDeclineContainer,
                        contentColor = semantic.onCallAction
                    ),
                    shape = RoundedCornerShape(28.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(58.dp)
                        .testTag("overlay_reject_button")
                ) {
                    Icon(painterResource(R.drawable.ic_call_end), contentDescription = "Hang Up")
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (activeCall.state == CallSyncState.RINGING) "Decline" else "Hang Up",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 74.dp)
        )
    }
}

@Composable
private fun CallDurationLabel(
    connectedAtElapsedMs: Long,
    isActive: Boolean,
    prefix: String,
    modifier: Modifier = Modifier
) {
    var elapsedSec by remember(connectedAtElapsedMs) {
        mutableLongStateOf(((SystemClock.elapsedRealtime() - connectedAtElapsedMs) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(connectedAtElapsedMs, isActive) {
        elapsedSec = ((SystemClock.elapsedRealtime() - connectedAtElapsedMs) / 1000L).coerceAtLeast(0L)
        if (isActive) {
            while (true) {
                delay(1000L)
                elapsedSec = ((SystemClock.elapsedRealtime() - connectedAtElapsedMs) / 1000L).coerceAtLeast(0L)
            }
        }
    }
    val semantic = LocalBridgeSemanticColors.current
    Text(
        text = "$prefix${formatCallTimer(elapsedSec)}",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = semantic.overlayAccent,
        modifier = modifier
    )
}

@Composable
private fun HardwareStatusPill(
    label: String,
    activeColor: Color
) {
    val semantic = LocalBridgeSemanticColors.current
    Surface(
        color = activeColor,
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = semantic.overlayOnSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun CallControlGridButton(
    label: String,
    icon: Painter,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    lockedBadge: Boolean = false,
    contentAlpha: Float = 1f
) {
    val semantic = LocalBridgeSemanticColors.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) semantic.overlayHighlight else semantic.overlaySurfaceHigh,
        contentColor = semantic.overlayOnSurface.copy(alpha = contentAlpha),
        modifier = modifier.height(66.dp)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    painter = icon,
                    contentDescription = label,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (lockedBadge) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Locked",
                    tint = semantic.overlayOnSurfaceMuted.copy(alpha = 0.85f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 6.dp)
                        .size(13.dp)
                )
            }
        }
    }
}
