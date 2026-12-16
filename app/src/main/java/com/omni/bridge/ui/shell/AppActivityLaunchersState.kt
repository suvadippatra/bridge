package com.omni.bridge.ui.shell

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.omni.bridge.cast.CastProtocolType
import com.omni.bridge.network.CompanionInternetVpnService
import com.omni.bridge.service.AudioCaptureForegroundService
import com.omni.bridge.ui.BridgeViewModel
import com.omni.bridge.ui.onboarding.PreConnectScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

data class AppActivityLaunchersState(
    val mediaProjectionLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>,
    val castMediaProjectionLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>,
    val remoteHostMediaProjectionLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>,
    val localMediaPickerLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>,
    val fileUploadPickerLauncher: ManagedActivityResultLauncher<String, Uri?>,
    val runtimePermissionsLauncher: ManagedActivityResultLauncher<Array<String>, Map<String, Boolean>>,
    val liveMicPermissionLauncher: ManagedActivityResultLauncher<String, Boolean>,
    val isBtDiscoverable: Boolean,
    val requestBtDiscoverable: () -> Unit,
    val setPendingCastTargetIp: (String) -> Unit
)

@Composable
fun rememberAppActivityLaunchers(
    context: Context,
    coroutineScope: CoroutineScope,
    viewModel: BridgeViewModel,
    selectedCastProtocol: CastProtocolType,
    isBluetoothEnabled: Boolean,
    pendingVpnIntent: Intent?,
    onShowOfflineToast: (String) -> Unit
): AppActivityLaunchersState {
    val vpnConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        CompanionInternetVpnService.onVpnConsentResult(
            context = context,
            granted = result.resultCode == Activity.RESULT_OK
        )
    }

    LaunchedEffect(pendingVpnIntent) {
        if (pendingVpnIntent != null) {
            runCatching { vpnConsentLauncher.launch(pendingVpnIntent) }
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    onShowOfflineToast("Foreground media service timed out")
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                if (projection != null) {
                    viewModel.startSystemAudioCapture(projection)
                }
            }
        }
    }

    var pendingCastTargetIp by remember { mutableStateOf("") }
    val castMediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    onShowOfflineToast("Foreground cast service timed out")
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                viewModel.startCastSenderSession(
                    targetIp = pendingCastTargetIp,
                    protocol = selectedCastProtocol,
                    enableDesktopMode = false,
                    mediaProjection = projection
                )
            }
        }
    }

    val remoteHostMediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            AudioCaptureForegroundService.start(context)
            coroutineScope.launch {
                val ready = AudioCaptureForegroundService.awaitForegroundReady()
                if (!ready) {
                    viewModel.startRemoteScreenHost(null)
                    return@launch
                }
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = mgr?.getMediaProjection(result.resultCode, data)
                viewModel.startRemoteScreenHost(projection)
            }
        } else {
            viewModel.startRemoteScreenHost(null)
        }
    }

    val localMediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            viewModel.prepareLocalMedia(uri)
        }
    }

    val fileUploadPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.uploadLocalUriToPeer(uri)
        }
    }

    val runtimePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshSystemStatus()
    }

    val liveMicPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            AudioCaptureForegroundService.startMicrophone(context)
            viewModel.startLiveMicCapture()
        }
    }

    var btDiscoverableStateTick by remember { mutableIntStateOf(0) }
    val isBtDiscoverable = remember(btDiscoverableStateTick, isBluetoothEnabled) {
        viewModel.isBluetoothDiscoverable()
    }
    val btDiscoverableLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        btDiscoverableStateTick++
    }
    val requestBtDiscoverable: () -> Unit = {
        viewModel.checkPermissionsOrRun(PreConnectScope.CONNECT_BLUETOOTH) {
            runCatching {
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                btDiscoverableLauncher.launch(intent)
            }
        }
    }

    return AppActivityLaunchersState(
        mediaProjectionLauncher = mediaProjectionLauncher,
        castMediaProjectionLauncher = castMediaProjectionLauncher,
        remoteHostMediaProjectionLauncher = remoteHostMediaProjectionLauncher,
        localMediaPickerLauncher = localMediaPickerLauncher,
        fileUploadPickerLauncher = fileUploadPickerLauncher,
        runtimePermissionsLauncher = runtimePermissionsLauncher,
        liveMicPermissionLauncher = liveMicPermissionLauncher,
        isBtDiscoverable = isBtDiscoverable,
        requestBtDiscoverable = requestBtDiscoverable,
        setPendingCastTargetIp = { pendingCastTargetIp = it }
    )
}
