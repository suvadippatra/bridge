package com.omni.bridge.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omni.bridge.R
import com.omni.bridge.diagnostics.BugReportCategory
import com.omni.bridge.diagnostics.BugReportEntry
import com.omni.bridge.diagnostics.BugReportLevel
import com.omni.bridge.diagnostics.BugReportRecorder
import com.omni.bridge.ui.components.SafeSubpageHeader
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BugReportSubPage(
    showHeader: Boolean = true,
    onBack: () -> Unit = {}
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current

    val entries by BugReportRecorder.entries.collectAsStateWithLifecycle()
    val isRecording by BugReportRecorder.isRecordingEnabled.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var selectedLevel by rememberSaveable { mutableStateOf<String>("ALL") }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var noticeText by rememberSaveable { mutableStateOf<String?>(null) }
    var isExporting by remember { mutableStateOf(false) }

    val activeFilter = remember(selectedLevel) {
        if (selectedLevel == "ALL") null else runCatching { BugReportLevel.valueOf(selectedLevel) }.getOrNull()
    }
    val filteredEntries = remember(entries, activeFilter) {
        if (activeFilter == null) entries else entries.filter { it.level == activeFilter }
    }

    LaunchedEffect(noticeText) {
        if (noticeText != null) {
            delay(2_400L)
            noticeText = null
        }
    }

    if (showHeader) {
        BackHandler(onBack = onBack)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("bug_report_subpage"),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .then(
                    if (showHeader) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                    else Modifier
                )
        ) {
            if (showHeader) {
                SafeSubpageHeader(
                    title = "Bug Reports",
                    onBack = onBack,
                    actions = {
                        IconButton(
                            onClick = {
                                if (!isExporting) {
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            val text = BugReportRecorder.exportFormattedReportAsync(activeFilter).take(200_000)
                                            clipboardManager.setText(AnnotatedString(text))
                                            noticeText = "Copied redacted report"
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            },
                            enabled = !isExporting,
                            modifier = Modifier.testTag("bug_report_copy_button")
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_content_copy),
                                contentDescription = "Copy report"
                            )
                        }
                        IconButton(
                            onClick = {
                                if (!isExporting) {
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            shareBugReportFileAsync(context, activeFilter)
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            },
                            enabled = !isExporting,
                            modifier = Modifier.testTag("bug_report_share_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = "Share report"
                            )
                        }
                    }
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_bug_report),
                                contentDescription = null,
                                tint = if (isRecording) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Auto-record logs",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(
                            checked = isRecording,
                            onCheckedChange = { BugReportRecorder.setRecordingEnabled(it) },
                            modifier = Modifier.testTag("bug_report_recording_switch")
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { showAddDialog = true },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("bug_report_add_manual_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Add Report", maxLines = 1, softWrap = false)
                    }
                    if (!showHeader) {
                        FilledTonalButton(
                            onClick = {
                                if (!isExporting) {
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            val text = BugReportRecorder.exportFormattedReportAsync(activeFilter).take(200_000)
                                            clipboardManager.setText(AnnotatedString(text))
                                            noticeText = "Copied redacted report"
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            },
                            enabled = !isExporting,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("bug_report_copy_inline_button")
                        ) {
                            Text("Copy", maxLines = 1, softWrap = false)
                        }
                        FilledTonalButton(
                            onClick = {
                                if (!isExporting) {
                                    isExporting = true
                                    scope.launch {
                                        try {
                                            shareBugReportFileAsync(context, activeFilter)
                                        } finally {
                                            isExporting = false
                                        }
                                    }
                                }
                            },
                            enabled = !isExporting,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("bug_report_share_inline_button")
                        ) {
                            Text("Share", maxLines = 1, softWrap = false)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            BugReportRecorder.clearAll()
                            noticeText = "Logs cleared"
                        },
                        enabled = entries.isNotEmpty(),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("bug_report_clear_button")
                    ) {
                        Text("Clear", maxLines = 1, softWrap = false)
                    }
                }

                AnimatedVisibility(visible = noticeText != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = noticeText.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }

                Text(
                    text = "Personal info & secrets redacted automatically",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "filter_all") {
                    FilterChip(
                        selected = activeFilter == null,
                        onClick = { selectedLevel = "ALL" },
                        shape = RoundedCornerShape(999.dp),
                        label = { Text("All (${entries.size})") },
                        modifier = Modifier.testTag("bug_report_filter_all")
                    )
                }
                items(BugReportLevel.entries, key = { it.name }) { level ->
                    FilterChip(
                        selected = activeFilter == level,
                        onClick = { selectedLevel = level.name },
                        shape = RoundedCornerShape(999.dp),
                        label = { Text(level.label) },
                        modifier = Modifier.testTag("bug_report_filter_${level.name.lowercase(Locale.US)}")
                    )
                }
            }

            if (filteredEntries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp)
                        .testTag("bug_report_empty_state"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No bug reports recorded",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("bug_report_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredEntries, key = { it.id }) { entry ->
                        BugReportEntryCard(entry = entry)
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddManualBugReportDialog(
            onDismiss = { showAddDialog = false },
            onSave = { category, feature, summary, detail ->
                if (BugReportRecorder.addManualReport(category, feature, summary, detail)) {
                    noticeText = "Report saved"
                    showAddDialog = false
                }
            }
        )
    }
}

