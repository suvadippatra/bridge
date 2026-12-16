package com.omni.bridge.ui.files

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.vector.rememberVectorPainter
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
import kotlin.math.roundToInt

/**
 * In-app live cached PDF reader powered by Android's built-in [PdfRenderer] —
 * zero external native PDF SDK bloat, pinch-to-zoom, page scrubber, and 1-tap Save from cache.
 */
@Composable
fun RemotePdfPageViewer(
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
    val scope = rememberCoroutineScope()
    var cachedFile by remember(entry.path) { mutableStateOf<File?>(null) }
    var loadProgress by remember(entry.path) { mutableFloatStateOf(0f) }
    var errorMessage by remember(entry.path) { mutableStateOf<String?>(null) }
    var isSaved by remember(entry.path) { mutableStateOf(false) }

    var pageCount by remember(entry.path) { mutableIntStateOf(0) }
    var currentPage by remember(entry.path) { mutableIntStateOf(0) }
    var renderedPage by remember(entry.path) { mutableStateOf<ImageBitmap?>(null) }
    var rendererHolder by remember(entry.path) { mutableStateOf<Pair<ParcelFileDescriptor, PdfRenderer>?>(null) }

    var scale by remember(entry.path, currentPage) { mutableFloatStateOf(1f) }
    var offset by remember(entry.path, currentPage) { mutableStateOf(Offset.Zero) }

    DisposableEffect(entry.path) {
        onDispose {
            rendererHolder?.let { (pfd, renderer) ->
                runCatching { renderer.close() }
                runCatching { pfd.close() }
            }
            rendererHolder = null
        }
    }

    LaunchedEffect(entry.path, peerHost, peerPort, sessionToken) {
        errorMessage = null
        renderedPage = null
        pageCount = 0
        currentPage = 0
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
            val opened = withContext(Dispatchers.IO) {
                runCatching {
                    val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = PdfRenderer(pfd)
                    pfd to renderer
                }.getOrNull()
            }
            if (opened != null && opened.second.pageCount > 0) {
                rendererHolder = opened
                pageCount = opened.second.pageCount
            } else {
                errorMessage = "Cannot render PDF (file may be password-protected or corrupt)"
            }
        }.onFailure { err ->
            errorMessage = err.message ?: "Unable to fetch PDF"
        }
    }

    LaunchedEffect(rendererHolder, currentPage) {
        val renderer = rendererHolder?.second ?: return@LaunchedEffect
        if (currentPage !in 0 until renderer.pageCount) return@LaunchedEffect
        renderedPage = withContext(Dispatchers.IO) {
            runCatching {
                synchronized(renderer) {
                    renderer.openPage(currentPage).use { page ->
                        val targetWidth = 1440
                        val targetHeight = ((page.height.toFloat() / page.width.coerceAtLeast(1).toFloat()) * targetWidth)
                            .roundToInt()
                            .coerceIn(320, 2560)
                        val bmp = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp.asImageBitmap()
                    }
                }
            }.getOrNull()
        }
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("remote_pdf_page_viewer"),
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
                    modifier = Modifier.testTag("pdf_viewer_back_button")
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
                        text = if (pageCount > 0) "Page ${currentPage + 1} of $pageCount · Cached" else "Loading PDF…",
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
                        .testTag("pdf_viewer_save_button")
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

            if (renderedPage == null && errorMessage == null) {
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
                    renderedPage != null -> {
                        Image(
                            bitmap = renderedPage!!,
                            contentDescription = "${entry.name} page ${currentPage + 1}",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp)
                                .pointerInput(entry.path, currentPage) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                        scale = nextScale
                                        offset = if (nextScale <= 1.01f) Offset.Zero else offset + pan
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
            }

            if (pageCount > 1) {
                Surface(
                    tonalElevation = 2.dp,
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            enabled = currentPage > 0,
                            onClick = { if (currentPage > 0) currentPage -= 1 },
                            modifier = Modifier.testTag("pdf_prev_page_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous page")
                        }
                        Slider(
                            value = currentPage.toFloat(),
                            onValueChange = { currentPage = it.roundToInt().coerceIn(0, pageCount - 1) },
                            valueRange = 0f..(pageCount - 1).toFloat(),
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            enabled = currentPage < pageCount - 1,
                            onClick = { if (currentPage < pageCount - 1) currentPage += 1 },
                            modifier = Modifier.testTag("pdf_next_page_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next page")
                        }
                    }
                }
            }
        }
    }
}
