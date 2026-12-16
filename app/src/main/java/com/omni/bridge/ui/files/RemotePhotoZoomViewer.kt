package com.omni.bridge.ui.files

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
 * Live cached remote Photo Viewer supporting pinch-to-zoom, double-tap zoom, pan,
 * prev/next gallery navigation, and 1-tap instant Save to Downloads from cache.
 */
@Composable
fun RemotePhotoZoomViewer(
    entry: RemoteFileEntry,
    siblingPhotos: List<RemoteFileEntry>,
    peerId: String,
    peerHost: String,
    peerPort: Int,
    sessionToken: String?,
    cacheManager: RemotePreviewCacheManager,
    onSelectEntry: (RemoteFileEntry) -> Unit,
    onClose: () -> Unit,
    onSavedNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    var cachedFile by remember(entry.path) { mutableStateOf<File?>(null) }
    var bitmap by remember(entry.path) { mutableStateOf<ImageBitmap?>(null) }
    var loadProgress by remember(entry.path) { mutableFloatStateOf(0f) }
    var errorMessage by remember(entry.path) { mutableStateOf<String?>(null) }
    var isSaved by remember(entry.path) { mutableStateOf(false) }

    var scale by remember(entry.path) { mutableFloatStateOf(1f) }
    var offset by remember(entry.path) { mutableStateOf(Offset.Zero) }

    val currentIndex = remember(entry.path, siblingPhotos) {
        siblingPhotos.indexOfFirst { it.path == entry.path }
    }
    val hasPrev = currentIndex > 0
    val hasNext = currentIndex in 0 until (siblingPhotos.size - 1)

    LaunchedEffect(entry.path, peerHost, peerPort, sessionToken) {
        errorMessage = null
        bitmap = null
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
            val decoded = withContext(Dispatchers.IO) {
                decodeSafeDisplayBitmap(file, maxDimension = 2048)
            }
            if (decoded != null) {
                bitmap = decoded
            } else {
                errorMessage = "Unsupported image format"
            }
        }.onFailure { err ->
            errorMessage = err.message ?: "Unable to load photo"
        }
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("remote_photo_zoom_viewer"),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Minimalist top bar with mouse-friendly Back + Save from Cache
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
                    modifier = Modifier.testTag("photo_viewer_back_button")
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
                        text = if (cachedFile != null) "Cached live preview" else "Loading preview…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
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
                        .testTag("photo_viewer_save_button")
                ) {
                    Icon(
                        painter = if (isSaved) {
                            androidx.compose.ui.graphics.vector.rememberVectorPainter(Icons.Default.Check)
                        } else {
                            painterResource(R.drawable.ic_download)
                        },
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isSaved) "Saved" else "Download", maxLines = 1)
                }
            }

            if (bitmap == null && errorMessage == null) {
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
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center
            ) {
                when {
                    bitmap != null -> {
                        Image(
                            bitmap = bitmap!!,
                            contentDescription = entry.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(entry.path) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            if (scale > 1.2f) {
                                                scale = 1f
                                                offset = Offset.Zero
                                            } else {
                                                scale = 2.5f
                                            }
                                        }
                                    )
                                }
                                .pointerInput(entry.path) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        val nextScale = (scale * zoom).coerceIn(1f, 5f)
                                        scale = nextScale
                                        offset = if (nextScale <= 1.01f) {
                                            Offset.Zero
                                        } else {
                                            offset + pan
                                        }
                                    }
                                }
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                }
                        )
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

                if (hasPrev) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 12.dp)
                    ) {
                        IconButton(
                            onClick = { onSelectEntry(siblingPhotos[currentIndex - 1]) },
                            modifier = Modifier.testTag("photo_viewer_prev_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                contentDescription = "Previous photo"
                            )
                        }
                    }
                }

                if (hasNext) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 12.dp)
                    ) {
                        IconButton(
                            onClick = { onSelectEntry(siblingPhotos[currentIndex + 1]) },
                            modifier = Modifier.testTag("photo_viewer_next_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "Next photo"
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun decodeSafeDisplayBitmap(file: File, maxDimension: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while ((bounds.outWidth / sample) > maxDimension || (bounds.outHeight / sample) > maxDimension) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
    return BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
}