@Composable
private fun BugReportEntryCard(entry: BugReportEntry) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(entry.level == BugReportLevel.CRASH) }
    val isCritical = entry.level == BugReportLevel.CRASH || entry.level == BugReportLevel.ERROR
    val containerColor = when (entry.level) {
        BugReportLevel.CRASH -> MaterialTheme.colorScheme.errorContainer
        BugReportLevel.ERROR -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        BugReportLevel.MANUAL -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val badgeColor = when (entry.level) {
        BugReportLevel.CRASH, BugReportLevel.ERROR -> MaterialTheme.colorScheme.error
        BugReportLevel.WARNING -> MaterialTheme.colorScheme.tertiary
        BugReportLevel.MANUAL -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.stackTrace.isNotBlank() || entry.detail.length > 80) {
                expanded = !expanded
            }
            .testTag("bug_report_entry_${entry.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeColor
                ) {
                    Text(
                        text = entry.level.label.uppercase(Locale.US),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = entry.category.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = formatBugTimestamp(entry.timestampMs),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = entry.summary,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (isCritical) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = if (expanded) 4 else 2,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.detail.isNotBlank()) {
                Text(
                    text = entry.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) 12 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            AnimatedVisibility(
                visible = expanded && entry.stackTrace.isNotBlank(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                ) {
                    Text(
                        text = entry.stackTrace,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AddManualBugReportDialog(
    onDismiss: () -> Unit,
    onSave: (BugReportCategory, String, String, String) -> Unit
) {
    var category by rememberSaveable { mutableStateOf(BugReportCategory.GENERAL) }
    var feature by rememberSaveable { mutableStateOf("") }
    var summary by rememberSaveable { mutableStateOf("") }
    var detail by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Bug Report") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(BugReportCategory.entries, key = { it.name }) { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            shape = RoundedCornerShape(999.dp),
                            label = { Text(cat.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = feature,
                    onValueChange = { feature = it },
                    singleLine = true,
                    label = { Text("Screen / feature") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bug_report_manual_feature_input")
                )
                OutlinedTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    singleLine = true,
                    label = { Text("Short summary") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bug_report_manual_summary_input")
                )
                OutlinedTextField(
                    value = detail,
                    onValueChange = { detail = it },
                    minLines = 3,
                    maxLines = 6,
                    label = { Text("What happened?") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("bug_report_manual_detail_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(category, feature, summary, detail) },
                enabled = summary.isNotBlank(),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("bug_report_manual_save_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Cancel")
            }
        }
    )
}

private suspend fun shareBugReportFileAsync(context: Context, filterLevel: BugReportLevel?) {
    val file = BugReportRecorder.exportReportToCacheFileAsync(context, filterLevel)
    val shareIntent = if (file != null) {
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Bridge Diagnostic Report")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    } else {
        null
    } ?: Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Bridge Diagnostic Report")
        putExtra(
            Intent.EXTRA_TEXT,
            BugReportRecorder.exportFormattedReportAsync(filterLevel).take(120_000)
        )
    }
    runCatching {
        context.startActivity(Intent.createChooser(shareIntent, "Share Bug Report"))
    }
}

private fun formatBugTimestamp(timestampMs: Long): String {
    return runCatching {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
    }.getOrDefault("")
}
