package com.omni.bridge.ui.comms

import com.omni.bridge.R
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.CallLogEntryType
import com.omni.bridge.CallLogRecord
import com.omni.bridge.ControlPacket
import com.omni.bridge.SyncedContactEntry
import com.omni.bridge.ui.MinimalContactEditorDialog
import com.omni.bridge.ui.components.CompactSearchBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentsListView(
    callLogs: List<CallLogRecord>,
    hasMore: Boolean,
    expandedCallLogId: Long?,
    isReadOnlyOffline: Boolean = false,
    onToggleExpand: (Long) -> Unit,
    onCallNumber: (String) -> Unit,
    onMessageNumber: (String, String?) -> Unit,
    onCopyNumber: (String) -> Unit,
    onDeleteCallLog: (Long) -> Unit = {},
    onSyncCallHistory: () -> Unit,
    onLoadOlder: () -> Unit
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var infoSheetCallLog by remember { mutableStateOf<CallLogRecord?>(null) }

    val filteredCallLogs = remember(callLogs, searchQuery) {
        val clean = searchQuery.trim()
        if (clean.isEmpty()) callLogs
        else callLogs.filter { log ->
            (log.cachedName?.contains(clean, ignoreCase = true) == true) ||
                log.number.contains(clean, ignoreCase = true)
        }
    }

    val listState = rememberLazyListState()
    var lastTriggeredSize by remember { mutableIntStateOf(-1) }
    LaunchedEffect(hasMore, callLogs.size) {
        snapshotFlow {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            hasMore && total > 0 && lastVisible >= total - 5
        }.collect { nearBottom ->
            if (nearBottom && lastTriggeredSize != callLogs.size) {
                lastTriggeredSize = callLogs.size
                onLoadOlder()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        CompactSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            placeholder = "Search call history...",
            testTag = "recents_search_input",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
        )

        if (callLogs.isEmpty()) {
            EmptyCommsPlaceholder(
                title = "No Recent Calls",
                subtitle = "",
                actionLabel = if (isReadOnlyOffline) "" else "Sync Call Log",
                actionTag = "sync_call_log_button",
                onAction = onSyncCallHistory
            )
            return@Column
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("recents_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filteredCallLogs, key = { it.id }) { log ->
                val isMissed = log.callType == CallLogEntryType.MISSED || log.callType == CallLogEntryType.REJECTED
                val isExpanded = expandedCallLogId == log.id
                val displayName = log.cachedName?.takeIf { it.isNotBlank() } ?: log.number
                val initial = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "#"

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleExpand(log.id) }
                        .testTag("call_log_${log.id}"),
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (isMissed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(42.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = initial,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isMissed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = displayName,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isMissed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        val phoneAccountId = log.phoneAccountId
                                        val simBadge = when {
                                            log.simSlotIndex >= 0 -> "SIM ${log.simSlotIndex + 1}"
                                            !phoneAccountId.isNullOrBlank() && phoneAccountId.length <= 8 -> phoneAccountId
                                            else -> null
                                        }
                                        if (simBadge != null) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.secondaryContainer
                                            ) {
                                                Text(
                                                    text = simBadge,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            painter = when (log.callType) {
                                                CallLogEntryType.INCOMING -> painterResource(R.drawable.ic_call_received)
                                                CallLogEntryType.OUTGOING -> painterResource(R.drawable.ic_call_made)
                                                CallLogEntryType.MISSED, CallLogEntryType.REJECTED -> painterResource(R.drawable.ic_call_missed)
                                                CallLogEntryType.OTHER -> rememberVectorPainter(Icons.Default.Call)
                                            },
                                            contentDescription = log.callType.name,
                                            tint = if (isMissed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        val durationLabel = formatCallDurationLabel(log.durationSec, log.callType)
                                        Text(
                                            text = "${log.number} · ${formatShortTimestamp(log.timestampMs)} · $durationLabel",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                IconButton(
                                    onClick = { infoSheetCallLog = log },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("call_info_button_${log.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = "Call Info for $displayName",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!isReadOnlyOffline) {
                                    IconButton(
                                        onClick = { onCallNumber(log.number) },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("call_recent_${log.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Call,
                                            contentDescription = "Call $displayName",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }

                        AnimatedVisibility(visible = isExpanded) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (!isReadOnlyOffline) {
                                    FilledTonalButton(
                                        onClick = { onCallNumber(log.number) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Call, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Call", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                    FilledTonalButton(
                                        onClick = { onMessageNumber(log.number, log.cachedName) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(painterResource(R.drawable.ic_message), contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("SMS", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                FilledTonalButton(
                                    onClick = { onCopyNumber(log.number) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Copy", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                if (!isReadOnlyOffline) {
                                    FilledTonalButton(
                                        onClick = { onDeleteCallLog(log.id) },
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                                        ),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("delete_call_log_${log.id}")
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Delete", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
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
                            .testTag("load_older_recents_button")
                    ) {
                        Text("Load Older Call History", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    val activeInfoLog = infoSheetCallLog
    if (activeInfoLog != null) {
        CallInfoBottomSheet(
            log = activeInfoLog,
            isReadOnlyOffline = isReadOnlyOffline,
            onDismiss = { infoSheetCallLog = null },
            onCall = {
                val num = activeInfoLog.number
                infoSheetCallLog = null
                onCallNumber(num)
            },
            onSendSms = {
                val num = activeInfoLog.number
                val name = activeInfoLog.cachedName
                infoSheetCallLog = null
                onMessageNumber(num, name)
            },
            onCopyNumber = {
                onCopyNumber(activeInfoLog.number)
                infoSheetCallLog = null
            },
            onDeleteLog = {
                val id = activeInfoLog.id
                infoSheetCallLog = null
                onDeleteCallLog(id)
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CallInfoBottomSheet(
    log: CallLogRecord,
    isReadOnlyOffline: Boolean = false,
    onDismiss: () -> Unit,
    onCall: () -> Unit,
    onSendSms: () -> Unit,
    onCopyNumber: () -> Unit,
    onDeleteLog: () -> Unit
) {
    val displayName = log.cachedName?.takeIf { it.isNotBlank() } ?: "Unknown Contact"
    val fullTimestamp = remember(log.timestampMs) {
        if (log.timestampMs <= 0L) "Unknown Time"
        else runCatching {
            SimpleDateFormat("EEE, dd MMM yyyy · hh:mm:ss a", Locale.getDefault()).format(Date(log.timestampMs))
        }.getOrDefault("")
    }
    val callTypeLabel = when (log.callType) {
        CallLogEntryType.INCOMING -> "Incoming Call"
        CallLogEntryType.OUTGOING -> "Outgoing Call"
        CallLogEntryType.MISSED -> "Missed Call"
        CallLogEntryType.REJECTED -> "Declined Call"
        CallLogEntryType.OTHER -> "Voice Call"
    }
    val simLabel = when {
        log.simSlotIndex >= 0 -> "SIM ${log.simSlotIndex + 1}"
        else -> log.phoneAccountId?.takeIf { it.isNotBlank() } ?: "Default SIM"
    }
    val durationLabel = formatCallDurationLabel(log.durationSec, log.callType)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("call_info_bottom_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Call Details",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = log.number,
                        style = MaterialTheme.typography.bodyLarge,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Direction", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(callTypeLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Duration", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(durationLabel, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("SIM Line", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(simLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Date & Time", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(fullTimestamp, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                    }
                }
            }

            if (!isReadOnlyOffline) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onCall,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("call_info_action_call")
                    ) {
                        Icon(Icons.Default.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Call", maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(
                        onClick = onSendSms,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("call_info_action_sms")
                    ) {
                        Icon(painterResource(R.drawable.ic_message), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Send SMS", maxLines = 1, softWrap = false)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onCopyNumber,
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("call_info_action_copy")
                ) {
                    Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy Number", maxLines = 1, softWrap = false)
                }
                if (!isReadOnlyOffline) {
                    FilledTonalButton(
                        onClick = onDeleteLog,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("call_info_action_delete")
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Delete Log", maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
fun ContactsListView(
    contacts: List<SyncedContactEntry>,
    hasMore: Boolean,
    peerName: String,
    searchQuery: String,
    isReadOnlyOffline: Boolean = false,
    onSearchQueryChange: (String) -> Unit,
    onCallNumber: (String) -> Unit,
    onMessageNumber: (String, String?) -> Unit,
    onMutateContact: (ControlPacket.RemoteContactMutationCommand) -> Unit = {},
    onSyncContacts: () -> Unit,
    onLoadOlder: () -> Unit
) {
    var editingContact by remember { mutableStateOf<SyncedContactEntry?>(null) }
    var showContactEditor by remember { mutableStateOf(false) }

    val filteredContacts = remember(contacts, searchQuery) {
        val sorted = contacts.sortedBy { c -> c.displayName.lowercase(Locale.getDefault()) }
        if (searchQuery.isBlank()) sorted
        else sorted.filter { c ->
            c.displayName.contains(searchQuery, ignoreCase = true) ||
                c.phoneNumber.contains(searchQuery) ||
                c.organization?.contains(searchQuery, ignoreCase = true) == true
        }
    }

    val listState = rememberLazyListState()
    var lastTriggeredSize by remember { mutableIntStateOf(-1) }
    LaunchedEffect(hasMore, filteredContacts.size) {
        snapshotFlow {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            hasMore && total > 0 && lastVisible >= total - 5
        }.collect { nearBottom ->
            if (nearBottom && lastTriggeredSize != filteredContacts.size) {
                lastTriggeredSize = filteredContacts.size
                onLoadOlder()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompactSearchBar(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                placeholder = "Search contacts...",
                testTag = "contacts_search_input",
                modifier = Modifier.weight(1f)
            )
            if (!isReadOnlyOffline) {
                FilledTonalButton(
                    onClick = {
                        editingContact = null
                        showContactEditor = true
                    },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .height(42.dp)
                        .testTag("create_remote_contact_button")
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("New", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (filteredContacts.isEmpty()) {
            EmptyCommsPlaceholder(
                title = if (contacts.isEmpty()) "No Contacts Synced Yet" else "No Matching Contacts",
                subtitle = "",
                actionLabel = if (isReadOnlyOffline) "" else "Sync Contacts",
                actionTag = "sync_contacts_button",
                onAction = onSyncContacts
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().testTag("contacts_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredContacts, key = { it.contactId }) { contact ->
                    val initial = contact.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                    val subtitleLine = buildString {
                        append(contact.phoneNumber)
                        if (!contact.organization.isNullOrBlank()) {
                            append(" · ")
                            append(contact.organization)
                        } else if (contact.emails.isNotEmpty()) {
                            append(" · ")
                            append(contact.emails.first())
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                editingContact = contact
                                showContactEditor = true
                            }
                            .testTag("contact_${contact.contactId}"),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(42.dp)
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
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = contact.displayName,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (contact.isStarred) {
                                            Icon(
                                                imageVector = Icons.Default.Star,
                                                contentDescription = "Starred",
                                                tint = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = subtitleLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (!isReadOnlyOffline) {
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    IconButton(
                                        onClick = {
                                            editingContact = contact
                                            showContactEditor = true
                                        },
                                        modifier = Modifier.testTag("edit_contact_${contact.contactId}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "Edit ${contact.displayName}",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(onClick = { onMessageNumber(contact.phoneNumber, contact.displayName) }) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_message),
                                            contentDescription = "SMS ${contact.displayName}",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    IconButton(
                                        onClick = { onCallNumber(contact.phoneNumber) },
                                        modifier = Modifier.testTag("call_contact_${contact.contactId}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Call,
                                            contentDescription = "Call ${contact.displayName}",
                                            tint = MaterialTheme.colorScheme.primary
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
                                .testTag("load_older_contacts_button")
                        ) {
                            Text("Load Older Contacts", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }

    if (showContactEditor) {
        MinimalContactEditorDialog(
            initialContact = editingContact,
            onDismiss = { showContactEditor = false },
            onSubmitMutation = { cmd ->
                onMutateContact(cmd)
                showContactEditor = false
            }
        )
    }
}

@Composable
fun EmptyCommsPlaceholder(
    title: String,
    subtitle: String,
    actionLabel: String,
    actionTag: String,
    onAction: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (subtitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        if (actionLabel.isNotBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            FilledTonalButton(onClick = onAction, modifier = Modifier.testTag(actionTag)) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(actionLabel)
            }
        }
    }
}

fun formatShortTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    return try {
        SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()).format(Date(timestampMs))
    } catch (_: Exception) { "" }
}

fun formatCallDurationLabel(durationSec: Long, callType: CallLogEntryType): String {
    if (callType == CallLogEntryType.MISSED) return "Missed"
    if (callType == CallLogEntryType.REJECTED && durationSec <= 0L) return "Declined"
    if (durationSec <= 0L) return "00:00"
    val hrs = durationSec / 3600L
    val mins = (durationSec % 3600L) / 60L
    val secs = durationSec % 60L
    return if (hrs > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
}
