package com.omni.bridge.ui

import androidx.compose.ui.graphics.vector.rememberVectorPainter
import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.AudioRouteTarget
import com.omni.bridge.CallBridgeState
import com.omni.bridge.CallSyncState
import com.omni.bridge.ConferenceParticipant
import com.omni.bridge.SmsThreadSummary
import com.omni.bridge.service.BridgeInCallService
import kotlinx.coroutines.delay
import java.util.Locale

private val DtmfGridRows = listOf(
    listOf('1' to "", '2' to "ABC", '3' to "DEF"),
    listOf('4' to "GHI", '5' to "JKL", '6' to "MNO"),
    listOf('7' to "PQRS", '8' to "TUV", '9' to "WXYZ"),
    listOf('*' to "", '0' to "+", '#' to "")
)

/**
 * Floating Top Call Popup Banner with Answer, Decline/Hangup, Hold, Swap, Conference Merge,
 * Mute, Speaker, live MM:SS duration timer, and an expandable In-Call Keypad & Controls Sheet.
 * Used as the primary compact call popup on secondary devices (never full-screen) and as the
 * minimized floating call bar on Host devices.
 */
@Composable
fun FloatingCallBannerAndSheet(
    callState: CallBridgeState,
    onAnswer: () -> Unit,
    onRejectOrHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleHold: () -> Unit,
    onSwapCalls: () -> Unit = {},
    onMergeConference: () -> Unit = {},
    onAddCall: ((String) -> Unit)? = null,
    onSelectAudioRoute: (AudioRouteTarget) -> Unit,
    onSendDtmf: (Char) -> Unit,
    onOpenFullOverlay: (() -> Unit)? = null,
    canHold: Boolean = callState.isHostDefaultDialer,
    conferenceParticipants: List<ConferenceParticipant> = emptyList(),
    onSplitParticipant: (String) -> Unit = { BridgeInCallService.separateFromConference(it) },
    onRemoveParticipant: (String) -> Unit = { BridgeInCallService.disconnectConferenceParticipant(it) },
    modifier: Modifier = Modifier
) {
    val activeCall = callState.activeCall ?: return
    if (activeCall.state == CallSyncState.IDLE || activeCall.state == CallSyncState.DISCONNECTED) return

    var isKeypadSheetExpanded by rememberSaveable { mutableStateOf(false) }
    var showAddCallInput by rememberSaveable { mutableStateOf(false) }
    var addCallNumberInput by rememberSaveable { mutableStateOf("") }
    var dtmfSequence by rememberSaveable(activeCall.phoneNumber, activeCall.timestampMs) { mutableStateOf("") }

    val baseDurationSec = maxOf(callState.callDurationSec, activeCall.callDurationSec)
    val connectedAtElapsedMs = remember(activeCall.callId, activeCall.state, baseDurationSec, activeCall.timestampMs) {
        when {
            baseDurationSec > 0 -> SystemClock.elapsedRealtime() - baseDurationSec * 1000L
            activeCall.timestampMs > 0L ->
                SystemClock.elapsedRealtime() - (System.currentTimeMillis() - activeCall.timestampMs).coerceAtLeast(0L)
            else -> SystemClock.elapsedRealtime()
        }
    }
    val isHeld = callState.isOnHold || activeCall.isOnHold || activeCall.state == CallSyncState.HOLDING
    val isConference = callState.isConference || activeCall.isConference
    val confPrefix = if (isConference) "Conference · " else ""
    val liveParticipants by BridgeInCallService.conferenceParticipants.collectAsState()
    val participants = conferenceParticipants.ifEmpty {
        callState.conferenceParticipants.ifEmpty {
            activeCall.conferenceParticipants.ifEmpty {
                if (isConference && !callState.isRemoteMirroredCall) liveParticipants else emptyList()
            }
        }
    }
    val liveCanHold by BridgeInCallService.canHold.collectAsState()
    val effectiveCanHold = callState.isHostDefaultDialer &&
        canHold &&
        if (callState.isRemoteMirroredCall) {
            callState.canHold || activeCall.canHold || isHeld
        } else {
            BridgeInCallService.activeInstance == null || liveCanHold || callState.canHold || isHeld
        }
    val effectiveCanSwap = callState.isHostDefaultDialer && callState.canSwap
    val effectiveCanMerge = callState.isHostDefaultDialer && callState.canMerge

    val displayName = activeCall.contactName?.takeIf { it.isNotBlank() }
        ?: activeCall.truecallerName?.takeIf { it.isNotBlank() }
        ?: activeCall.cnapName?.takeIf { it.isNotBlank() }
        ?: activeCall.phoneNumber.ifBlank { "Unknown Caller" }
    val secondaryNumber = activeCall.phoneNumber.takeIf {
        it.isNotBlank() && it != displayName
    }
    val heldPeerLabel = callState.secondaryCallName?.takeIf { it.isNotBlank() }
        ?: callState.secondaryCallNumber?.takeIf { it.isNotBlank() }
        ?: activeCall.secondaryCallName?.takeIf { it.isNotBlank() }
        ?: activeCall.secondaryCallNumber?.takeIf { it.isNotBlank() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 760.dp)
                .testTag("floating_top_call_banner"),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            color = if (activeCall.state == CallSyncState.RINGING) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Top Row: Caller Info + SIM badge + Live Timer + Action Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val semantic = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
                        Surface(
                            shape = CircleShape,
                            color = if (activeCall.state == CallSyncState.RINGING) {
                                semantic.callAnswerContainer
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Call,
                                    contentDescription = null,
                                    tint = semantic.onCallAction,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (callState.selectedSimSlotIndex >= 0 || activeCall.simSlotIndex >= 0) {
                                    val simIdx = if (activeCall.simSlotIndex >= 0) activeCall.simSlotIndex else callState.selectedSimSlotIndex
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_sim_card),
                                                contentDescription = null,
                                                modifier = Modifier.size(11.dp),
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                            Text(
                                                text = "SIM ${simIdx + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                when {
                                    isHeld -> CallDurationLabel(
                                        connectedAtElapsedMs = connectedAtElapsedMs,
                                        isActive = false,
                                        prefix = "${confPrefix}On Hold · ",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    activeCall.state == CallSyncState.RINGING -> Text(
                                        text = "Incoming Call",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    activeCall.state == CallSyncState.DIALING -> Text(
                                        text = "Dialing...",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    activeCall.state == CallSyncState.ACTIVE -> CallDurationLabel(
                                        connectedAtElapsedMs = connectedAtElapsedMs,
                                        isActive = true,
                                        prefix = confPrefix,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    else -> Text(
                                        text = activeCall.state.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                if (secondaryNumber != null) {
                                    Text(
                                        text = "• $secondaryNumber",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (!heldPeerLabel.isNullOrBlank()) {
                                Text(
                                    text = "On Hold: $heldPeerLabel",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // Action Buttons: Answer (when ringing), Hold, Mute, Speaker, Keypad toggle, Decline/End
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (activeCall.state == CallSyncState.RINGING) {
                            val semanticActions = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
                            Button(
                                onClick = onAnswer,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semanticActions.callAnswerContainer,
                                    contentColor = semanticActions.onCallAction
                                ),
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier.testTag("floating_call_answer_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Call,
                                    contentDescription = "Answer Call",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Answer", maxLines = 1, softWrap = false, fontWeight = FontWeight.Bold)
                            }
                        } else {
                            // Hold / Resume toggle button directly on banner
                            FilledIconButton(
                                onClick = onToggleHold,
                                enabled = effectiveCanHold,
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = if (isHeld) {
                                        MaterialTheme.colorScheme.tertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    }
                                ),
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("floating_call_hold_button")
                            ) {
                                Icon(
                                    painter = if (isHeld) rememberVectorPainter(Icons.Default.PlayArrow) else painterResource(R.drawable.ic_pause),
                                    contentDescription = if (isHeld) "Resume Call" else "Hold Call",
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            // Mute toggle
                            FilledIconButton(
                                onClick = onToggleMute,
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = if (callState.isMuted) {
                                        MaterialTheme.colorScheme.errorContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    }
                                ),
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("floating_call_mute_button")
                            ) {
                                Icon(
                                    painter = if (callState.isMuted) painterResource(R.drawable.ic_mic_off) else painterResource(R.drawable.ic_mic),
                                    contentDescription = if (callState.isMuted) "Unmute" else "Mute",
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            // Speaker toggle
                            val isSpeakerOn = callState.isSpeakerphoneOn || callState.activeAudioRoute == AudioRouteTarget.SPEAKER
                            FilledIconButton(
                                onClick = {
                                    val nextRoute = if (isSpeakerOn) {
                                        AudioRouteTarget.EARPIECE
                                    } else {
                                        AudioRouteTarget.SPEAKER
                                    }
                                    onSelectAudioRoute(nextRoute)
                                },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = if (isSpeakerOn) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    contentColor = if (isSpeakerOn) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    }
                                ),
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("floating_call_speaker_button")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_volume_up),
                                    contentDescription = "Speaker",
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            // Expand In-Call Keypad & Controls Sheet button
                            FilledTonalButton(
                                onClick = { isKeypadSheetExpanded = !isKeypadSheetExpanded },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("floating_call_expand_keypad_button")
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_dialpad),
                                    contentDescription = "In-Call Keypad & Controls",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    painter = if (isKeypadSheetExpanded) painterResource(R.drawable.ic_expand_less) else painterResource(R.drawable.ic_expand_more),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        // Decline / Hang Up button
                        val semanticEnd = com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current
                        Button(
                            onClick = onRejectOrHangup,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = semanticEnd.callDeclineContainer,
                                contentColor = semanticEnd.onCallAction
                            ),
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("floating_call_hangup_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_call_end),
                                contentDescription = if (activeCall.state == CallSyncState.RINGING) "Decline Call" else "End Call",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (activeCall.state == CallSyncState.RINGING) "Decline" else "End",
                                maxLines = 1,
                                softWrap = false,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Expandable Full In-Call Keypad, Hold/Swap/Conference & Audio Route Controls Sheet
                AnimatedVisibility(
                    visible = isKeypadSheetExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .testTag("floating_in_call_keypad_sheet"),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        HorizontalDivider()

                        // Call Hold, Swap (Switch), Conference (Merge) & Audio Route Quick Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilterChip(
                                selected = isHeld,
                                enabled = effectiveCanHold,
                                onClick = onToggleHold,
                                label = {
                                    Text(
                                        text = if (isHeld) "Resume" else "Hold",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = if (isHeld) rememberVectorPainter(Icons.Default.PlayArrow) else painterResource(R.drawable.ic_pause),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.testTag("in_call_hold_chip")
                            )

                            FilterChip(
                                selected = false,
                                enabled = effectiveCanSwap,
                                onClick = onSwapCalls,
                                label = { Text("Swap Call", maxLines = 1, softWrap = false) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_swap_calls),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.testTag("in_call_swap_chip")
                            )

                            if (onAddCall != null) {
                                FilterChip(
                                    selected = showAddCallInput,
                                    onClick = { showAddCallInput = !showAddCallInput },
                                    label = { Text("+ Add Call", maxLines = 1, softWrap = false) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Call,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    modifier = Modifier.testTag("in_call_add_call_chip")
                                )
                            }

                            FilterChip(
                                selected = isConference,
                                enabled = isConference || effectiveCanMerge,
                                onClick = onMergeConference,
                                label = {
                                    Text(
                                        text = if (isConference) "In Conference" else "Conference Merge",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_call_merge),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.testTag("in_call_merge_chip")
                            )

                            FilterChip(
                                selected = callState.activeAudioRoute == AudioRouteTarget.EARPIECE && !callState.isSpeakerphoneOn && !callState.isBluetoothScoOn,
                                onClick = { onSelectAudioRoute(AudioRouteTarget.EARPIECE) },
                                label = { Text("Earpiece", maxLines = 1, softWrap = false) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_hearing),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )

                            FilterChip(
                                selected = callState.isSpeakerphoneOn || callState.activeAudioRoute == AudioRouteTarget.SPEAKER,
                                onClick = { onSelectAudioRoute(AudioRouteTarget.SPEAKER) },
                                label = { Text("Speaker", maxLines = 1, softWrap = false) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_volume_up),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )

                            FilterChip(
                                selected = callState.isBluetoothScoOn || callState.activeAudioRoute == AudioRouteTarget.BLUETOOTH_HEADSET,
                                onClick = { onSelectAudioRoute(AudioRouteTarget.BLUETOOTH_HEADSET) },
                                label = { Text("Bluetooth", maxLines = 1, softWrap = false) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_bluetooth_audio),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )

                            val relayActive = callState.isRelayActive
                            val relayChipLabel = when (callState.activeRelayMode) {
                                com.omni.bridge.CallAudioRelayMode.BT_HFP_NATIVE -> "This Device · BT HFP"
                                com.omni.bridge.CallAudioRelayMode.DUPLEX_ACOUSTIC_RELAY -> "This Device · Relay"
                                com.omni.bridge.CallAudioRelayMode.PRIVILEGED_CAPTURE_RELAY -> "This Device · Direct"
                                com.omni.bridge.CallAudioRelayMode.OFF -> "This Device"
                            }
                            FilterChip(
                                selected = relayActive,
                                onClick = {
                                    onSelectAudioRoute(
                                        if (relayActive) AudioRouteTarget.EARPIECE
                                        else AudioRouteTarget.BRIDGE_AUDIO_RELAY
                                    )
                                },
                                label = { Text(relayChipLabel, maxLines = 1, softWrap = false) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_phone_in_talk),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                modifier = Modifier.testTag("in_call_this_device_relay_chip")
                            )
                        }

                        if (participants.isNotEmpty()) {
                            ConferenceParticipantsSection(
                                participants = participants,
                                onSplitParticipant = onSplitParticipant,
                                onRemoveParticipant = onRemoveParticipant
                            )
                        }

                        if (showAddCallInput && onAddCall != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = addCallNumberInput,
                                    onValueChange = { addCallNumberInput = it },
                                    placeholder = { Text("2nd participant number", maxLines = 1) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("in_call_add_call_input")
                                )
                                Button(
                                    onClick = {
                                        val target = addCallNumberInput.trim()
                                        if (target.isNotEmpty()) {
                                            onAddCall(target)
                                            addCallNumberInput = ""
                                            showAddCallInput = false
                                        }
                                    },
                                    enabled = addCallNumberInput.isNotBlank(),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.testTag("in_call_add_call_dial_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Call,
                                        contentDescription = "Dial 2nd Call",
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Dial 2nd", maxLines = 1, softWrap = false)
                                }
                            }
                        }

                        if (dtmfSequence.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "DTMF: $dtmfSequence",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    FilledTonalButton(
                                        onClick = { dtmfSequence = "" },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                        modifier = Modifier.height(28.dp)
                                    ) {
                                        Text("Clear", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }

                        // 4x3 DTMF Keypad Grid
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DtmfGridRows.forEach { rowKeys ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    rowKeys.forEach { (digit, letters) ->
                                        FilledTonalButton(
                                            onClick = {
                                                dtmfSequence += digit
                                                onSendDtmf(digit)
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("in_call_dtmf_key_$digit")
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = digit.toString(),
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                                if (letters.isNotEmpty()) {
                                                    Text(
                                                        text = letters,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f),
                                                        maxLines = 1,
                                                        softWrap = false
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact floating top popup banner for incoming mirrored SMS messages on secondary devices.
 * Never opens full-screen; provides instant inline Quick Reply and Dismiss controls.
 */
@Composable
fun FloatingIncomingSmsPopupBanner(
    thread: SmsThreadSummary,
    onQuickReply: (recipientAddress: String, messageBody: String, threadId: Long) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var replyDraft by rememberSaveable(thread.threadId, thread.lastTimestampMs) { mutableStateOf("") }
    var showReplyField by rememberSaveable(thread.threadId, thread.lastTimestampMs) { mutableStateOf(false) }

    val senderTitle = thread.contactName?.takeIf { it.isNotBlank() } ?: thread.address.ifBlank { "New SMS" }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 760.dp)
                .testTag("floating_incoming_sms_popup_banner"),
            shape = RoundedCornerShape(22.dp),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sms),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "SMS · $senderTitle",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = thread.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { showReplyField = !showReplyField },
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("floating_sms_popup_reply_toggle")
                        ) {
                            Text("Reply", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(32.dp)
                                .testTag("floating_sms_popup_dismiss_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss SMS Popup",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = showReplyField) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = replyDraft,
                            onValueChange = { replyDraft = it },
                            placeholder = { Text("Reply to $senderTitle...") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("floating_sms_popup_reply_input")
                        )
                        FilledIconButton(
                            onClick = {
                                val clean = replyDraft.trim()
                                if (clean.isNotEmpty()) {
                                    onQuickReply(thread.address, clean, thread.threadId)
                                    replyDraft = ""
                                    showReplyField = false
                                    onDismiss()
                                }
                            },
                            enabled = replyDraft.isNotBlank(),
                            modifier = Modifier.testTag("floating_sms_popup_send_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send SMS Reply"
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallDurationLabel(
    connectedAtElapsedMs: Long,
    isActive: Boolean,
    prefix: String = "",
    style: TextStyle = MaterialTheme.typography.labelMedium,
    fontFamily: FontFamily? = FontFamily.Monospace,
    fontWeight: FontWeight = FontWeight.SemiBold,
    color: Color = MaterialTheme.colorScheme.primary,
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
    Text(
        text = "$prefix${formatCallTimer(elapsedSec)}",
        style = style,
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
    )
}

@Composable
internal fun ConferenceParticipantsSection(
    participants: List<ConferenceParticipant>,
    onSplitParticipant: (String) -> Unit,
    onRemoveParticipant: (String) -> Unit,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    secondaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        modifier = modifier
            .fillMaxWidth()
            .testTag("conference_participants_section")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Conference Participants (${participants.size})",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = contentColor
            )
            participants.forEach { participant ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("conference_participant_${participant.callId}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        val participantLabel = participant.displayName?.takeIf { it.isNotBlank() }
                            ?: participant.phoneNumber.ifBlank { "Participant" }
                        Text(
                            text = participantLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitle = buildString {
                            if (participant.phoneNumber.isNotBlank() && participant.phoneNumber != participantLabel) {
                                append(participant.phoneNumber)
                            }
                            if (participant.state == CallSyncState.HOLDING) {
                                if (isNotEmpty()) append(" · ")
                                append("On Hold")
                            }
                        }
                        if (subtitle.isNotEmpty()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = secondaryColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { onSplitParticipant(participant.callId) },
                            enabled = participant.canSeparate,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .testTag("conference_split_${participant.callId}")
                        ) {
                            Text("Split", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = { onRemoveParticipant(participant.callId) },
                            enabled = participant.canDisconnect,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier
                                .height(30.dp)
                                .testTag("conference_remove_${participant.callId}")
                        ) {
                            Text(
                                text = "Remove",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (participant.canDisconnect) {
                                    com.omni.bridge.ui.theme.LocalBridgeSemanticColors.current.statusError
                                } else {
                                    secondaryColor
                                },
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun formatCallTimer(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600L
    val mins = (totalSeconds % 3600L) / 60L
    val secs = totalSeconds % 60L
    return if (hrs > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}
