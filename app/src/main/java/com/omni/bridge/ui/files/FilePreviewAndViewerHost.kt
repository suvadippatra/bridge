package com.omni.bridge.ui.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omni.bridge.RemoteFileEntry
import com.omni.bridge.files.RemotePreviewCacheManager

/**
 * Routes live-previewable remote files (Images, PDFs, Text/Code documents) into their
 * respective cached in-app viewers with unified [BackHandler] support and instant Save from cache.
 */
@Composable
fun FilePreviewAndViewerHost(
    previewEntry: RemoteFileEntry,
    allDirectoryEntries: List<RemoteFileEntry>,
    peerId: String,
    peerHost: String,
    peerPort: Int,
    sessionToken: String?,
    onSelectEntry: (RemoteFileEntry) -> Unit,
    onClose: () -> Unit,
    onSavedNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cacheManager = remember(context) { RemotePreviewCacheManager(context) }

    BackHandler(enabled = true, onBack = onClose)

    when {
        RemotePreviewCacheManager.isImageEntry(previewEntry) -> {
            val siblingPhotos = remember(allDirectoryEntries) {
                allDirectoryEntries.filter { RemotePreviewCacheManager.isImageEntry(it) }
            }
            RemotePhotoZoomViewer(
                entry = previewEntry,
                siblingPhotos = siblingPhotos,
                peerId = peerId,
                peerHost = peerHost,
                peerPort = peerPort,
                sessionToken = sessionToken,
                cacheManager = cacheManager,
                onSelectEntry = onSelectEntry,
                onClose = onClose,
                onSavedNotice = onSavedNotice,
                modifier = modifier.fillMaxSize()
            )
        }
        RemotePreviewCacheManager.isPdfEntry(previewEntry) -> {
            RemotePdfPageViewer(
                entry = previewEntry,
                peerId = peerId,
                peerHost = peerHost,
                peerPort = peerPort,
                sessionToken = sessionToken,
                cacheManager = cacheManager,
                onClose = onClose,
                onSavedNotice = onSavedNotice,
                modifier = modifier.fillMaxSize()
            )
        }
        RemotePreviewCacheManager.isTextOrCodeEntry(previewEntry) -> {
            RemoteTextAndDocViewer(
                entry = previewEntry,
                peerId = peerId,
                peerHost = peerHost,
                peerPort = peerPort,
                sessionToken = sessionToken,
                cacheManager = cacheManager,
                onClose = onClose,
                onSavedNotice = onSavedNotice,
                modifier = modifier.fillMaxSize()
            )
        }
        else -> {
            onClose()
        }
    }
}
