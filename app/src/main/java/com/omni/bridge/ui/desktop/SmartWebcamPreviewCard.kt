package com.omni.bridge.ui.desktop

import com.omni.bridge.R
import androidx.compose.ui.res.painterResource
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.omni.bridge.desktop.SmartWebcamCameraEngine

/**
 * Live Camera2 Smart Webcam Auto-Framing card with runtime CAMERA permission flow,
 * real face-tracking zoom control, camera flip toggle, and center reset.
 */
@Composable
fun SmartWebcamPreviewCard(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val engine = remember(context) { SmartWebcamCameraEngine(context) }
    val state by engine.state.collectAsState()
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var useFrontCamera by remember { mutableStateOf(true) }
    var permissionDenied by remember { mutableStateOf(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionDenied = !granted
        if (granted) {
            textureViewRef?.let { tv -> engine.start(tv, useFrontCamera) }
        }
    }

    DisposableEffect(engine) {
        onDispose { engine.release() }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = modifier
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_videocam), contentDescription = null)
                    Text(
                        text = "Smart Webcam",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (state.isActive) {
                    IconButton(
                        onClick = {
                            useFrontCamera = !useFrontCamera
                            textureViewRef?.let { tv -> engine.start(tv, useFrontCamera) }
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("smart_webcam_flip")
                    ) {
                        Icon(painterResource(R.drawable.ic_cameraswitch), contentDescription = "Switch Camera")
                    }
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            textureViewRef = this
                        }
                    },
                    update = { tv -> textureViewRef = tv },
                    modifier = Modifier.fillMaxSize()
                )
                if (!state.isActive) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f)
                    ) {
                        Text(
                            text = if (permissionDenied) "Camera permission required" else "Camera Idle",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Text(
                text = "Zoom ${"%.2f".format(state.zoom)}x · (${"%.2f".format(state.panX)}, ${"%.2f".format(state.panY)}) · ${state.statusMessage}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (state.isActive) {
                            engine.stop()
                        } else {
                            val hasPerm = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.CAMERA
                            ) == PackageManager.PERMISSION_GRANTED
                            if (hasPerm) {
                                permissionDenied = false
                                textureViewRef?.let { tv -> engine.start(tv, useFrontCamera) }
                            } else {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
                        }
                    },
                    modifier = Modifier.testTag("smart_webcam_toggle")
                ) {
                    Text(if (state.isActive) "Stop" else "Auto-Zoom")
                }

                if (state.isActive) {
                    FilledTonalButton(
                        onClick = { engine.resetFraming() },
                        modifier = Modifier.testTag("smart_webcam_reframe")
                    ) {
                        Icon(painterResource(R.drawable.ic_center_focus_strong), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Center")
                    }
                }
            }
        }
    }
}
