package com.omni.bridge.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Reusable side-by-side split pane with a user-draggable vertical divider handle.
 * Used across all tablet/desktop layouts:
 * - Left Device Panel vs Right Workspace in [com.omni.bridge.ui.AdaptiveTabletWorkspaceShell]
 * - SMS Conversations list vs Active Chat Conversation in CommsHub
 * - Call History / Contacts list vs Dialpad in CommsHub
 * - File Explorer Folders/Buckets pane vs File Grid in FileExplorerScreen
 */
@Composable
fun ResizableSplitPane(
    initialSplitFraction: Float = 0.36f,
    minSplitFraction: Float = 0.22f,
    maxSplitFraction: Float = 0.65f,
    splitKey: String = "default_split_pane",
    modifier: Modifier = Modifier,
    onShortcutFocusSearch: (() -> Unit)? = null,
    onShortcutEscape: (() -> Unit)? = null,
    leftPane: @Composable () -> Unit,
    rightPane: @Composable () -> Unit
) {
    var splitFraction by rememberSaveable(splitKey) {
        mutableFloatStateOf(initialSplitFraction.coerceIn(minSplitFraction, maxSplitFraction))
    }
    val dividerInteractionSource = remember { MutableInteractionSource() }
    val isDividerHovered by dividerInteractionSource.collectIsHoveredAsState()
    var isPointerInsideDivider by remember { mutableStateOf(false) }
    val isDividerActive = isDividerHovered || isPointerInsideDivider

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    keyEvent.isCtrlPressed && keyEvent.key == Key.F -> {
                        if (onShortcutFocusSearch != null) {
                            onShortcutFocusSearch()
                            true
                        } else {
                            false
                        }
                    }
                    keyEvent.key == Key.Escape -> {
                        if (onShortcutEscape != null) {
                            onShortcutEscape()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
    ) {
        val density = LocalDensity.current
        val totalWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
        val handleWidth = 14.dp
        val leftWidth = ((maxWidth - handleWidth) * splitFraction).coerceAtLeast(120.dp)
        val rightWidth = ((maxWidth - handleWidth) * (1f - splitFraction)).coerceAtLeast(160.dp)

        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .width(leftWidth)
                    .fillMaxHeight()
            ) {
                leftPane()
            }

            // Draggable vertical divider with pill indicator (double-tap resets to default fraction)
            Box(
                modifier = Modifier
                    .width(handleWidth)
                    .fillMaxHeight()
                    .testTag("resizable_split_handle_$splitKey")
                    .hoverable(interactionSource = dividerInteractionSource)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .pointerInput(splitKey) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                when (event.type) {
                                    PointerEventType.Enter -> isPointerInsideDivider = true
                                    PointerEventType.Exit -> isPointerInsideDivider = false
                                }
                            }
                        }
                    }
                    .pointerInput(splitKey, minSplitFraction, maxSplitFraction, initialSplitFraction) {
                        detectTapGestures(
                            onDoubleTap = {
                                splitFraction = initialSplitFraction.coerceIn(minSplitFraction, maxSplitFraction)
                            }
                        )
                    }
                    .pointerInput(splitKey, totalWidthPx, minSplitFraction, maxSplitFraction) {
                        detectHorizontalDragGestures { change, dragAmount ->
                            change.consume()
                            val delta = dragAmount / totalWidthPx
                            splitFraction = (splitFraction + delta).coerceIn(minSplitFraction, maxSplitFraction)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                // Subtle vertical track line
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .padding(vertical = 12.dp)
                        .background(
                            MaterialTheme.colorScheme.outlineVariant.copy(
                                alpha = if (isDividerActive) 0.85f else 0.55f
                            )
                        )
                )
                // Grabber pill handle
                Box(
                    modifier = Modifier
                        .width(if (isDividerActive) 6.dp else 4.dp)
                        .height(44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            MaterialTheme.colorScheme.primary.copy(
                                alpha = if (isDividerActive) 1f else 0.65f
                            )
                        )
                )
            }

            Box(
                modifier = Modifier
                    .width(rightWidth)
                    .fillMaxHeight()
            ) {
                rightPane()
            }
        }
    }
}
