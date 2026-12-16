package com.omni.bridge.ui.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omni.bridge.R
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.files.RemotePreviewCacheManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Live cached text, Markdown, JSON, XML, log, and source-code viewer with text selection,
 * 1-tap copy, and instant Save to Downloads from cache.
 */
@Composable
fun RemoteTextAndDocViewer(
    entry: RemoteFileEntry,
    peerId: String,
    peerHost: String,
    peerPort: Int,
    sessionToken: String?,
    cacheManager: RemotePreviewCacheManager,
    onClose: () -> Unit,
    onSavedNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cachedFile by remember(entry.path) { mutableStateOf<File?>(null) }
    var textContent by remember(entry.path) { mutableStateOf<String?>(null) }
    var truncated by remember(entry.path) { mutableStateOf(false) }
    var loadProgress by remember(entry.path) { mutableFloatStateOf(0f) }
    var errorMessage by remember(entry.path) { mutableStateOf<String?>(null) }
    var isSaved by remember(entry.path) { mutableStateOf(false) }

    LaunchedEffect(entry.path, peerHost, peerPort, sessionToken) {
        errorMessage = null
        textContent = null
        loadProgress = 0.05f
        val fetchResult = cacheManager.getOrFetchCachedFile(
            peerId = peerId,
            peerHost = peerHost,
            peerPort = peerPort,
            entry = entry,
            sessionToken = sessionToken,
            onProgress = { loadProgress = it }
        )
        fetchResult.onSuccess { file ->
            cachedFile = file
            val (content, wasTruncated) = withContext(Dispatchers.IO) {
                val maxChars = 160_000
                val raw = file.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(maxChars)
                    val read = reader.read(buf)
                    if (read <= 0) "" else String(buf, 0, read)
                }
                raw to (file.length() > maxChars)
            }
            textContent = content
            truncated = wasTruncated
        }.onFailure { err ->
            errorMessage = err.message ?: "Unable to read document"
        }
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("remote_text_doc_viewer"),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("text_viewer_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to files"
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (truncated) "Cached preview (first 160 KB)" else "Cached live document",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                IconButton(
                    enabled = !textContent.isNullOrEmpty(),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(entry.name, textContent.orEmpty()))
                        onSavedNotice("Copied text to clipboard")
                    },
                    modifier = Modifier.testTag("text_viewer_copy_button")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_copy),
                        contentDescription = "Copy text"
                    )
                }
                FilledTonalButton(
                    enabled = cachedFile != null && !isSaved,
                    onClick = {
                        val file = cachedFile ?: return@FilledTonalButton
                        scope.launch {
                            cacheManager.saveCachedFileToDownloads(file, entry.name)
                                .onSuccess { saved ->
                                    isSaved = true
                                    onSavedNotice("Saved ${saved.name} to Downloads")
                                }
                                .onFailure { err ->
                                    onSavedNotice(err.message ?: "Save failed")
                                }
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("text_viewer_save_button")
                ) {
                    Icon(
                        painter = if (isSaved) rememberVectorPainter(Icons.Default.Check) else painterResource(R.drawable.ic_download),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isSaved) "Saved" else "Download", maxLines = 1)
                }
            }

            if (textContent == null && errorMessage == null) {
                LinearProgressIndicator(
                    progress = { loadProgress.coerceIn(0.05f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                when {
                    textContent != null -> {
                        SelectionContainer {
                            Text(
                                text = textContent.orEmpty(),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(16.dp)
                            )
                        }
                    }
                    errorMessage != null -> {
                        Text(
                            text = errorMessage.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(20.dp)
                        )
                    }
                    else -> {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }
}
