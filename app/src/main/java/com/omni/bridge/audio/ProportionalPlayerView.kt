package com.omni.bridge.audio

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Reusable Media3 [PlayerView] Composable configured with `RESIZE_MODE_FIT` so portrait,
 * square, and landscape videos preserve their exact aspect ratio without stretching or cropping.
 */
@OptIn(UnstableApi::class)
@Composable
fun ProportionalPlayerView(
    exoPlayer: ExoPlayer?,
    modifier: Modifier = Modifier
) {
    val currentPlayer = exoPlayer
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                player = currentPlayer
            }
        },
        update = { view ->
            if (view.resizeMode != AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            if (view.player !== currentPlayer) {
                view.player = currentPlayer
            }
        },
        modifier = modifier.fillMaxSize()
    )

    DisposableEffect(currentPlayer) {
        onDispose {
            // PlayerView release handled on rebind/host disposal; no leaked view references
        }
    }
}
