package com.omni.bridge.ui.comms

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omni.bridge.SyncedContactEntry
import com.omni.bridge.ui.theme.LocalBridgeSemanticColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NativeDialpadModalBottomSheet(
    dialInput: String,
    contacts: List<SyncedContactEntry>,
    peerName: String,
    onDialInputChange: (String) -> Unit,
    onCallPressed: () -> Unit,
    onDismissRequest: () -> Unit,
    isInCallDtmfMode: Boolean = false,
    onSendDtmf: ((Char) -> Unit)? = null,
    simSlotLabels: List<String> = emptyList(),
    selectedSimSlotIndex: Int = -1,
    onSelectSimSlotIndex: (Int) -> Unit = {},
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (simSlotLabels.size >= 2) {
                DialpadSimSelectorRow(
                    simSlotLabels = simSlotLabels,
                    selectedSimSlotIndex = selectedSimSlotIndex,
                    onSelectSimSlotIndex = onSelectSimSlotIndex,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }
            NativeT9DialpadView(
                dialInput = dialInput,
                contacts = contacts,
                peerName = peerName,
                onDialInputChange = onDialInputChange,
                onCallPressed = onCallPressed,
                isInCallDtmfMode = isInCallDtmfMode,
                onSendDtmf = onSendDtmf,
                simSlotLabels = simSlotLabels,
                selectedSimSlotIndex = selectedSimSlotIndex,
                onSelectSimSlotIndex = onSelectSimSlotIndex,
                showSimSelector = false
            )
        }
    }
}

@Composable
private fun DialpadSimSelectorRow(
    simSlotLabels: List<String>,
    selectedSimSlotIndex: Int,
    onSelectSimSlotIndex: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("dialpad_sim_selector_row"),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = selectedSimSlotIndex == -1,
            onClick = { onSelectSimSlotIndex(-1) },
            label = { Text("Auto SIM", maxLines = 1, softWrap = false) }
        )
        simSlotLabels.take(2).forEachIndexed { idx, label ->
            FilterChip(
                selected = selectedSimSlotIndex == idx,
                onClick = { onSelectSimSlotIndex(idx) },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_sim_card),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                },
                label = {
                    Text(
                        text = label.ifBlank { "SIM ${idx + 1}" },
                        maxLines = 1,
                        softWrap = false
                    )
                },
                modifier = Modifier.testTag("dialpad_sim_chip_$idx")
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NativeT9DialpadView(
    dialInput: String,
    contacts: List<SyncedContactEntry>,
    peerName: String,
    onDialInputChange: (String) -> Unit,
    onCallPressed: () -> Unit,
    isInCallDtmfMode: Boolean = false,
    onSendDtmf: ((Char) -> Unit)? = null,
    simSlotLabels: List<String> = emptyList(),
    selectedSimSlotIndex: Int = -1,
    onSelectSimSlotIndex: (Int) -> Unit = {},
    showSimSelector: Boolean = true,
    modifier: Modifier = Modifier
) {
    val matchedContact = remember(dialInput, contacts) {
        if (dialInput.length < 3) null
        else contacts.firstOrNull { c ->
            c.phoneNumber.replace(" ", "").contains(dialInput)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .testTag("t9_dialpad_sheet"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Optional SIM Slot Selector Row
        if (showSimSelector && simSlotLabels.size >= 2) {
            DialpadSimSelectorRow(
                simSlotLabels = simSlotLabels,
                selectedSimSlotIndex = selectedSimSlotIndex,
                onSelectSimSlotIndex = onSelectSimSlotIndex
            )
        }

        // Auto-scaling dialed number display + Backspace button (tap deletes 1 char, long-press clears all)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.size(44.dp))
            Text(
                text = if (dialInput.isEmpty()) {
                    if (isInCallDtmfMode) "In-Call DTMF Keypad" else "Enter number"
                } else {
                    dialInput
                },
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontSize = when {
                        dialInput.length > 13 -> 22.sp
                        dialInput.length > 10 -> 26.sp
                        else -> 28.sp
                    },
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                ),
                color = if (dialInput.isEmpty()) {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .testTag("dial_number_input")
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color.Transparent,
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .combinedClickable(
                        onClick = {
                            if (dialInput.isNotEmpty()) {
                                onDialInputChange(dialInput.dropLast(1))
                            }
                        },
                        onLongClick = {
                            if (dialInput.isNotEmpty()) {
                                onDialInputChange("")
                            }
                        }
                    )
                    .testTag("dialpad_backspace_button")
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_backspace),
                        contentDescription = "Backspace (Long-press to clear)"
                    )
                }
            }
        }

        // Live Contact Match Suggestion Pill
        if (matchedContact != null) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.clickable {
                    onDialInputChange(matchedContact.phoneNumber)
                }
            ) {
                Text(
                    text = "${matchedContact.displayName} · ${matchedContact.phoneNumber}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        // 3x4 T9 Keypad (long-press '0' inserts '+')
        val keypadRows = listOf(
            listOf(
                Triple("1", "OO", "1"),
                Triple("2", "ABC", "2"),
                Triple("3", "DEF", "3")
            ),
            listOf(
                Triple("4", "GHI", "4"),
                Triple("5", "JKL", "5"),
                Triple("6", "MNO", "6")
            ),
            listOf(
                Triple("7", "PQRS", "7"),
                Triple("8", "TUV", "8"),
                Triple("9", "WXYZ", "9")
            ),
            listOf(
                Triple("*", "", "*"),
                Triple("0", "+", "0"),
                Triple("#", "", "#")
            )
        )

        keypadRows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 340.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                row.forEach { (digit, letters, tagSuffix) ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .combinedClickable(
                                onClick = {
                                    onDialInputChange(dialInput + digit)
                                    if (isInCallDtmfMode) {
                                        digit.firstOrNull()?.let { ch -> onSendDtmf?.invoke(ch) }
                                    }
                                },
                                onLongClick = {
                                    if (digit == "0") {
                                        onDialInputChange(dialInput + "+")
                                    } else {
                                        onDialInputChange(dialInput + digit)
                                    }
                                }
                            )
                            .testTag("dial_key_$tagSuffix")
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = digit,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (letters.isNotEmpty()) {
                                Text(
                                    text = letters,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        val semanticColors = LocalBridgeSemanticColors.current
        // Call via [Peer Name] Button
        Button(
            onClick = onCallPressed,
            colors = ButtonDefaults.buttonColors(
                containerColor = semanticColors.statusOnline,
                contentColor = MaterialTheme.colorScheme.surface
            ),
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 340.dp)
                .height(52.dp)
                .testTag("dial_call_button")
        ) {
            Icon(
                imageVector = Icons.Default.Call,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Call via $peerName",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

